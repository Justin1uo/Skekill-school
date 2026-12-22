package com.luohaoyu.course.agent.gateway;

import com.luohaoyu.course.agent.session.AgentSession;
import com.luohaoyu.course.agent.session.AgentSessionService;
import com.luohaoyu.course.agent.tool.ToolDefinition;
import com.luohaoyu.course.agent.tool.ToolRegistry;
import com.luohaoyu.course.agent.tool.ToolResult;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 网关单测（M2）：越权参数拒绝、未绑定/无效会话拒绝、限流、超时、上下文注入与清除、审计记录。
 */
@ExtendWith(MockitoExtension.class)
class AgentToolGatewayTest {

    @Mock
    private AgentSessionService sessionService;
    @Mock
    private AgentRateLimiter rateLimiter;
    @Mock
    private ToolRegistry registry;
    @Mock
    private AgentAuditService auditService;

    private AgentToolGateway gateway;

    private static AgentSession session() {
        AgentSession s = new AgentSession();
        s.setSessionId("sess-abc");
        s.setStudentId(1L);
        s.setVersion(1);
        return s;
    }

    private static Map<String, Object> echoSchema() {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("type", "string");
        q.put("description", "query");
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("query", q);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("query"));
        return schema;
    }

    private static Map<String, Object> noArgSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        schema.put("required", List.of());
        return schema;
    }

    @BeforeEach
    void setUp() {
        gateway = new AgentToolGateway(sessionService, rateLimiter, registry, auditService, 80, 4);
        lenient().when(sessionService.resolve(anyString())).thenReturn(session());
        lenient().when(rateLimiter.tryAcquire(anyLong())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        gateway.shutdown();
    }

    @Test
    @DisplayName("会话无效/过期 → 2001，且不写审计（无合法 studentId）")
    void invalidSessionRejected() {
        when(sessionService.resolve("bad")).thenThrow(new BizException(ErrorCode.AGENT_SESSION_INVALID));
        ToolResult r = gateway.invoke("bad", "echo", Map.of(), null);
        assertEquals(2001, r.getCode());
        verifyNoInteractions(rateLimiter);
        verifyNoInteractions(auditService);
    }

    @Test
    @DisplayName("入口限流超频 → 2005，并落审计")
    void rateLimited() {
        when(rateLimiter.tryAcquire(1L)).thenReturn(false);
        ToolResult r = gateway.invoke("tok", "echo", Map.of(), null);
        assertEquals(2005, r.getCode());
        verify(auditService).record(any(AgentContext.class), eq("echo"), anyMap(),
                nullable(String.class), eq(2005), anyLong());
        verify(registry, never()).get(anyString());
    }

    @Test
    @DisplayName("工具不存在 → 2003，并落审计")
    void unknownTool() {
        when(registry.get("hack")).thenReturn(null);
        ToolResult r = gateway.invoke("tok", "hack", Map.of(), null);
        assertEquals(2003, r.getCode());
        verify(auditService).record(any(AgentContext.class), eq("hack"), anyMap(),
                nullable(String.class), eq(2003), anyLong());
    }

    @Test
    @DisplayName("参数塞 studentId → 2002 越权拒绝，工具处理器绝不被执行")
    void studentIdArgumentForbidden() {
        AtomicBoolean invoked = new AtomicBoolean(false);
        ToolDefinition def = new ToolDefinition("echo", "d", echoSchema(), args -> {
            invoked.set(true);
            return ToolResult.ok("should-not-run");
        });
        when(registry.get("echo")).thenReturn(def);

        Map<String, Object> args = new LinkedHashMap<>();
        args.put("query", "x");
        args.put("studentId", 2);
        ToolResult r = gateway.invoke("tok", "echo", args, null);

        assertEquals(2002, r.getCode());
        assertTrue(!invoked.get());
        verify(auditService).record(any(AgentContext.class), eq("echo"), eq(args),
                nullable(String.class), eq(2002), anyLong());
    }

    @Test
    @DisplayName("缺必填参数 → 400")
    void missingRequiredParam() {
        ToolDefinition def = new ToolDefinition("echo", "d", echoSchema(),
                args -> ToolResult.ok("never"));
        when(registry.get("echo")).thenReturn(def);
        ToolResult r = gateway.invoke("tok", "echo", Map.of(), null);
        assertEquals(400, r.getCode());
    }

    @Test
    @DisplayName("正常执行：工具内从 ThreadLocal 读到 studentId，返回后上下文已清除")
    void successInjectsContextAndClears() {
        ToolDefinition def = new ToolDefinition("whoami", "d", noArgSchema(),
                args -> ToolResult.ok(AgentContextHolder.require().studentId()));
        when(registry.get("whoami")).thenReturn(def);

        ToolResult r = gateway.invoke("tok", "whoami", Map.of(), "CREDIT_QUERY");

        assertEquals(0, r.getCode());
        assertEquals(1L, r.getData());
        // 主线程（不属于任何会话）读上下文必须被拒绝
        assertThrows(BizException.class, AgentContextHolder::require);
        verify(auditService).record(any(AgentContext.class), eq("whoami"), anyMap(),
                eq("CREDIT_QUERY"), eq(0), anyLong());
    }

    @Test
    @DisplayName("数组参数：合法数组进入处理器；元素类型错误/非数组 → 400")
    void arrayArgumentValidation() {
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "integer");
        Map<String, Object> idsProp = new LinkedHashMap<>();
        idsProp.put("type", "array");
        idsProp.put("items", items);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("ids", idsProp);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", List.of("ids"));

        ToolDefinition def = new ToolDefinition("batch", "d", schema, args -> {
            Object ids = args.get("ids");
            return ToolResult.ok(((List<?>) ids).size());
        });
        when(registry.get("batch")).thenReturn(def);

        ToolResult ok = gateway.invoke("tok", "batch", Map.of("ids", List.of(1, 2)), null);
        assertEquals(0, ok.getCode());
        assertEquals(2, ok.getData());

        ToolResult badItem = gateway.invoke("tok", "batch", Map.of("ids", List.of(1, "x")), null);
        assertEquals(400, badItem.getCode());

        ToolResult notArray = gateway.invoke("tok", "batch", Map.of("ids", 5), null);
        assertEquals(400, notArray.getCode());
    }

    @Test
    @DisplayName("工具执行超过预算 → 2004 超时")
    void toolTimeout() {
        ToolDefinition def = new ToolDefinition("slow", "d", noArgSchema(), args -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ToolResult.ok("late");
        });
        when(registry.get("slow")).thenReturn(def);

        long start = System.currentTimeMillis();
        ToolResult r = gateway.invoke("tok", "slow", Map.of(), null);
        long cost = System.currentTimeMillis() - start;

        assertEquals(2004, r.getCode());
        assertTrue(cost < 500, "应立即超时返回，实际耗时 " + cost + "ms");
        verify(auditService).record(any(AgentContext.class), eq("slow"), anyMap(),
                nullable(String.class), eq(2004), anyLong());
    }
}
