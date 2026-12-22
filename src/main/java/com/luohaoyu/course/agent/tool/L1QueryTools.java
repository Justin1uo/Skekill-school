package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.agent.gateway.AgentContextHolder;
import com.luohaoyu.course.agent.query.AgentQueryService;
import com.luohaoyu.course.agent.rule.EligibilityChecker;
import com.luohaoyu.course.agent.rule.EligibilityResult;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * L1 只读工具集（M2）：每个 public 方法 = 一个 MCP 工具。
 *
 * ★ 身份从哪来：所有方法只从 {@link AgentContextHolder} 取 studentId，
 *   参数里没有也不接受 studentId——网关从会话凭据解析并注入上下文。
 * ★ 这层只做参数取值、调 AgentQueryService / EligibilityChecker、包 ToolResult；
 *   业务计算、学分口径、政策匹配都在规则层与查询服务里，不在这里写第二套逻辑。
 */
@Component
@RequiredArgsConstructor
public class L1QueryTools {

    private final AgentQueryService queryService;
    private final EligibilityChecker eligibilityChecker;

    /** FR-01：已修学分盘点（已修 vs 本学期已选分开展示） */
    public ToolResult getCreditProgress(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        String categoryCode = ToolArgs.optionalString(args, "categoryCode", 32);
        return ToolResult.ok(queryService.creditProgress(studentId, categoryCode));
    }

    /** FR-02：毕业缺口审计 */
    public ToolResult auditGraduation(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        return ToolResult.ok(queryService.graduationAudit(studentId));
    }

    /** 课程名/编号解析（最多 5 个匹配） */
    public ToolResult resolveCourse(Map<String, Object> args) {
        String query = ToolArgs.requireString(args, "query", 64);
        return ToolResult.ok(queryService.resolveCourse(query));
    }

    /** FR-03：选课资格预检（只读；结果里带 blockCode 作为业务结论） */
    public ToolResult checkEligibility(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        long courseId = ToolArgs.requirePositiveLong(args, "courseId");
        EligibilityResult r = eligibilityChecker.check(studentId, courseId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("eligible", r.eligible());
        data.put("blockCode", r.blockCode());
        data.put("reason", r.reason());
        data.put("nextSteps", r.nextSteps());
        data.put("evidence", r.evidence());
        return ToolResult.ok(data);
    }

    /** FR-04：实时余量（Redis 权威值） */
    public ToolResult getCourseRemaining(Map<String, Object> args) {
        long courseId = ToolArgs.requirePositiveLong(args, "courseId");
        return ToolResult.ok(queryService.courseRemaining(courseId));
    }

    /** FR-06：培养方案结构化查表 */
    public ToolResult lookupPolicy(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        String topic = ToolArgs.optionalString(args, "topic", 30);
        return ToolResult.ok(queryService.lookupPolicy(studentId, topic));
    }

    /** FR-05：选课错误解释（1001–1007 / Agent 2001–2005） */
    public ToolResult explainError(Map<String, Object> args) {
        long studentId = AgentContextHolder.require().studentId();
        long code = ToolArgs.requirePositiveLong(args, "code");
        if (code > Integer.MAX_VALUE) {
            throw new com.luohaoyu.course.common.BizException(
                    com.luohaoyu.course.common.ErrorCode.PARAM_ERROR, "code 超出范围");
        }
        Long courseId = ToolArgs.optionalPositiveLong(args, "courseId");
        return ToolResult.ok(queryService.explainError(studentId, (int) code, courseId));
    }
}
