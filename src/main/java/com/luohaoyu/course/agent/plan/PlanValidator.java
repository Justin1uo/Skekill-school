package com.luohaoyu.course.agent.plan;

import com.luohaoyu.course.agent.solver.PlanChecker;
import com.luohaoyu.course.agent.solver.PlanViolation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 方案独立校验器（M3）：用于对求解器输出做"第二双眼睛"自检。
 *
 * ★ 为什么声称"独立"：
 *   校验时【重新装载一份数据快照】（DB 当前已选/时段 + Redis 当前余量），不复用求解器内部状态；
 *   再交给纯函数 PlanChecker 检查全部硬约束。任何违规都视为求解器 bug（记录 error 并让工具失败），
 *   而不是悄悄返回一个坏方案。
 * ★ 同时也说明：LLM 自拟方案应调用 validate_plan（同一个 PlanChecker），口径完全一致。
 */
@Component
@RequiredArgsConstructor
public class PlanValidator {

    private final PlanDataLoader loader;

    public List<PlanViolation> validateFresh(long studentId, List<Long> planCourseIds) {
        StudentPlanContext ctx = loader.load(studentId);
        PlanChecker.ValidationData data = new PlanChecker.ValidationData(
                ctx.maxCredits(), ctx.selectedCredits(), ctx.selectedCourseIds(),
                ctx.passedCourseIds(), ctx.occupiedSlots(), ctx.offeringById());
        return PlanChecker.check(planCourseIds, data).violations();
    }
}
