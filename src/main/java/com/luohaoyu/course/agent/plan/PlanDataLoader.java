package com.luohaoyu.course.agent.plan;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.luohaoyu.course.agent.rule.CreditProgressCalculator;
import com.luohaoyu.course.agent.rule.CreditSummary;
import com.luohaoyu.course.agent.rule.PolicyMatcher;
import com.luohaoyu.course.agent.rule.PolicyNotConfiguredException;
import com.luohaoyu.course.agent.rule.PolicyRequirements;
import com.luohaoyu.course.agent.solver.CourseOffering;
import com.luohaoyu.course.agent.solver.OccupiedSlot;
import com.luohaoyu.course.agent.solver.SlotMask;
import com.luohaoyu.course.agent.solver.TimeSlot;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.domain.entity.CourseCategory;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.domain.entity.StudentCreditProgress;
import com.luohaoyu.course.mapper.AgentQueryMapper;
import com.luohaoyu.course.mapper.CourseCategoryMapper;
import com.luohaoyu.course.mapper.GraduationPolicyMapper;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.luohaoyu.course.mapper.StudentCreditProgressMapper;
import com.luohaoyu.course.mapper.StudentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * L2 规划数据装载器（M3）：只读地把 DB/Redis 装配为 {@link StudentPlanContext}。
 *
 * ★ 只 SELECT / Redis multiGet，不写任何状态；与写链路复用同一批表与口径：
 *   - 已选时段来自 selection × course_schedule（DB 当前已选，不是 Redis 缓存）
 *   - 名额来自 Redis course:cap:* 一次 multiGet（50 门课规模，避免逐课 N+1）
 *   - 培养方案未配置 / 缺 TOTAL 或缺类别要求 → 2007，不猜默认值
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlanDataLoader {

    private static final int DEFAULT_MAX_CREDIT = 30;

    private final StudentMapper studentMapper;
    private final SelectionMapper selectionMapper;
    private final StudentCreditProgressMapper progressMapper;
    private final CourseCategoryMapper courseCategoryMapper;
    private final GraduationPolicyMapper graduationPolicyMapper;
    private final AgentQueryMapper agentQueryMapper;
    private final StringRedisTemplate stringRedisTemplate;

    public StudentPlanContext load(long studentId) {
        Student student = studentMapper.selectById(studentId);
        if (student == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "学生不存在: " + studentId);
        }
        int maxCredits = student.getMaxCredit() == null ? DEFAULT_MAX_CREDIT : student.getMaxCredit();

        // 已修汇总（口径唯一：CreditProgressCalculator）
        List<StudentCreditProgress> progressRows = progressMapper.selectList(
                new QueryWrapper<StudentCreditProgress>().eq("student_id", studentId));
        List<CourseCategory> categoryRows = courseCategoryMapper.selectList(null);
        Map<Long, String> categoryByCourse = new HashMap<>(categoryRows.size() * 2);
        for (CourseCategory cc : categoryRows) {
            if (cc.getCourseId() != null) {
                categoryByCourse.put(cc.getCourseId(), cc.getCategoryCode());
            }
        }
        CreditSummary summary = CreditProgressCalculator.summarize(progressRows, categoryByCourse);

        // 培养方案匹配（匹配不到 → 2007，不兜底）
        PolicyRequirements policy;
        try {
            policy = PolicyMatcher.match(graduationPolicyMapper.selectList(null),
                    student.getPolicyVersion(), student.getGrade(), student.getMajor());
        } catch (PolicyNotConfiguredException e) {
            throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED, e.getMessage());
        }
        Integer totalRequired = policy.totalRequired();
        if (totalRequired == null) {
            throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED,
                    "培养方案缺少 TOTAL 总学分要求：policyVersion=" + policy.policyVersion());
        }

        // 类别缺口（有序：按固定四类顺序，其余按名称）
        List<String> reqCats = new ArrayList<>(policy.requiredByCategory().keySet());
        reqCats.remove("TOTAL");
        reqCats.sort(Comparator
                .comparingInt(PlanCategories::orderIndex)
                .thenComparing(Comparator.naturalOrder()));
        Map<String, Integer> gaps = new LinkedHashMap<>();
        for (String code : reqCats) {
            Integer required = policy.requiredOf(code);
            if (required == null) {
                throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED, "培养方案缺少类别要求: " + code);
            }
            CreditSummary.CategoryCredit cc = summary.byCategory().get(code);
            int earned = cc == null ? 0 : cc.earned();
            gaps.put(code, Math.max(0, required - earned));
        }
        int totalGap = Math.max(0, totalRequired - summary.earnedTotal());

        // 本学期已选（学分/课程集合/按类别学分）
        Integer sumRaw = selectionMapper.sumCredits(studentId);
        int selectedCredits = sumRaw == null ? 0 : sumRaw;
        Set<Long> selectedIds = new LinkedHashSet<>(agentQueryMapper.selectActiveCourseIds(studentId));
        Map<String, Integer> selectedByCat = new HashMap<>();
        for (Map<String, Object> row : agentQueryMapper.selectSelectedCreditsByCategory(studentId)) {
            String code = row.get("categoryCode") == null ? "UNKNOWN" : String.valueOf(row.get("categoryCode"));
            selectedByCat.put(code, toInt(row.get("credits")));
        }

        // 已修通过课程集合
        Set<Long> passedIds = new HashSet<>(agentQueryMapper.selectPassedCourseIds(studentId));

        // 已选时段（冲突检测权威来源 = DB selection）
        List<OccupiedSlot> occupied = new ArrayList<>();
        for (Map<String, Object> row : agentQueryMapper.selectStudentOccupiedSlotRows(studentId)) {
            occupied.add(new OccupiedSlot(
                    toLong(row.get("courseId")),
                    row.get("courseName") == null ? "" : String.valueOf(row.get("courseName")),
                    new TimeSlot(toInt(row.get("dayOfWeek")),
                            toInt(row.get("startPeriod")), toInt(row.get("endPeriod")))));
        }
        SlotMask occupiedMask = SlotMask.from(occupied.stream().map(OccupiedSlot::slot).toList());

        // 全部课程时段（一次取回后分组）
        Map<Long, List<TimeSlot>> schedulesByCourse = new HashMap<>();
        for (Map<String, Object> row : agentQueryMapper.selectAllCourseSchedules()) {
            long cid = toLong(row.get("courseId"));
            schedulesByCourse.computeIfAbsent(cid, k -> new ArrayList<>())
                    .add(new TimeSlot(toInt(row.get("dayOfWeek")),
                            toInt(row.get("startPeriod")), toInt(row.get("endPeriod"))));
        }

        // 课程目录 + Redis 余量（multiGet 一次）
        List<Map<String, Object>> catalogRows = agentQueryMapper.selectCourseCatalog();
        List<String> capKeys = new ArrayList<>(catalogRows.size());
        for (Map<String, Object> row : catalogRows) {
            capKeys.add(CacheKeys.courseCap(toLong(row.get("courseId"))));
        }
        List<String> capValues = capKeys.isEmpty() ? List.of() : stringRedisTemplate.opsForValue().multiGet(capKeys);
        List<CourseOffering> catalog = new ArrayList<>(catalogRows.size());
        Map<Long, CourseOffering> byId = new HashMap<>(catalogRows.size() * 2);
        for (int i = 0; i < catalogRows.size(); i++) {
            Map<String, Object> row = catalogRows.get(i);
            long cid = toLong(row.get("courseId"));
            String rawCap = capValues != null && i < capValues.size() ? capValues.get(i) : null;
            Integer remaining = parseRemaining(rawCap, cid);
            List<TimeSlot> slots = schedulesByCourse.getOrDefault(cid, List.of());
            String rawCat = row.get("categoryCode") == null ? "UNKNOWN" : String.valueOf(row.get("categoryCode"));
            String catName = row.get("categoryName") == null
                    ? PlanCategories.name(rawCat) : String.valueOf(row.get("categoryName"));
            CourseOffering offering = new CourseOffering(
                    cid,
                    row.get("courseCode") == null ? "" : String.valueOf(row.get("courseCode")),
                    row.get("name") == null ? "" : String.valueOf(row.get("name")),
                    row.get("teacher") == null ? null : String.valueOf(row.get("teacher")),
                    rawCat,
                    catName,
                    toInt(row.get("credit")),
                    toInt(row.get("capacity")),
                    row.get("status") == null ? 0 : toInt(row.get("status")),
                    row.get("description") == null ? null : String.valueOf(row.get("description")),
                    row.get("tags") == null ? null : String.valueOf(row.get("tags")),
                    slots,
                    remaining,
                    SlotMask.from(slots));
            catalog.add(offering);
            byId.put(cid, offering);
        }

        return new StudentPlanContext(
                studentId,
                student,
                maxCredits,
                summary,
                policy,
                Collections.unmodifiableMap(gaps),
                totalGap,
                selectedCredits,
                Collections.unmodifiableSet(selectedIds),
                Collections.unmodifiableMap(selectedByCat),
                Collections.unmodifiableSet(passedIds),
                List.copyOf(occupied),
                occupiedMask,
                List.copyOf(catalog),
                Collections.unmodifiableMap(byId));
    }

    private static Integer parseRemaining(String raw, long courseId) {
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("plan|bad cap value|courseId={}|raw={}", courseId, raw);
            return null;
        }
    }

    private static int toInt(Object o) {
        if (o == null) {
            return 0;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        return (int) Double.parseDouble(String.valueOf(o).trim());
    }

    private static long toLong(Object o) {
        if (o == null) {
            return 0L;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(o).trim());
    }
}
