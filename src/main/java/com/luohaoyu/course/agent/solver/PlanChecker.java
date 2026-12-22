package com.luohaoyu.course.agent.solver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 方案硬约束校验器（纯函数，M3）。
 *
 * ★ 两个调用方、同一套口径：
 *   1. validate_plan 工具（对 LLM 开放）：LLM 自己拼的方案 → 这里收集【全部】违规项，不短路，
 *      让 LLM 一次拿到所有需要修的点；
 *   2. 求解器自检：PlanValidator 重新读一份数据快照校验 plan_semester 的输出，有违规视为 bug。
 *
 * ★ 校验范围（只做硬约束，不评价偏好、不判断"够不够好"——那是 LLM 的职责）：
 *   - 课程存在且开放、有排课时段
 *   - 方案内不重复；未在已修通过/本学期已选集合中
 *   - 名额已预热且 > 0（权威值来自 Redis course:cap:* 的快照）
 *   - 方案内部两两不冲突；与当前已选课程不冲突
 *   - 已选学分 + 方案学分 ≤ student.max_credit（方案内已选的课程不重复计学分）
 */
public final class PlanChecker {

    private PlanChecker() {
    }

    /** 校验所需的只读数据快照（由调用方从 DB/Redis 一次性装载） */
    public record ValidationData(
            int maxCredits,
            int selectedCredits,
            Set<Long> selectedCourseIds,
            Set<Long> passedCourseIds,
            List<OccupiedSlot> occupiedSlots,
            Map<Long, CourseOffering> offerings) {
    }

    /** 校验结果：valid + 违规清单 + 学分/类别统计（供 validate_plan 一并返回） */
    public record CheckResult(
            boolean valid,
            List<PlanViolation> violations,
            List<Long> uniqueRequestedIds,
            int planCredits,
            int projectedTotalCredits,
            Map<String, Integer> plannedByCategory) {
    }

    public static CheckResult check(List<Long> requestedIds, ValidationData data) {
        List<PlanViolation> violations = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        List<Long> uniqueIds = new ArrayList<>();

        // ① 方案内重复（同 id 多次出现）→ 每个重复项都给出违规，但只保留一次参与后续校验
        for (Long id : requestedIds) {
            if (id == null) {
                continue;
            }
            if (!seen.add(id)) {
                violations.add(new PlanViolation(1003, "PLAN_DUPLICATE", id,
                        "方案内重复出现课程 " + id + "，不允许重复课程",
                        Map.of("courseId", id)));
                continue;
            }
            uniqueIds.add(id);
        }

        // ② 逐门：存在/开放/已修/已选/排课/余量
        List<CourseOffering> openCourses = new ArrayList<>();
        Map<Long, CourseOffering> usable = new LinkedHashMap<>();
        for (Long id : uniqueIds) {
            CourseOffering o = data.offerings().get(id);
            if (o == null) {
                violations.add(new PlanViolation(1001, "COURSE_NOT_FOUND", id,
                        "课程不存在: " + id, Map.of("courseId", id)));
                continue;
            }
            if (!o.open()) {
                violations.add(new PlanViolation(1001, "COURSE_NOT_OPEN", id,
                        "课程未开放: " + o.name() + "（status=" + o.status() + "）",
                        Map.of("courseId", id, "status", o.status())));
                continue;
            }
            boolean selected = data.selectedCourseIds().contains(id);
            boolean passed = data.passedCourseIds().contains(id);
            if (passed) {
                violations.add(new PlanViolation(1003, "ALREADY_PASSED", id,
                        "该课程已修通过，不可重选: " + o.name(),
                        Map.of("courseId", id, "courseName", o.name())));
            }
            if (selected) {
                violations.add(new PlanViolation(1003, "ALREADY_SELECTED", id,
                        "本学期已选过该课程，不能重复选课: " + o.name(),
                        Map.of("courseId", id, "courseName", o.name())));
            }
            if (o.schedules().isEmpty()) {
                violations.add(new PlanViolation(1001, "NO_SCHEDULE", id,
                        "课程无排课时段，无法校验时间冲突: " + o.name(),
                        Map.of("courseId", id, "courseName", o.name())));
            }
            if (o.remaining() == null) {
                violations.add(new PlanViolation(1007, "NOT_WARMED", id,
                        "名额数据未预热，无法确认余量: " + o.name(),
                        Map.of("courseId", id, "courseName", o.name())));
            } else if (o.remaining() <= 0) {
                violations.add(new PlanViolation(1002, "FULL", id,
                        "名额已满: " + o.name(),
                        Map.of("courseId", id, "courseName", o.name(), "remaining", o.remaining())));
            }
            usable.put(id, o);
            openCourses.add(o);
        }

        // ③ 方案内部两两时段冲突
        for (int i = 0; i < openCourses.size(); i++) {
            CourseOffering a = openCourses.get(i);
            if (a.slotMask().isEmpty()) {
                continue;
            }
            for (int j = i + 1; j < openCourses.size(); j++) {
                CourseOffering b = openCourses.get(j);
                if (b.slotMask().isEmpty()) {
                    continue;
                }
                if (a.slotMask().conflicts(b.slotMask())) {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("courseIdA", a.courseId());
                    ev.put("nameA", a.name());
                    ev.put("courseIdB", b.courseId());
                    ev.put("nameB", b.name());
                    ev.put("overlappingSlots", overlappingKeys(a, b));
                    violations.add(new PlanViolation(1004, "PLAN_TIME_CONFLICT", a.courseId(),
                            "方案内课程「" + a.name() + "」与「" + b.name() + "」时间冲突", ev));
                }
            }
        }

        // ④ 与当前已选课程冲突（已选课程本身不参与此检查，其重复选课已由 ALREADY_SELECTED 报出）
        for (CourseOffering o : openCourses) {
            if (data.selectedCourseIds().contains(o.courseId()) || o.schedules().isEmpty()) {
                continue;
            }
            // 同一已选课程可能命中多个重叠时段：按已选课程聚合，证据更易读
            Map<Long, List<String>> slotsBySelected = new LinkedHashMap<>();
            Map<Long, String> nameBySelected = new LinkedHashMap<>();
            for (OccupiedSlot os : data.occupiedSlots()) {
                if (os.courseId() == o.courseId()) {
                    continue;
                }
                List<String> hits = null;
                for (TimeSlot t : o.schedules()) {
                    if (!t.overlaps(os.slot())) {
                        continue;
                    }
                    for (int p = Math.max(t.startPeriod(), os.slot().startPeriod());
                         p <= Math.min(t.endPeriod(), os.slot().endPeriod()); p++) {
                        if (hits == null) {
                            hits = slotsBySelected.computeIfAbsent(os.courseId(), k -> new ArrayList<>());
                        }
                        String key = t.dayOfWeek() + ":" + p;
                        if (!hits.contains(key)) {
                            hits.add(key);
                        }
                    }
                }
                if (hits != null) {
                    nameBySelected.putIfAbsent(os.courseId(), os.courseName());
                }
            }
            for (Map.Entry<Long, List<String>> e : slotsBySelected.entrySet()) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("courseId", o.courseId());
                ev.put("courseName", o.name());
                ev.put("conflictCourseId", e.getKey());
                ev.put("conflictCourseName", nameBySelected.get(e.getKey()));
                ev.put("overlappingSlots", List.copyOf(e.getValue()));
                violations.add(new PlanViolation(1004, "TIME_CONFLICT_SELECTED", o.courseId(),
                        "与已选课程「" + nameBySelected.get(e.getKey()) + "」时间冲突（"
                                + String.join(",", e.getValue()) + "）", ev));
            }
        }

