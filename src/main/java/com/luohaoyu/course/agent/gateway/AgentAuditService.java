package com.luohaoyu.course.agent.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.luohaoyu.course.domain.entity.AgentAuditLog;
import com.luohaoyu.course.mapper.AgentAuditLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

/**
 * Agent 审计落库（M2）：每次工具调用写一条 agent_audit_log。
 *
 * ★ 只记录摘要，不记录参数原文：params_digest = SHA-256(规范化 JSON)。
 *   用户输入/查询条件里可能带敏感信息，审计日志要能证明"调用过、耗时、结果码"，
 *   但不应成为第二份原始数据副本。
 * ★ 审计失败不影响工具结果：写审计用 try/catch 隔离——不能因为审计表抖动
 *   让只读查询失败；但会打 error 日志便于排查。M2 先同步写保证可立即核对，
 *   高并发下可改为独立队列异步落库（技术路线 7.3 的建议，后续如需要再升级）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentAuditService {

    private static final int TOOL_NAME_MAX = 64;
    private static final int SESSION_ID_MAX = 64;
    private static final int INTENT_MAX = 32;

    private final AgentAuditLogMapper auditLogMapper;
    private final ObjectMapper objectMapper;

    public void record(AgentContext ctx, String toolName, Map<String, Object> arguments,
                       String intent, int resultCode, long latencyMs) {
        try {
            AgentAuditLog row = new AgentAuditLog();
            row.setTraceId(ctx.traceId());
            row.setSessionId(truncate(ctx.sessionId(), SESSION_ID_MAX));
            row.setStudentId(ctx.studentId());
            row.setIntent(truncate(intent, INTENT_MAX));
            row.setToolName(truncate(toolName, TOOL_NAME_MAX));
            row.setParamsDigest(digest(arguments));
            row.setResultCode(String.valueOf(resultCode));
            row.setLatencyMs((int) Math.min(Integer.MAX_VALUE, latencyMs));
            row.setDegraded(0);
            auditLogMapper.insert(row);
        } catch (Exception e) {
            log.error("agent|audit write failed|traceId={}|tool={}|code={}",
                    ctx.traceId(), toolName, resultCode, e);
        }
    }

    private String digest(Map<String, Object> arguments) {
        try {
            String json = objectMapper.writeValueAsString(arguments == null ? Map.of() : arguments);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "digest_error";
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
