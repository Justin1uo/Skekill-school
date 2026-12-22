package com.luohaoyu.course.agent.solver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案硬约束校验器单测（M3）：覆盖全部违规类型与"不短路、一次收集全部违规"语义。
 */
class PlanCheckerTest {

    private static CourseOffering offering(long id, int credit, String cat, int status,
                                           Integer remaining, TimeSlot... slots) {
        List<TimeSlot> list = List.of(slots);
        return new CourseOffering(id, "C" + id, "课程" + id, "教师", cat, cat,
                credit, 100, status, null, null, list, remaining, SlotMask.from(list));
    }

    private static PlanChecker.ValidationData data(int maxCredits, int selectedCredits,
                                                   Set<Long> selectedIds, Set<Long> passedIds,
                                                   List<OccupiedSlot> occupied,
                                                   CourseOffering... offerings) {
        Map<Long, CourseOffering> map = new java.util.LinkedHashMap<>();
        for (CourseOffering o : offerings) {
            map.put(o.courseId(), o);
        }
        return new PlanChecker.ValidationData(maxCredits, selectedCredits, selectedIds, passedIds,
                occupied, map);
    }

    @Test
    @DisplayName("合法方案：valid=true、无违规，统计学分与类别覆盖")
    void validPlan() {
        CourseOffering c1 = offering(1, 3, "MAJOR_ELECTIVE", 1, 5, new TimeSlot(1, 1, 2));
        CourseOffering c2 = offering(2, 2, "GENERAL", 1, 1, new TimeSlot(2, 3, 4));
        OccupiedSlot occ = new OccupiedSlot(10L, "已选课", new TimeSlot(3, 1, 2));
        PlanChecker.ValidationData d = data(30, 10, Set.of(10L), Set.of(),
                List.of(occ), c1, c2);

        PlanChecker.CheckResult r = PlanChecker.check(List.of(1L, 2L), d);
        assertTrue(r.valid());
        assertTrue(r.violations().isEmpty());
        assertEquals(5, r.planCredits());
        assertEquals(15, r.projectedTotalCredits());
        assertEquals(3, r.plannedByCategory().get("MAJOR_ELECTIVE"));
        assertEquals(2, r.plannedByCategory().get("GENERAL"));
    }

    @Test
    @DisplayName("不短路：一次收集重复/已修/已选/满员/未预热/关闭/不存在 全部违规")
    void collectsAllViolations() {
        CourseOffering c1 = offering(1, 2, "A", 1, 5, new TimeSlot(1, 1, 2));
        CourseOffering c2 = offering(2, 2, "A", 1, 5, new TimeSlot(2, 1, 2));
        CourseOffering c3 = offering(3, 2, "A", 1, 5, new TimeSlot(3, 1, 2));
        CourseOffering c4 = offering(4, 2, "A", 1, 0, new TimeSlot(4, 1, 2));
        CourseOffering c5 = offering(5, 2, "A", 1, null, new TimeSlot(5, 1, 2));
        CourseOffering c6 = offering(6, 2, "A", 0, 5, new TimeSlot(6, 1, 2));
        PlanChecker.ValidationData d = data(30, 0, Set.of(3L), Set.of(2L), List.of(),
                c1, c2, c3, c4, c5, c6);

        PlanChecker.CheckResult r = PlanChecker.check(List.of(1L, 1L, 2L, 3L, 4L, 5L, 6L, 7L), d);
        assertFalse(r.valid());
        List<String> types = r.violations().stream().map(PlanViolation::type).toList();
        assertTrue(types.contains("PLAN_DUPLICATE"), types.toString());
        assertTrue(types.contains("ALREADY_PASSED"), types.toString());
        assertTrue(types.contains("ALREADY_SELECTED"), types.toString());
        assertTrue(types.contains("FULL"), types.toString());
        assertTrue(types.contains("NOT_WARMED"), types.toString());
        assertTrue(types.contains("COURSE_NOT_OPEN"), types.toString());
        assertTrue(types.contains("COURSE_NOT_FOUND"), types.toString());
        assertTrue(r.violations().size() >= 7, "所有违规都应一次返回: " + r.violations().size());
        // 重复的 id 只保留一次参与其余统计
        assertEquals(7, r.uniqueRequestedIds().size());
    }

