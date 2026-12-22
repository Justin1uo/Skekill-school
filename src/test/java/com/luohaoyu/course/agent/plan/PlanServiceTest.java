package com.luohaoyu.course.agent.plan;

import com.luohaoyu.course.agent.rule.CreditSummary;
import com.luohaoyu.course.agent.rule.PolicyRequirements;
import com.luohaoyu.course.agent.solver.CourseOffering;
import com.luohaoyu.course.agent.solver.OccupiedSlot;
import com.luohaoyu.course.agent.solver.PlanSolver;
import com.luohaoyu.course.agent.solver.PlanViolation;
import com.luohaoyu.course.agent.solver.SlotMask;
import com.luohaoyu.course.agent.solver.SolverOutcome;
import com.luohaoyu.course.agent.solver.SolverProblem;
import com.luohaoyu.course.agent.solver.TimeSlot;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.domain.entity.Student;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L2 规划服务单测（M3）：候选过滤/校验/参考解组装/退选影响/对比/替代推荐（loader 用快照 mock）。
 */
@ExtendWith(MockitoExtension.class)
class PlanServiceTest {

    private static final long STUDENT = 1L;
    private static final String CORE = "MAJOR_ELECTIVE";
    private static final String GENERAL = "GENERAL";

    @Mock
    private PlanDataLoader loader;
    @Mock
    private PlanSolver solver;
    @Mock
    private PlanValidator validator;

    private PlanService service;

    @BeforeEach
    void setUp() {
        service = new PlanService(loader, solver, validator, true, 50);
        lenient().when(solver.nodeBudget()).thenReturn(50000);
        lenient().when(solver.timeBudgetMs()).thenReturn(200L);
    }

    private static CourseOffering offering(long id, int credit, String cat, Integer remaining,
                                           TimeSlot... slots) {
        return offering(id, credit, cat, remaining, 1, slots);
    }

    private static CourseOffering offering(long id, int credit, String cat, Integer remaining,
                                           int status, TimeSlot... slots) {
        List<TimeSlot> list = List.of(slots);
        return new CourseOffering(id, "C" + id, "课程" + id, "教师", cat, PlanCategories.name(cat),
                credit, 100, status, "简介", "标签", list, remaining, SlotMask.from(list));
    }

    private static StudentPlanContext ctx(int maxCredits, int selectedCredits, Set<Long> selectedIds,
                                          Map<String, Integer> selectedByCat, Set<Long> passedIds,
                                          List<OccupiedSlot> occupied, Map<String, Integer> gaps,
                                          int totalGap, List<CourseOffering> catalog) {
        Student s = new Student();
        s.setId(STUDENT);
        s.setMaxCredit(maxCredits);
        s.setGrade("2024");
        s.setMajor("计算机");
        s.setPolicyVersion("DEMO-2026B");
        Map<String, Integer> req = new LinkedHashMap<>();
        req.put("TOTAL", 160);
        for (String code : gaps.keySet()) {
            req.put(code, 20 + gaps.get(code));
        }
        PolicyRequirements policy = new PolicyRequirements("DEMO-2026B", req);
        CreditSummary summary = new CreditSummary(10, 2, Map.of(), List.of());
        Map<Long, CourseOffering> byId = new LinkedHashMap<>();
        for (CourseOffering o : catalog) {
            byId.put(o.courseId(), o);
        }
        SlotMask mask = SlotMask.from(occupied.stream().map(OccupiedSlot::slot).toList());
        return new StudentPlanContext(STUDENT, s, maxCredits, summary, policy, gaps, totalGap,
                selectedCredits, selectedIds, selectedByCat, passedIds, occupied, mask,
                catalog, byId);
    }

