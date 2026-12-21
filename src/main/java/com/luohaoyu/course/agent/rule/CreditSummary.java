package com.luohaoyu.course.agent.rule;

import java.util.List;
import java.util.Map;

/**
 * 已修学分汇总结果（纯值对象，由 CreditProgressCalculator 产出）。
 *
 * ★ byCategory / bySemester 都用有序 Map/List，保证同一批记录无论输入顺序如何，
 *   输出顺序一致——评测复跑与测试断言都依赖确定性。
 */
public record CreditSummary(
        int earnedTotal,
        int passedCourseCount,
        Map<String, CategoryCredit> byCategory,
        List<SemesterCredit> bySemester) {

    /** 类别维度：earned 已修学分 / passedCount 计入的通过课程门数 */
    public record CategoryCredit(String categoryCode, int earned, int passedCount) {
    }

    /** 学期维度：同一门课只出现在其"最早一次通过"的学期（去重口径见计算器） */
    public record SemesterCredit(String semester, int earned, int passedCount) {
    }
}
