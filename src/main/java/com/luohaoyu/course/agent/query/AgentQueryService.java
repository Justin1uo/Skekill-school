package com.luohaoyu.course.agent.query;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.luohaoyu.course.agent.rule.CreditProgressCalculator;
import com.luohaoyu.course.agent.rule.CreditSummary;
import com.luohaoyu.course.agent.rule.EligibilityChecker;
import com.luohaoyu.course.agent.rule.PolicyMatcher;
import com.luohaoyu.course.agent.rule.PolicyNotConfiguredException;
import com.luohaoyu.course.agent.rule.PolicyRequirements;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.domain.entity.Course;
import com.luohaoyu.course.domain.entity.CourseCategory;
import com.luohaoyu.course.domain.entity.GraduationPolicy;
import com.luohaoyu.course.domain.entity.Selection;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.domain.entity.StudentCreditProgress;
import com.luohaoyu.course.mapper.AgentQueryMapper;
import com.luohaoyu.course.mapper.CourseCategoryMapper;
import com.luohaoyu.course.mapper.CourseMapper;
import com.luohaoyu.course.mapper.GraduationPolicyMapper;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.luohaoyu.course.mapper.StudentCreditProgressMapper;
import com.luohaoyu.course.mapper.StudentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Agent 只读数据服务（M2）：把 M1 的规则纯函数与权威数据源组装成工具可直接返回的结构。
 *
 * 三条纪律（对应 04-需求文档 B5 / 09-技术路线 7）：
 * 1. 只读：只依赖 SELECT Mapper / StringRedisTemplate.get，不扣名额、不写 selection、不发 MQ；
 * 2. 口径唯一：已修只看 student_credit_progress 且走 CreditProgressCalculator；
 *    本学期已选单独从 selection 统计——两者绝不混算；
 * 3. 政策匹配走 PolicyMatcher；匹配不到显式抛 2007，不猜默认值。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentQueryService {

    /** 固定展示顺序：与培养方案类别一致，输出可直接对比 */
    private static final List<String> CATEGORY_ORDER =
            List.of("MAJOR_REQUIRED", "MAJOR_ELECTIVE", "GENERAL", "PUBLIC_ELECTIVE");

    private static final Map<String, String> CATEGORY_NAMES = Map.of(
            "MAJOR_REQUIRED", "专业必修",
            "MAJOR_ELECTIVE", "专业选修",
            "GENERAL", "通识",
            "PUBLIC_ELECTIVE", "校选",
            "TOTAL", "总学分",
            "UNKNOWN", "未分类");

    private final StudentMapper studentMapper;
    private final CourseMapper courseMapper;
    private final SelectionMapper selectionMapper;
    private final StudentCreditProgressMapper progressMapper;
    private final CourseCategoryMapper courseCategoryMapper;
    private final GraduationPolicyMapper graduationPolicyMapper;
    private final AgentQueryMapper agentQueryMapper;
    private final EligibilityChecker eligibilityChecker;
    private final StringRedisTemplate stringRedisTemplate;

    // ==================== FR-01 已修学分盘点 ====================

    public Map<String, Object> creditProgress(long studentId, String categoryCodeRaw) {
        Student student = requireStudent(studentId);
        String categoryCode = normalizeCategoryFilter(categoryCodeRaw);

        CreditSummary summary = summarize(studentId);
        CreditProgressCalculator.SelectedSummary selected = selectedThisTerm(studentId);
        PolicyRequirements req = tryMatchPolicy(student);

        // 类别集合 = 固定四类 + 已修里出现的其它类别（如 UNKNOWN）；按固定顺序输出
        Set<String> codeSet = new TreeSet<>(Comparator
                .comparingInt((String c) -> {
                    int i = CATEGORY_ORDER.indexOf(c);
                    return i >= 0 ? i : 999;
                })
                .thenComparing(Comparator.naturalOrder()));
        codeSet.addAll(CATEGORY_ORDER);
        codeSet.addAll(summary.byCategory().keySet());

        List<Map<String, Object>> byCategory = new ArrayList<>();
        for (String code : codeSet) {
            if ("TOTAL".equals(code)) {
                continue;
            }
            if (categoryCode != null && !categoryCode.equals(code)) {
                continue;
            }
            CreditSummary.CategoryCredit cc = summary.byCategory().get(code);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", categoryName(code));
            row.put("earned", cc == null ? 0 : cc.earned());
            row.put("passedCount", cc == null ? 0 : cc.passedCount());
            row.put("required", req == null ? null : req.requiredOf(code));
            byCategory.add(row);
        }

        List<Map<String, Object>> bySemester = new ArrayList<>();
        for (CreditSummary.SemesterCredit sc : summary.bySemester()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("semester", sc.semester());
            row.put("earned", sc.earned());
            row.put("passedCount", sc.passedCount());
            bySemester.add(row);
        }

        Map<String, Object> selectedView = new LinkedHashMap<>();
        selectedView.put("credits", selected.credits());
        selectedView.put("courseCount", selected.courseCount());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categoryFilter", categoryCode);
        out.put("earnedTotal", summary.earnedTotal());
        out.put("passedCourseCount", summary.passedCourseCount());
        out.put("selectedThisTerm", selectedView);
        out.put("byCategory", byCategory);
        out.put("bySemester", bySemester);
        out.put("policyVersion", student.getPolicyVersion());
        out.put("policyConfigured", req != null);
        return out;
    }

    // ==================== FR-02 毕业缺口审计 ====================

    public Map<String, Object> graduationAudit(long studentId) {
        Student student = requireStudent(studentId);
        CreditSummary summary = summarize(studentId);
        PolicyRequirements req = matchPolicyOrThrow(student);

        Integer totalRequired = req.totalRequired();
        if (totalRequired == null) {
            throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED,
                    "培养方案缺少 TOTAL 总学分要求：policyVersion=" + req.policyVersion());
        }
        int totalEarned = summary.earnedTotal();
        int totalRemaining = Math.max(0, totalRequired - totalEarned);
        boolean totalSatisfied = totalEarned >= totalRequired;

        List<String> codes = new ArrayList<>(req.requiredByCategory().keySet());
        codes.remove("TOTAL");
        codes.sort(Comparator
                .comparingInt((String c) -> {
                    int i = CATEGORY_ORDER.indexOf(c);
                    return i >= 0 ? i : 999;
                })
                .thenComparing(Comparator.naturalOrder()));

        List<Map<String, Object>> categories = new ArrayList<>();
        List<String> missingCategories = new ArrayList<>();
        for (String code : codes) {
            Integer required = req.requiredOf(code);
            if (required == null) {
                throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED, "培养方案缺少类别要求: " + code);
            }
            CreditSummary.CategoryCredit cc = summary.byCategory().get(code);
            int earned = cc == null ? 0 : cc.earned();
            int remaining = Math.max(0, required - earned);
            boolean satisfied = earned >= required;
            if (!satisfied) {
                missingCategories.add(code);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", categoryName(code));
            row.put("required", required);
            row.put("earned", earned);
            row.put("remaining", remaining);
            row.put("satisfied", satisfied);
            categories.add(row);
        }

        Map<String, Object> total = new LinkedHashMap<>();
        total.put("required", totalRequired);
        total.put("earned", totalEarned);
        total.put("remaining", totalRemaining);
        total.put("satisfied", totalSatisfied);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policyVersion", req.policyVersion());
        out.put("grade", student.getGrade());
        out.put("major", student.getMajor());
        out.put("total", total);
        out.put("categories", categories);
        out.put("missingCategories", missingCategories);
        out.put("totalSatisfied", totalSatisfied);
        out.put("sourceNote", sourceNote(student));
        out.put("nextStep", (totalSatisfied && missingCategories.isEmpty())
                ? "已满足当前培养方案的全部学分要求"
                : "存在未满足的毕业要求，可调用推荐/学期方案工具生成补足方案（M3 提供）");
        return out;
    }

    // ==================== FR-04 实时余量 ====================

    public Map<String, Object> courseRemaining(long courseId) {
        Course course = courseMapper.selectById(courseId);
        if (course == null || course.getStatus() == null || course.getStatus() != 1) {
            throw new BizException(ErrorCode.COURSE_NOT_FOUND);
        }
        String raw = stringRedisTemplate.opsForValue().get(CacheKeys.courseCap(courseId));
        if (raw == null) {
            throw new BizException(ErrorCode.NOT_WARMED_UP, "名额数据尚未预热，暂无法提供实时余量");
        }
        int remaining;
        try {
            remaining = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("agent|bad cap value|courseId={}|raw={}", courseId, raw);
            throw new BizException(ErrorCode.NOT_WARMED_UP, "名额数据异常，请稍后重试");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("courseId", course.getId());
        out.put("courseCode", course.getCourseCode());
        out.put("name", course.getName());
        out.put("capacity", course.getCapacity());
        out.put("remaining", remaining);
        out.put("source", "redis:course:cap");
        return out;
    }

    // ==================== 课程名/编号解析 ====================

    public Map<String, Object> resolveCourse(String queryRaw) {
        String q = queryRaw == null ? null : queryRaw.trim();
        if (q == null || q.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "query 不能为空");
        }
        if (q.length() > 64) {
            throw new BizException(ErrorCode.PARAM_ERROR, "query 过长（最多 64 字符）");
        }
        if (q.chars().anyMatch(Character::isISOControl)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "query 包含非法控制字符");
        }
        List<Map<String, Object>> rows = agentQueryMapper.searchCourses(q);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", q);
        out.put("matched", rows != null && !rows.isEmpty());
        out.put("matches", rows == null ? List.of() : rows);
        return out;
    }

    // ==================== FR-06 政策查表 ====================

    public Map<String, Object> lookupPolicy(long studentId, String topicRaw) {
        Student student = requireStudent(studentId);
        PolicyRequirements req = matchPolicyOrThrow(student);
        String topic = topicRaw == null || topicRaw.isBlank() ? null : topicRaw.trim();
        if (topic != null && topic.length() > 30) {
            throw new BizException(ErrorCode.PARAM_ERROR, "topic 过长（最多 30 字符）");
        }

        List<String> codes = new ArrayList<>();
        codes.add("TOTAL");
        for (String c : CATEGORY_ORDER) {
            if (req.requiredByCategory().containsKey(c)) {
                codes.add(c);
            }
        }
        for (String c : req.requiredByCategory().keySet()) {
            if (!"TOTAL".equals(c) && !codes.contains(c)) {
                codes.add(c);
            }
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        for (String code : codes) {
            Integer required = req.requiredOf(code);
            if (required == null) {
                continue;
            }
            if (topic != null && !topicMatches(topic, code)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", categoryName(code));
            row.put("requiredCredits", required);
            entries.add(row);
        }

        boolean matched = topic == null || !entries.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policyVersion", req.policyVersion());
        out.put("topic", topic);
        out.put("matched", matched);
        out.put("entries", entries);
        out.put("sourceNote", sourceNote(student));
        out.put("disclaimer", "仅依据结构化 graduation_policy 表回答；当前为 Demo 规则（非真实学校培养方案），仅用于演示与测试");
        out.put("message", matched
                ? (topic == null ? "以下为当前培养方案的全部结构化要求" : "以下为与主题匹配的培养方案要求")
                : "未在培养方案中找到与「" + topic + "」相关的结构化规则；当前仅支持：总学分、专业必修、专业选修、通识、校选");
        return out;
    }

    // ==================== FR-05 错误解释 ====================

    public Map<String, Object> explainError(long studentId, int code, Long courseId) {
        Student student = requireStudent(studentId);
        Course course = courseId == null ? null : courseMapper.selectById(courseId);
        Map<String, Object> evidence = new LinkedHashMap<>();
        List<String> nextSteps = new ArrayList<>();
        String reason;

        switch (code) {
            case 1001 -> {
                reason = "课程不存在或未开放";
                if (courseId != null) {
                    evidence.put("courseId", courseId);
                }
                nextSteps.add("核对课程编号，可用 resolve_course 按名称或编号查询");
                nextSteps.add("确认该课程当前处于开放选课状态");
            }
            case 1002 -> {
                reason = "课程名额已满";
                if (courseId != null) {
                    evidence.put("courseId", courseId);
                    if (course != null) {
                        evidence.put("courseName", course.getName());
                        evidence.put("capacity", course.getCapacity());
                    }
                    String capRaw = stringRedisTemplate.opsForValue().get(CacheKeys.courseCap(courseId));
                    evidence.put("remaining", capRaw == null ? null : parseIntQuietly(capRaw));
                    evidence.put("warmed", capRaw != null);
                } else {
                    evidence.put("note", "未提供 courseId，无法给出名额证据");
                }
                nextSteps.add("可改选同类别且有余量的替代课程（推荐/方案工具在 M3 提供）");
                nextSteps.add("不设候补队列，不要反复提交抢课");
            }
            case 1003 -> {
                reason = "重复选课";
                if (courseId != null) {
                    evidence.put("courseId", courseId);
                    boolean selected = agentQueryMapper.countActiveSelection(studentId, courseId) > 0;
                    boolean passed = agentQueryMapper.countPassedCourse(studentId, courseId) > 0;
                    evidence.put("duplicateType", selected ? "selected" : (passed ? "passed" : "none"));
                    if (selected) {
                        reason = "本学期已选过该课程，不能重复选课";
                    } else if (passed) {
                        reason = "该课程已修通过，不可重选";
                    } else {
                        evidence.put("note", "当前未查到该课程的已选或已修通过记录（可能为历史/并发导致的拒绝）");
                    }
                }
                nextSteps.add("在「我的课表」确认已选课程");
                nextSteps.add("已修通过的课程学分已计入已修盘点，不可重选");
            }
            case 1004 -> {
                reason = "与已选课程时间冲突";
                if (courseId != null) {
                    evidence.put("courseId", courseId);
                    evidence.put("conflicts", eligibilityChecker.conflicts(studentId, courseId));
                } else {
                    evidence.put("note", "未提供 courseId，无法定位冲突时段");
                }
                nextSteps.add("查看冲突课程与时段，改选其他时段课程");
                nextSteps.add("可在「我的课表」核对已选课程的时段");
            }
            case 1005 -> {
                reason = "超出本学期学分上限";
                Integer currentRaw = selectionMapper.sumCredits(studentId);
                int current = currentRaw == null ? 0 : currentRaw;
                int max = student.getMaxCredit() == null ? 30 : student.getMaxCredit();
                evidence.put("currentCredits", current);
                evidence.put("maxCredits", max);
                if (course != null) {
                    evidence.put("targetCourseCredit", course.getCredit());
                } else if (courseId != null) {
                    evidence.put("courseId", courseId);
                }
                nextSteps.add("退选学分较低的已选课程，或改选学分更低的课程");
            }
            case 1006 -> {
                reason = "系统繁忙（触发选课限流或学生锁等待超时）";
                evidence.put("possibleCauses",
                        List.of("短时间内请求过密触发令牌桶限流", "同一学生并发请求抢锁等待超过 500ms"));
                nextSteps.add("稍后重试，避免连续快速提交");
                nextSteps.add("如仍失败，稍后再查询实时余量");
            }
            case 1007 -> {
                reason = "选课尚未开放或名额数据未预热";
                if (courseId != null) {
                    evidence.put("courseId", courseId);
                }
                nextSteps.add("等待管理员执行预热，或稍后重试");
            }
            case 2001 -> {
                reason = "会话无效或已过期";
                nextSteps.add("重新登录并绑定会话");
            }
            case 2002 -> {
                reason = "无权访问该学生的数据";
                nextSteps.add("工具参数中不能指定 studentId，身份只取自会话");
            }
            case 2003 -> {
                reason = "工具不存在";
                nextSteps.add("检查工具名称是否正确（可通过 tools/list 查询）");
            }
            case 2004 -> {
                reason = "工具执行超时";
                nextSteps.add("稍后重试；若持续超时请联系管理员");
            }
            case 2005 -> {
                reason = "请求过于频繁（Agent 入口限流）";
                nextSteps.add("稍后重试，避免短时间连续发起大量请求");
            }
            default -> throw new BizException(ErrorCode.PARAM_ERROR, "未知错误码: " + code);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("errorCode", code);
        out.put("reason", reason);
        out.put("evidence", evidence);
        out.put("nextSteps", nextSteps);
        return out;
    }

    // ==================== 内部辅助 ====================

    private Student requireStudent(long studentId) {
        Student s = studentMapper.selectById(studentId);
        if (s == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "学生不存在: " + studentId);
        }
        return s;
    }

    private String normalizeCategoryFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String code = raw.trim().toUpperCase();
        if (!CATEGORY_ORDER.contains(code)) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "未知课程类别: " + code + "（可选: " + String.join("/", CATEGORY_ORDER) + "）");
        }
        return code;
    }

    private CreditSummary summarize(long studentId) {
        List<StudentCreditProgress> records = progressMapper.selectList(
                new QueryWrapper<StudentCreditProgress>().eq("student_id", studentId));
        return CreditProgressCalculator.summarize(records, categoryByCourse());
    }

    private CreditProgressCalculator.SelectedSummary selectedThisTerm(long studentId) {
        List<Selection> active = selectionMapper.selectList(new QueryWrapper<Selection>()
                .eq("student_id", studentId).eq("status", 1));
        Map<Long, Integer> creditByCourse = new HashMap<>();
        if (!active.isEmpty()) {
            List<Long> ids = active.stream().map(Selection::getCourseId).distinct().toList();
            for (Course c : courseMapper.selectBatchIds(ids)) {
                creditByCourse.put(c.getId(), c.getCredit() == null ? 0 : c.getCredit());
            }
        }
        return CreditProgressCalculator.selectedThisTerm(active, creditByCourse);
    }

    private Map<Long, String> categoryByCourse() {
        List<CourseCategory> rows = courseCategoryMapper.selectList(null);
        Map<Long, String> map = new HashMap<>(rows.size() * 2);
        for (CourseCategory cc : rows) {
            map.put(cc.getCourseId(), cc.getCategoryCode());
        }
        return map;
    }

    private PolicyRequirements tryMatchPolicy(Student student) {
        try {
            return PolicyMatcher.match(graduationPolicyMapper.selectList(null),
                    student.getPolicyVersion(), student.getGrade(), student.getMajor());
        } catch (PolicyNotConfiguredException e) {
            return null;
        }
    }

    private PolicyRequirements matchPolicyOrThrow(Student student) {
        try {
            return PolicyMatcher.match(graduationPolicyMapper.selectList(null),
                    student.getPolicyVersion(), student.getGrade(), student.getMajor());
        } catch (PolicyNotConfiguredException e) {
            throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED, e.getMessage());
        }
    }

    private String sourceNote(Student student) {
        List<GraduationPolicy> rows = graduationPolicyMapper.selectList(null);
        return rows.stream()
                .filter(p -> p.getPolicyVersion() != null
                        && p.getPolicyVersion().equals(student.getPolicyVersion()))
                .map(GraduationPolicy::getSourceNote)
                .filter(n -> n != null && !n.isBlank())
                .distinct()
                .sorted()
                .reduce((a, b) -> a + "；" + b)
                .orElse(null);
    }

    private static String categoryName(String code) {
        return CATEGORY_NAMES.getOrDefault(code, code);
    }

    private static boolean topicMatches(String topic, String code) {
        String t = topic.trim();
        String name = categoryName(code);
        if (name.contains(t) || code.toUpperCase().contains(t.toUpperCase())) {
            return true;
        }
        return switch (code) {
            case "TOTAL" -> t.contains("总") || t.contains("毕业") || t.contains("一共");
            case "MAJOR_REQUIRED" -> t.contains("必修") || t.contains("专业");
            case "MAJOR_ELECTIVE" -> t.contains("专业选修") || t.contains("选修");
            case "GENERAL" -> t.contains("通识");
            case "PUBLIC_ELECTIVE" -> t.contains("校选") || t.contains("公共选修");
            default -> false;
        };
    }

    private static Integer parseIntQuietly(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }
}
