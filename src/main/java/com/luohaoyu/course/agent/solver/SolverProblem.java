package com.luohaoyu.course.agent.solver;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 求解器输入（不可变快照）。
 *
 * @param roomCredits          本次求解允许方案占用的学分上限（PlanService 传入 min(学期剩余额度, 目标学分)）
 * @param categoryGaps         各类别剩余缺口（有序；只包含培养方案要求的类别）
 * @param preferredCategories  学生/上层给出的类别偏好顺序（可空；只影响目标函数次级权重）
 * @param candidates           已按硬约束过滤并【确定性排序、截断】的候选课程
 * @param targetCredits        目标学分（已被上层 clamp 到 roomCredits 内；仅用于"接近程度"目标）
 * @param strictGap            true=单类别方案学分不得超过该类别剩余缺口（严格模式）
 */
public record SolverProblem(
        int roomCredits,
        Map<String, Integer> categoryGaps,
        List<String> preferredCategories,
        List<CourseOffering> candidates,
        int targetCredits,
        boolean strictGap) {

    public SolverProblem {
        roomCredits = Math.max(0, roomCredits);
        Map<String, Integer> gaps = new LinkedHashMap<>();
        if (categoryGaps != null) {
            categoryGaps.forEach((k, v) -> gaps.put(k, Math.max(0, v == null ? 0 : v)));
        }
        categoryGaps = Collections.unmodifiableMap(gaps);
        preferredCategories = preferredCategories == null ? List.of() : List.copyOf(preferredCategories);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        targetCredits = Math.max(0, targetCredits);
    }
}
