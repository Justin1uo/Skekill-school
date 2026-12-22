package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.mapper.AgentQueryMapper;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.domain.entity.Course;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.mapper.CourseMapper;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.luohaoyu.course.mapper.StudentCreditProgressMapper;
import com.luohaoyu.course.mapper.StudentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 选课资格预检规则引擎（M2，L1）——只读，不改任何状态。
 *
 * ★ 判定顺序（04-需求文档 FR-03）：
 *   1. 课程存在且开放（1001）
 *   2. 本学期已选 / 已修通过（1003）—— 2026-12-22 裁决：已修通过不可重选
 *   3. 名额（1007 未预热 / 1002 已满）—— 读 Redis course:cap:*（权威余量），只 GET 不 DECR
 *   4. 时间冲突（1004）—— 与已选课程时段求交，排除目标课程自身
 *   5. 学分上限（1005）—— 当前已选学分 + 目标学分 > student.max_credit
 *
 * ★ 为什么只读却仍要与写链路同口径：
 *   预检说"可以选"，真正确认时却 1002/1004/1005，用户会认为系统在骗人；
 *   这里复用写链路的时段查询（SelectionMapper.selectCourseSlots / selectOccupiedSlots）
 *   与学分求和（SelectionMapper.sumCredits），不另写一套近似规则。
 *
 * ★ 一个已知边界（如实记录）：已修通过→1003 只在 Agent 预检路径生效；
 *   既有 POST /api/selection 写链路未加这条校验（项目红线：不改已验证的并发写链路）。
 *   Agent 的写操作在 M4 只能经 prepare_selection 预检通过后拿令牌执行，因此不会被绕过。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EligibilityChecker {

    private final StudentMapper studentMapper;
    private final CourseMapper courseMapper;
    private final SelectionMapper selectionMapper;
    private final StudentCreditProgressMapper progressMapper;
    private final AgentQueryMapper agentQueryMapper;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 预检：返回结构化结果而不抛业务异常（预检本身执行成功，结果里带 blockCode）。
     */
    public EligibilityResult check(long studentId, long courseId) {
        // 1. 课程存在且开放
        Course course = courseMapper.selectById(courseId);
        if (course == null || course.getStatus() == null || course.getStatus() != 1) {
            return EligibilityResult.block(1001, "课程不存在或未开放",
                    List.of("核对课程编号，可用 resolve_course 按名称或编号查询"),
                    Map.of("courseId", courseId));
        }

        // 2. 本学期已选 / 已修通过 → 1003（不可重选）
        boolean selected = agentQueryMapper.countActiveSelection(studentId, courseId) > 0;
        if (selected) {
            return EligibilityResult.block(1003, "本学期已选过该课程，不能重复选课",
                    List.of("在「我的课表」确认已选课程", "如需调整请先退选（退选接口不在本期范围）"),
                    Map.of("courseId", courseId, "duplicateType", "selected"));
        }
        boolean passed = agentQueryMapper.countPassedCourse(studentId, courseId) > 0;
        if (passed) {
            return EligibilityResult.block(1003, "该课程已修通过，不可重选",
                    List.of("已修通过的课程学分已计入「已修盘点」", "如需提升成绩请关注教务重修通知，不走选课"),
                    Map.of("courseId", courseId, "duplicateType", "passed"));
        }

        // 3. 名额：读 Redis 权威余量，但只读不扣
        String capRaw = stringRedisTemplate.opsForValue().get(CacheKeys.courseCap(courseId));
        if (capRaw == null) {
            return EligibilityResult.block(1007, "选课尚未开放（名额数据未预热），暂无法判断",
                    List.of("稍后重试；若持续未开放请联系管理员执行预热"),
                    Map.of("courseId", courseId, "warmed", false));
        }
        int remaining;
        try {
            remaining = Integer.parseInt(capRaw.trim());
        } catch (NumberFormatException e) {
            log.warn("eligibility|bad cap value|courseId={}|raw={}", courseId, capRaw);
            return EligibilityResult.block(1007, "选课尚未开放（名额数据异常），暂无法判断",
                    List.of("稍后重试；若持续未开放请联系管理员执行预热"),
                    Map.of("courseId", courseId, "warmed", false));
        }
        if (remaining <= 0) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("courseId", courseId);
            ev.put("capacity", course.getCapacity());
            ev.put("remaining", 0);
            return EligibilityResult.block(1002, "名额已满",
                    List.of("可改选同类别有余量的替代课程（推荐/方案工具在 M3 提供）", "不设候补队列，不要反复点击尝试"),
                    ev);
        }

        // 4. 时间冲突：与已选课程时段求交（排除目标课程自身）
        List<Map<String, Object>> conflicts = conflictsInternal(studentId, courseId);
        return evaluateAfterSlots(studentId, course, remaining, conflicts);
    }

    /**
     * 冲突明细：返回与目标课程时段重叠的已选课程片段（结构化证据）。
     * 独立成公共方法，explain_error(1004) 复用同一口径。
     */
    public List<Map<String, Object>> conflicts(long studentId, long courseId) {
        return conflictsInternal(studentId, courseId);
    }

    private List<Map<String, Object>> conflictsInternal(long studentId, long courseId) {
        List<Map<String, Object>> targetRows = selectionMapper.selectCourseSlots(courseId);
        List<Map<String, Object>> occupiedRows = agentQueryMapper.selectOccupiedSlotsWithCourse(studentId, courseId);
        if (targetRows == null || targetRows.isEmpty() || occupiedRows == null || occupiedRows.isEmpty()) {
            return List.of();
        }
        Set<String> targetSlots = new HashSet<>();
        for (Map<String, Object> r : targetRows) {
            addExpanded(targetSlots, r, null);
        }
        List<Map<String, Object>> conflicts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> r : occupiedRows) {
            int day = intOf(r.get("dayOfWeek"));
            int from = intOf(r.get("startPeriod"));
            int to = intOf(r.get("endPeriod"));
            long otherCourseId = longOf(r.get("courseId"));
            String otherName = String.valueOf(r.get("courseName"));
            for (int p = from; p <= to; p++) {
                String slot = day + ":" + p;
                if (targetSlots.contains(slot)) {
                    String key = otherCourseId + "@" + slot;
                    if (seen.add(key)) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("courseId", otherCourseId);
                        c.put("courseName", otherName);
                        c.put("dayOfWeek", day);
                        c.put("period", p);
                        c.put("slot", slot);
                        conflicts.add(c);
                    }
                }
            }
        }
        conflicts.sort(Comparator.comparingLong((Map<String, Object> m) -> longOf(m.get("courseId")))
                .thenComparingInt(m -> intOf(m.get("dayOfWeek")))
                .thenComparingInt(m -> intOf(m.get("period"))));
        return conflicts;
    }

    private EligibilityResult evaluateAfterSlots(long studentId, Course course, int remaining,
                                                 List<Map<String, Object>> conflicts) {
        // 预检顺序：先 1004 冲突（只依赖时段，不查学生），再 1005 学分（需要学生上限与已选学分）
        if (conflicts != null && !conflicts.isEmpty()) {
            List<String> conflictSlots = conflicts.stream()
                    .map(m -> String.valueOf(m.get("slot")))
                    .distinct().sorted().toList();
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("courseId", course.getId());
            ev.put("conflicts", conflicts);
            ev.put("conflictSlots", conflictSlots);
            return EligibilityResult.block(1004, "与已选课程时间冲突",
                    List.of("查看冲突时段，改选其他时段课程（推荐/方案工具在 M3 提供）",
                            "可在「我的课表」核对已选课程的时段"),
                    ev);
        }

        Student student = studentMapper.selectById(studentId);
        if (student == null) {
            throw new com.luohaoyu.course.common.BizException(
                    com.luohaoyu.course.common.ErrorCode.PARAM_ERROR, "学生不存在: " + studentId);
        }
        Integer currentRaw = selectionMapper.sumCredits(studentId);
        int current = currentRaw == null ? 0 : currentRaw;
        int max = student.getMaxCredit() == null ? 30 : student.getMaxCredit();
        int add = course.getCredit() == null ? 0 : course.getCredit();

        if (current + add > max) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("courseId", course.getId());
            ev.put("currentCredits", current);
            ev.put("courseCredit", add);
            ev.put("maxCredits", max);
            return EligibilityResult.block(1005, "超出本学期学分上限",
                    List.of("退选学分较低的已选课程，或改选学分更低的课程",
                            "当前已选 " + current + " 学分，上限 " + max + " 学分"),
                    ev);
        }

        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("courseId", course.getId());
        ev.put("capacity", course.getCapacity());
        ev.put("remaining", remaining);
        ev.put("currentCredits", current);
        ev.put("courseCredit", add);
        ev.put("maxCredits", max);
        ev.put("afterSelectRemaining", Math.max(0, remaining - 1));
        return EligibilityResult.pass("预检通过（只读校验，未占用名额）",
                List.of("可调用 prepare_selection 发起确认流程（M4 提供；当前阶段仅预检）"), ev);
    }

    private static void addExpanded(Set<String> out, Map<String, Object> r, String prefix) {
        int day = intOf(r.get("dayOfWeek"));
        int from = intOf(r.get("startPeriod"));
        int to = intOf(r.get("endPeriod"));
        for (int p = from; p <= to; p++) {
            out.add((prefix == null ? "" : prefix) + day + ":" + p);
        }
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(o));
    }

    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
