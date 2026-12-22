package com.luohaoyu.course.agent.solver;

import java.util.List;
import java.util.Map;

/**
 * 求解器输出（只描述"求出来的这个方案"，业务语义（feasible/unmet）由 PlanService 组装）。
 *
 * @param courseIds          方案课程 ID（按确定性搜索顺序，即候选优先级顺序）
 * @param totalCredits       方案总学分
 * @param plannedByCategory  各类别在方案中的学分
 * @param coveredGap         覆盖的缺口语义：Σ_cat min(gap, plannedCredits)
 * @param preferredCovered   偏好类别上的加权覆盖（次级目标）
 * @param deviation          |方案学分 - 目标学分|（第三目标，越小越好）
 * @param optimal            true=搜索完整结束（在预算内穷尽搜索空间，找到的就是字典序最优）；
 *                           false=达到节点/时间预算被截断，返回的是当前最优近似解
 * @param truncated          是否因预算截断
 * @param nodesVisited       搜索节点数（可观测性/调参用）
 * @param elapsedMs          耗时毫秒
 */
public record SolverOutcome(
        List<Long> courseIds,
        int totalCredits,
        Map<String, Integer> plannedByCategory,
        int coveredGap,
        int preferredCovered,
        int deviation,
        boolean optimal,
        boolean truncated,
        int nodesVisited,
        long elapsedMs) {
}