    @Test
    @DisplayName("方案内两两时段冲突 → PLAN_TIME_CONFLICT，并给出重叠时段与双方课程")
    void internalTimeConflict() {
        CourseOffering c1 = offering(1, 2, "A", 1, 5, new TimeSlot(1, 1, 2));
        CourseOffering c2 = offering(2, 2, "A", 1, 5, new TimeSlot(1, 2, 3));
        PlanChecker.ValidationData d = data(30, 0, Set.of(), Set.of(), List.of(), c1, c2);

        PlanChecker.CheckResult r = PlanChecker.check(List.of(1L, 2L), d);
        assertFalse(r.valid());
        PlanViolation v = r.violations().stream()
                .filter(x -> "PLAN_TIME_CONFLICT".equals(x.type())).findFirst().orElseThrow();
        assertEquals(1004, v.code());
        assertEquals(1L, v.evidence().get("courseIdA"));
        assertEquals(2L, v.evidence().get("courseIdB"));
        assertTrue(String.valueOf(v.evidence().get("overlappingSlots")).contains("1:2"));
    }

    @Test
    @DisplayName("与已选课程冲突 → TIME_CONFLICT_SELECTED，证据含冲突已选课程与时段")
    void selectedTimeConflict() {
        CourseOffering c1 = offering(1, 2, "A", 1, 5, new TimeSlot(1, 1, 2));
        OccupiedSlot occ = new OccupiedSlot(9L, "已选课", new TimeSlot(1, 2, 3));
        PlanChecker.ValidationData d = data(30, 2, Set.of(9L), Set.of(), List.of(occ), c1);

        PlanChecker.CheckResult r = PlanChecker.check(List.of(1L), d);
        assertFalse(r.valid());
        PlanViolation v = r.violations().stream()
                .filter(x -> "TIME_CONFLICT_SELECTED".equals(x.type())).findFirst().orElseThrow();
        assertEquals(1004, v.code());
        assertEquals(9L, v.evidence().get("conflictCourseId"));
        assertEquals("已选课", v.evidence().get("conflictCourseName"));
        assertTrue(String.valueOf(v.evidence().get("overlappingSlots")).contains("1:2"));
    }

    @Test
    @DisplayName("学分超上限 → CREDIT_EXCEEDED；已选课程不重复计学分")
    void creditExceededAndNoDoubleCountForSelected() {
        CourseOffering c1 = offering(1, 3, "A", 1, 5, new TimeSlot(1, 1, 2));
        PlanChecker.ValidationData d1 = data(10, 8, Set.of(), Set.of(), List.of(), c1);
        PlanChecker.CheckResult r1 = PlanChecker.check(List.of(1L), d1);
        assertFalse(r1.valid());
        PlanViolation v = r1.violations().stream()
                .filter(x -> "CREDIT_EXCEEDED".equals(x.type())).findFirst().orElseThrow();
        assertEquals(1005, v.code());
        assertEquals(11, v.evidence().get("projectedTotalCredits"));
        assertEquals(10, v.evidence().get("maxCredits"));

        // 已选课程：报 ALREADY_SELECTED，但它的学分已在 selectedCredits 中，不重复计入方案学分
        CourseOffering selected = offering(10, 5, "A", 1, 5, new TimeSlot(2, 1, 2));
        PlanChecker.ValidationData d2 = data(10, 8, Set.of(10L), Set.of(), List.of(), selected);
        PlanChecker.CheckResult r2 = PlanChecker.check(List.of(10L), d2);
        assertEquals(0, r2.planCredits());
        assertEquals(8, r2.projectedTotalCredits());
        assertTrue(r2.violations().stream().noneMatch(x -> "CREDIT_EXCEEDED".equals(x.type())));
        assertTrue(r2.violations().stream().anyMatch(x -> "ALREADY_SELECTED".equals(x.type())));
    }

    @Test
    @DisplayName("课程无排课时段 → NO_SCHEDULE")
    void noSchedule() {
        CourseOffering c1 = offering(1, 2, "A", 1, 5);
        PlanChecker.ValidationData d = data(30, 0, Set.of(), Set.of(), List.of(), c1);
        PlanChecker.CheckResult r = PlanChecker.check(List.of(1L), d);
        assertFalse(r.valid());
        PlanViolation v = r.violations().stream()
                .filter(x -> "NO_SCHEDULE".equals(x.type())).findFirst().orElseThrow();
        assertEquals(1001, v.code());
        assertEquals(1L, v.evidence().get("courseId"));
    }
}