    private static Map<String, Integer> ordered(Object... pairs) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], (Integer) pairs[i + 1]);
        }
        return m;
    }

    @Test
    @DisplayName("list_candidates：只做硬过滤与确定性展示排序，不输出推荐结论；原因计数可审计")
    void listCandidatesFiltersHardConstraints() {
        Map<String, Integer> gaps = ordered(CORE, 4, GENERAL, 0);
        OccupiedSlot occ = new OccupiedSlot(5L, "已选课", new TimeSlot(5, 1, 2));
        List<CourseOffering> catalog = List.of(
                offering(1, 2, CORE, 5, new TimeSlot(1, 1, 2)),          // 合格
                offering(2, 3, CORE, 0, new TimeSlot(2, 1, 2)),          // full
                offering(3, 2, CORE, null, new TimeSlot(2, 3, 4)),       // notWarmed
                offering(4, 2, CORE, 5, new TimeSlot(2, 5, 6)),          // passed
                offering(5, 2, CORE, 5, new TimeSlot(2, 7, 8)),          // selected
                offering(6, 2, CORE, 5, new TimeSlot(5, 2, 3)),          // timeConflict
                offering(7, 2, GENERAL, 5, new TimeSlot(3, 1, 2)),       // gapSatisfied
                offering(8, 5, CORE, 5, new TimeSlot(3, 3, 4)),          // exceedsCategoryGap
                offering(9, 4, CORE, 1, new TimeSlot(4, 1, 2)),          // 合格
                offering(10, 2, CORE, 5, 0, new TimeSlot(4, 3, 4))       // 关闭：直接跳过
        );
        StudentPlanContext c = ctx(30, 2, Set.of(5L), Map.of(CORE, 2), Set.of(4L),
                List.of(occ), gaps, 4, catalog);
        when(loader.load(STUDENT)).thenReturn(c);

        Map<String, Object> res = service.listCandidates(STUDENT, null, 10);

        assertEquals(2, res.get("totalEligible"));
        assertEquals(2, res.get("returned"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) res.get("items");
        assertEquals(9L, items.get(0).get("courseId"), "展示排序：学分高者在前（确定性）");
        assertEquals(1L, items.get(1).get("courseId"));
        assertEquals("标签", items.get(0).get("tags"));
        @SuppressWarnings("unchecked")
        Map<String, Integer> excluded = (Map<String, Integer>) res.get("excluded");
        assertEquals(1, excluded.get("full"));
        assertEquals(1, excluded.get("notWarmed"));
        assertEquals(1, excluded.get("alreadyPassed"));
        assertEquals(1, excluded.get("alreadySelected"));
        assertEquals(1, excluded.get("timeConflict"));
        assertEquals(1, excluded.get("gapSatisfied"));
        assertEquals(1, excluded.get("exceedsCategoryGap"));
        assertFalse(excluded.containsKey("notOpen"), "关闭课程直接忽略，不计入原因");
        assertTrue(String.valueOf(res.get("message")).contains("不代表推荐结论"));
    }

    @Test
    @DisplayName("list_candidates：未知类别/超出 limit 范围 → 400，不读数据")
    void listCandidatesParamValidation() {
        BizException e1 = assertThrows(BizException.class,
                () -> service.listCandidates(STUDENT, "NOT_A_CATEGORY", 5));
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), e1.getErrorCode().getCode());
        BizException e2 = assertThrows(BizException.class,
                () -> service.listCandidates(STUDENT, null, 11));
        assertEquals(400, e2.getErrorCode().getCode());
        verify(loader, never()).load(anyLong());
    }

    @Test
    @DisplayName("validate_plan：收集重复与满员违规，返回学分/类别覆盖统计")
    void validatePlanCollectsViolationsAndStats() {
        Map<String, Integer> gaps = ordered(CORE, 4);
        List<CourseOffering> catalog = List.of(
                offering(1, 2, CORE, 5, new TimeSlot(1, 1, 2)),
                offering(2, 3, CORE, 0, new TimeSlot(2, 1, 2)));
        StudentPlanContext c = ctx(30, 0, Set.of(), Map.of(), Set.of(), List.of(), gaps, 4, catalog);
        when(loader.load(STUDENT)).thenReturn(c);

        Map<String, Object> res = service.validatePlan(STUDENT, List.of(1L, 2L, 1L));

        assertEquals(false, res.get("valid"));
        assertEquals(2, res.get("violationCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> violations = (List<Map<String, Object>>) res.get("violations");
        assertTrue(violations.stream().anyMatch(v -> "PLAN_DUPLICATE".equals(v.get("type"))));
        assertTrue(violations.stream().anyMatch(v -> "FULL".equals(v.get("type"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) res.get("summary");
        assertEquals(5, summary.get("planCredits"));
        assertEquals(5, summary.get("projectedTotalCredits"));
        assertEquals(true, summary.get("withinCreditLimit"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> coverage = (List<Map<String, Object>>) res.get("categoryCoverage");
        assertEquals(0, coverage.get(0).get("gapAfter"));
        assertEquals(4, coverage.get(0).get("covered"));
    }

    @Test
    @DisplayName("plan_semester：默认目标=min(剩余额度,总缺口)，组装 feasible/未满足项，严格模式传入求解器")
    void planSemesterAssemblesOutcome() {
        Map<String, Integer> gaps = ordered(CORE, 4, GENERAL, 0);
        List<CourseOffering> catalog = List.of(offering(1, 2, CORE, 5, new TimeSlot(1, 1, 2)));
        StudentPlanContext c = ctx(30, 2, Set.of(), Map.of(), Set.of(), List.of(), gaps, 4, catalog);
        when(loader.load(STUDENT)).thenReturn(c);
        SolverOutcome outcome = new SolverOutcome(List.of(1L), 2, ordered(CORE, 2, GENERAL, 0),
                2, 2, 2, true, false, 12, 3L);
        when(solver.solve(any(SolverProblem.class))).thenReturn(outcome);
        when(validator.validateFresh(STUDENT, List.of(1L))).thenReturn(List.of());

        Map<String, Object> res = service.planSemester(STUDENT, null, List.of(CORE), null);

        ArgumentCaptor<SolverProblem> cap = ArgumentCaptor.forClass(SolverProblem.class);
        verify(solver).solve(cap.capture());
        SolverProblem problem = cap.getValue();
        assertEquals(4, problem.roomCredits(), "求解上限 = min(剩余额度 28, 目标学分 4)，方案不超目标");
        assertEquals(4, problem.targetCredits(), "默认目标 = min(room 28, totalGap 4)");
        assertEquals(List.of(CORE), problem.preferredCategories());
        assertEquals(1, problem.candidates().size());
        assertTrue(problem.strictGap());

        assertEquals(false, res.get("feasible"), "方案 2 学分 < 目标 4 学分");
        assertEquals(true, res.get("optimal"));
        assertEquals(2, res.get("totalCredits"));
        assertEquals(4, res.get("targetCreditsEffective"));
        @SuppressWarnings("unchecked")
        List<String> unmet = (List<String>) res.get("unmetConstraints");
        assertEquals(1, unmet.size());
        assertTrue(unmet.get(0).contains("目标学分 4"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> remaining = (List<Map<String, Object>>) res.get("remainingGaps");
        assertEquals(1, remaining.size());
        assertEquals(2, remaining.get(0).get("remaining"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plan = (List<Map<String, Object>>) res.get("plan");
        assertEquals(1, plan.size());
        assertEquals(1L, plan.get(0).get("courseId"));
    }

    @Test
    @DisplayName("plan_semester：达到目标 → feasible=true；目标超剩余额度 → 如实列入未满足约束")
    void planSemesterFeasibleAndOverRoom() {
        Map<String, Integer> gaps = ordered(CORE, 4);
        List<CourseOffering> catalog = List.of(offering(1, 2, CORE, 5, new TimeSlot(1, 1, 2)));
        StudentPlanContext c = ctx(30, 2, Set.of(), Map.of(), Set.of(), List.of(), gaps, 4, catalog);
        when(loader.load(STUDENT)).thenReturn(c);
        when(solver.solve(any(SolverProblem.class))).thenReturn(
                new SolverOutcome(List.of(1L), 2, ordered(CORE, 2), 2, 0, 0, true, false, 5, 1L));
        when(validator.validateFresh(STUDENT, List.of(1L))).thenReturn(List.of());

        Map<String, Object> ok = service.planSemester(STUDENT, 2, null, null);
        assertEquals(true, ok.get("feasible"));
        assertTrue(((List<?>) ok.get("unmetConstraints")).isEmpty());

        Map<String, Object> over = service.planSemester(STUDENT, 40, null, null);
        assertEquals(false, over.get("feasible"));
        @SuppressWarnings("unchecked")
        List<String> unmet = (List<String>) over.get("unmetConstraints");
        assertTrue(unmet.stream().anyMatch(s -> s.contains("超出本学期可选学分额度 28")), unmet.toString());
    }

    @Test
    @DisplayName("plan_semester：独立校验器报违规 → 500（视为内部 bug，不静默返回）")
    void planSemesterSelfCheckFailure() {
        Map<String, Integer> gaps = ordered(CORE, 4);
        List<CourseOffering> catalog = List.of(offering(1, 2, CORE, 5, new TimeSlot(1, 1, 2)));
        StudentPlanContext c = ctx(30, 0, Set.of(), Map.of(), Set.of(), List.of(), gaps, 4, catalog);
        when(loader.load(STUDENT)).thenReturn(c);
        when(solver.solve(any(SolverProblem.class))).thenReturn(
                new SolverOutcome(List.of(1L), 2, ordered(CORE, 2), 2, 0, 2, true, false, 5, 1L));
        when(validator.validateFresh(STUDENT, List.of(1L))).thenReturn(
                List.of(new PlanViolation(1004, "TIME_CONFLICT_SELECTED", 1L, "bad", Map.of())));

        BizException e = assertThrows(BizException.class,
                () -> service.planSemester(STUDENT, 2, null, null));
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), e.getErrorCode().getCode());
    }

    @Test
    @DisplayName("analyze_drop_impact：非已选课程 → 400；已选课程正确计算学分/缺口/释放名额")
    void dropImpact() {
        CourseOffering target = offering(1, 2, CORE, 7, new TimeSlot(1, 1, 2));
        StudentPlanContext c = ctx(30, 5, Set.of(1L), Map.of(CORE, 5), Set.of(), List.of(),
                ordered(CORE, 6, GENERAL, 0), 8, List.of(target));
        when(loader.load(STUDENT)).thenReturn(c);

        BizException e = assertThrows(BizException.class, () -> service.dropImpact(STUDENT, 2L));
        assertEquals(400, e.getErrorCode().getCode());

        Map<String, Object> res = service.dropImpact(STUDENT, 1L);
        @SuppressWarnings("unchecked")
        Map<String, Object> sc = (Map<String, Object>) res.get("selectedCredits");
        assertEquals(5, sc.get("before"));
        assertEquals(3, sc.get("after"));
        assertEquals(-2, sc.get("delta"));
        @SuppressWarnings("unchecked")
        Map<String, Object> pg = (Map<String, Object>) res.get("projectedGaps");
        assertEquals(1, pg.get("categoryBefore"));
        assertEquals(3, pg.get("categoryAfter"));
        assertEquals(2, pg.get("categoryIncrease"));
        assertEquals(3, pg.get("totalBefore"));
        assertEquals(5, pg.get("totalAfter"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rel = (Map<String, Object>) res.get("releasedCapacity");
        assertEquals(1, rel.get("seatsReleased"));
        assertEquals(7, rel.get("redisRemainingBefore"));
        assertEquals(8, rel.get("redisRemainingAfterEstimated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> cf = (Map<String, Object>) res.get("creditFloor");
        assertEquals(false, cf.get("configured"));
    }

    @Test
    @DisplayName("compare_courses：冲突/余量/已修已选/缺口贡献字段齐全，参数校验严格")
    void compareCourses() {
        OccupiedSlot occ = new OccupiedSlot(9L, "已选课", new TimeSlot(1, 2, 3));
        List<CourseOffering> catalog = List.of(
                offering(1, 3, CORE, 4, new TimeSlot(1, 1, 2)),
                offering(2, 2, GENERAL, 0, new TimeSlot(2, 1, 2)));
        StudentPlanContext c = ctx(30, 2, Set.of(9L), Map.of(), Set.of(), List.of(occ),
                ordered(CORE, 4, GENERAL, 2), 6, catalog);
        when(loader.load(STUDENT)).thenReturn(c);

        Map<String, Object> res = service.compareCourses(STUDENT, List.of(1L, 2L));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> courses = (List<Map<String, Object>>) res.get("courses");
        assertEquals(2, courses.size());
        Map<String, Object> r1 = courses.get(0);
        assertEquals(true, r1.get("conflictWithSelected"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) r1.get("conflicts");
        assertEquals(9L, conflicts.get(0).get("courseId"));
        assertEquals("已选课", conflicts.get(0).get("courseName"));
        assertEquals(true, String.valueOf(conflicts.get(0).get("overlappingSlots")).contains("1:2"));
        assertEquals(3, r1.get("gapContributionIfPassed"));
        assertEquals(1, r1.get("categoryGapAfterIfPassed"));
        assertEquals(true, r1.get("withinCreditLimit"));

        Map<String, Object> r2 = courses.get(1);
        assertEquals(false, r2.get("conflictWithSelected"));
        assertEquals(0, r2.get("remaining"));
        assertEquals(true, r2.get("warmed"));
        assertEquals(2, r2.get("gapContributionIfPassed"));
        assertEquals(0, r2.get("categoryGapAfterIfPassed"));

        assertThrows(BizException.class, () -> service.compareCourses(STUDENT, List.of(1L, 1L)));
        assertThrows(BizException.class, () -> service.compareCourses(STUDENT, List.of(1L)));
        assertThrows(BizException.class, () -> service.compareCourses(STUDENT, List.of(1L, 99L)));
    }

    @Test
    @DisplayName("find_alternatives：同类别/有余量/不冲突，按时段距离→学分差→课程号排序；limit 范围校验")
    void findAlternatives() {
        List<CourseOffering> catalog = List.of(
                offering(5, 2, CORE, 0, new TimeSlot(1, 1, 2)),    // 目标（已满）
                offering(6, 2, CORE, 3, new TimeSlot(1, 1, 2)),    // 距离 0、学分相同
                offering(7, 4, CORE, 2, new TimeSlot(1, 3, 4)),    // 距离 1、多 2 学分
                offering(9, 2, CORE, 0, new TimeSlot(2, 1, 2)),    // 满员
                offering(10, 2, CORE, 1, new TimeSlot(1, 1, 2)),   // 距离 0、学分相同、ID 更大
                offering(8, 2, GENERAL, 5, new TimeSlot(1, 1, 2))  // 不同类别
        );
        StudentPlanContext c = ctx(30, 0, Set.of(), Map.of(), Set.of(), List.of(),
                ordered(CORE, 4, GENERAL, 2), 6, catalog);
        when(loader.load(STUDENT)).thenReturn(c);

        Map<String, Object> res = service.findAlternatives(STUDENT, 5L, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) res.get("items");
        assertEquals(3, items.size());
        assertEquals(6L, items.get(0).get("courseId"));
        assertEquals(10L, items.get(1).get("courseId"));
        assertEquals(7L, items.get(2).get("courseId"));
        assertEquals(0, items.get(0).get("scheduleDistance"));
        assertEquals(1, items.get(2).get("scheduleDistance"));
        assertEquals(2, items.get(2).get("creditDelta"));
        assertEquals(false, res.get("hasMore"));
        @SuppressWarnings("unchecked")
        Map<String, Integer> excluded = (Map<String, Integer>) res.get("excluded");
        assertEquals(1, excluded.get("full"));

        assertThrows(BizException.class, () -> service.findAlternatives(STUDENT, 5L, 4));
        BizException notFound = assertThrows(BizException.class,
                () -> service.findAlternatives(STUDENT, 99L, null));
        assertEquals(1001, notFound.getErrorCode().getCode());
    }
}
