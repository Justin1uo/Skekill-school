package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.agent.gateway.AgentContextHolder;
import com.luohaoyu.course.agent.plan.PlanService;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * L2 规划工具集（M3）：6 个只读工具方法，每个对应一个 MCP 工具。
 *
 * ★ 定位（自由与约束的分工）：
 *   - list_candidates / compare_courses / analyze_drop_impact / find_alternatives 只提供事实与分析，
 *     不做最终决策；
 *   - validate_plan 是硬约束守门员，LLM 自拟方案可反复校验；
 *   - plan_semester 只是确定性参考解/兜底，不是唯一方案来源。
 * ★ 身份仍只从 {@link AgentContextHolder} 取，工具签名没有 studentId。
 */
@Component
@RequiredArgsConstructor
public class L2PlanTools {

    private final PlanService planService;

    /** list_candidates(categoryCode?, limit?) */
    public ToolResult listCandidates(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        String categoryCode = ToolArgs.optionalString(args, "categoryCode", 32);
        Integer limit = toIntOrNull(ToolArgs.optionalPositiveLong(args, "limit"), "limit");
        return ToolResult.ok(planService.listCandidates(studentId, categoryCode, limit));
    }

    /** validate_plan(courseIds[]) */
    public ToolResult validatePlan(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        List<Long> courseIds = ToolArgs.requirePositiveLongList(args, "courseIds", 20);
        return ToolResult.ok(planService.validatePlan(studentId, courseIds));
    }

    /** plan_semester(targetCredits?, categoryPreference?, excludeCourseIds?) */
    public ToolResult planSemester(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        Integer targetCredits = toIntOrNull(ToolArgs.optionalPositiveLong(args, "targetCredits"), "targetCredits");
        List<String> preference = ToolArgs.optionalStringList(args, "categoryPreference", 4, 32);
        List<Long> exclude = ToolArgs.optionalPositiveLongList(args, "excludeCourseIds", 50);
        return ToolResult.ok(planService.planSemester(studentId, targetCredits, preference, exclude));
    }

    /** analyze_drop_impact(courseId) */
    public ToolResult analyzeDropImpact(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        long courseId = ToolArgs.requirePositiveLong(args, "courseId");
        return ToolResult.ok(planService.dropImpact(studentId, courseId));
    }

    /** compare_courses(courseIds[]) */
    public ToolResult compareCourses(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        List<Long> courseIds = ToolArgs.requirePositiveLongList(args, "courseIds", 5);
        return ToolResult.ok(planService.compareCourses(studentId, courseIds));
    }

    /** find_alternatives(courseId, limit?) */
    public ToolResult findAlternatives(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        long courseId = ToolArgs.requirePositiveLong(args, "courseId");
        Integer limit = toIntOrNull(ToolArgs.optionalPositiveLong(args, "limit"), "limit");
        return ToolResult.ok(planService.findAlternatives(studentId, courseId, limit));
    }

    private static Integer toIntOrNull(Long v, String key) {
        if (v == null) {
            return null;
        }
        if (v > Integer.MAX_VALUE) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 超出范围");
        }
        return v.intValue();
    }
}
