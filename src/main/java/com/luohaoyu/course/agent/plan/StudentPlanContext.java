package com.luohaoyu.course.agent.plan;

import com.luohaoyu.course.agent.rule.CreditSummary;
import com.luohaoyu.course.agent.rule.PolicyRequirements;
import com.luohaoyu.course.agent.solver.CourseOffering;
import com.luohaoyu.course.agent.solver.OccupiedSlot;
import com.luohaoyu.course.agent.solver.SlotMask;
import com.luohaoyu.course.domain.entity.Student;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 学生规划上下文（L2 只读快照，一次请求内不变）：规则层/校验器/工具共享同一套口径。
 *
 * ★ 口径声明（与 M2 L1 一致，避免"两套算法"）：
 *   - 已修学分：CreditProgressCalculator（只认 pass_status=1、同课只计一次）
 *   - 政策匹配：PolicyMatcher（版本+年级+专业，匹配不到 2007）
 *   - 本学期已选学分：selection status=1 的 SUM(course.credit)，与写链路 1005 校验同源
 *   - 名额余量：Redis course:cap:*（null=未预热）；course 表 selected_count 不参与判定
 *   - 类别缺口：政策要求 - 已修（不含本学期已选）；已选学分是"本学期学分额度"的一部分
 */
public record StudentPlanContext(
        long studentId,
        Student student,
        int maxCredits,
        CreditSummary summary,
        PolicyRequirements policy,
        Map<String, Integer> categoryGaps,
        int totalGap,
        int selectedCredits,
        Set<Long> selectedCourseIds,
        Map<String, Integer> selectedCreditsByCategory,
        Set<Long> passedCourseIds,
        List<OccupiedSlot> occupiedSlots,
        SlotMask occupiedMask,
        List<CourseOffering> catalog,
        Map<Long, CourseOffering> offeringById) {

    public int roomCredits() {
        return Math.max(0, maxCredits - selectedCredits);
    }
}