        // ⑤ 学分上限：已选 + 方案（方案内已选课程不重复计入学分）
        int planCredits = 0;
        Map<String, Integer> plannedByCategory = new LinkedHashMap<>();
        for (CourseOffering o : usable.values()) {
            if (data.selectedCourseIds().contains(o.courseId())) {
                continue;
            }
            planCredits += o.credit();
            plannedByCategory.merge(o.categoryCode(), o.credit(), Integer::sum);
        }
        int projectedTotal = data.selectedCredits() + planCredits;
        if (projectedTotal > data.maxCredits()) {
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("selectedCredits", data.selectedCredits());
            ev.put("planCredits", planCredits);
            ev.put("projectedTotalCredits", projectedTotal);
            ev.put("maxCredits", data.maxCredits());
            violations.add(new PlanViolation(1005, "CREDIT_EXCEEDED", null,
                    "总学分将达 " + projectedTotal + "（已选 " + data.selectedCredits()
                            + " + 方案 " + planCredits + "），超过上限 " + data.maxCredits(), ev));
        }

        return new CheckResult(violations.isEmpty(), List.copyOf(violations), List.copyOf(uniqueIds),
                planCredits, projectedTotal, plannedByCategory);
    }

    private static List<String> overlappingKeys(CourseOffering a, CourseOffering b) {
        List<String> out = new ArrayList<>();
        for (TimeSlot ta : a.schedules()) {
            for (TimeSlot tb : b.schedules()) {
                if (!ta.overlaps(tb)) {
                    continue;
                }
                for (int p = Math.max(ta.startPeriod(), tb.startPeriod());
                     p <= Math.min(ta.endPeriod(), tb.endPeriod()); p++) {
                    String key = ta.dayOfWeek() + ":" + p;
                    if (!out.contains(key)) {
                        out.add(key);
                    }
                }
            }
        }
        return List.copyOf(out);
    }
}
