package com.luohaoyu.course.agent.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.luohaoyu.course.agent.gateway.AgentToolGateway;
import com.luohaoyu.course.agent.tool.ToolDefinition;
import com.luohaoyu.course.agent.tool.ToolRegistry;
import com.luohaoyu.course.agent.tool.ToolResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP Server 端点（M2，方案 A）：POST /mcp，JSON-RPC 2.0 over HTTP（Streamable HTTP 的 JSON 响应模式）。
 *
 * 为什么自实现而不引第三方 MCP SDK：
 *   1. MCP 工具约定的核心只有 initialize / tools/list / tools/call 三个方法 + JSON-RPC 错误码，
 *      自实现约 200 行且零新依赖，离线可构建、协议细节完全可控（便于面试逐行讲清）；
 *   2. 会话凭据走 HTTP header {@code X-Agent-Session}，网关自行解析注入 studentId——
 *      比把身份塞进 MCP 协议参数更安全（LLM 看不到也改不了）；
 *   3. 协议层与工具层解耦：若之后换官方 SDK，只需替换本类，ToolRegistry/Gateway 不动。
 *
 * 协议版本：2025-03-26（Streamable HTTP）。支持的方法：
 *   - initialize → 协商协议版本、声明 tools 能力
 *   - notifications/initialized（以及任何 notifications/*）→ 202 Accepted，无响应体
 *   - ping → {}
 *   - tools/list → ToolRegistry 里的 name/description/inputSchema
 *   - tools/call → 网关执行，返回 {content:[{type:"text", text: ToolResult JSON}], isError}
 * 不支持的扩展（resources/prompts/sampling）返回 -32601。
 *
 * ★ 注意：tools/list 不需要会话（只是静态 schema）；tools/call 必须带有效 X-Agent-Session，
 *   否则网关返回 2001。任何工具入参都不含 studentId。
 */
@Slf4j
@RestController
@RequestMapping("/mcp")
@RequiredArgsConstructor
public class McpController {

    private static final String LATEST_PROTOCOL = "2025-03-26";
    private static final Set<String> SUPPORTED_PROTOCOLS = Set.of("2024-11-05", LATEST_PROTOCOL);

    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final AgentToolGateway gateway;

    @PostMapping
    public ResponseEntity<Object> handle(
            @RequestHeader(value = "X-Agent-Session", required = false) String sessionToken,
            @RequestHeader(value = "X-Agent-Intent", required = false) String intent,
            @RequestBody(required = false) String body) {

        JsonNode root;
        try {
            root = (body == null || body.isBlank()) ? null : objectMapper.readTree(body);
        } catch (Exception e) {
            return ok(error(null, -32700, "Parse error"));
        }
        if (root == null || !root.isObject()) {
            return ok(error(null, -32600, "Invalid Request"));
        }

        JsonNode idNode = root.get("id");
        boolean notification = idNode == null || idNode.isMissingNode();

        JsonNode jsonrpc = root.get("jsonrpc");
        if (jsonrpc == null || !"2.0".equals(jsonrpc.asText())) {
            return notification ? accepted() : ok(error(idNode, -32600, "Invalid Request: jsonrpc must be 2.0"));
        }
        String method = root.path("method").asText(null);
        if (method == null || method.isBlank()) {
            return notification ? accepted() : ok(error(idNode, -32600, "Invalid Request: method required"));
        }
        // JSON-RPC 通知（无 id）或 MCP notifications/*：按 Streamable HTTP 约定回 202 空体
        if (notification || method.startsWith("notifications/")) {
            return accepted();
        }

        JsonNode params = root.get("params");
        try {
            return switch (method) {
                case "initialize" -> ok(result(idNode, initializeResult(params)));
                case "ping" -> ok(result(idNode, Map.of()));
                case "tools/list" -> ok(result(idNode, toolsListResult()));
                case "tools/call" -> handleToolsCall(idNode, params, sessionToken, intent);
                default -> ok(error(idNode, -32601, "Method not found: " + safe(method, 64)));
            };
        } catch (Exception e) {
            log.error("mcp|internal error|method={}", safe(method, 64), e);
            return ok(error(idNode, -32603, "Internal error"));
        }
    }

    private Map<String, Object> initializeResult(JsonNode params) {
        String requested = params == null ? "" : params.path("protocolVersion").asText("");
        String negotiated = SUPPORTED_PROTOCOLS.contains(requested) ? requested : LATEST_PROTOCOL;
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of("listChanged", false));

        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("name", "course-selection-agent-tools");
        serverInfo.put("version", "0.2.0-m2");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", negotiated);
        out.put("capabilities", capabilities);
        out.put("serverInfo", serverInfo);
        out.put("instructions",
                "选课系统确定性只读工具。所有工具身份取自 X-Agent-Session 会话凭据，"
                        + "参数中禁止出现 studentId；返回结果必须以 asOf 标注的数据快照时间解释。");
        return out;
    }

    private Map<String, Object> toolsListResult() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolDefinition def : toolRegistry.list()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", def.name());
            t.put("description", def.description());
            t.put("inputSchema", def.inputSchema());
            tools.add(t);
        }
        return Map.of("tools", tools);
    }

    private ResponseEntity<Object> handleToolsCall(JsonNode idNode, JsonNode params,
                                                   String sessionToken, String intent) {
        if (params == null || !params.isObject()) {
            return ok(error(idNode, -32602, "Invalid params: object expected"));
        }
        String name = params.path("name").asText(null);
        if (name == null || name.isBlank()) {
            return ok(error(idNode, -32602, "Invalid params: tool name required"));
        }
        if (name.length() > 64) {
            return ok(error(idNode, -32602, "Invalid params: tool name too long"));
        }
        Map<String, Object> arguments = Map.of();
        JsonNode argsNode = params.get("arguments");
        if (argsNode != null && !argsNode.isNull()) {
            if (!argsNode.isObject()) {
                return ok(error(idNode, -32602, "Invalid params: arguments must be an object"));
            }
            try {
                arguments = objectMapper.convertValue(argsNode,
                        new TypeReference<Map<String, Object>>() {});
            } catch (IllegalArgumentException e) {
                return ok(error(idNode, -32602, "Invalid params: arguments not convertible"));
            }
        }

        ToolResult result = gateway.invoke(sessionToken, name, arguments, intent);
        String text;
        try {
            text = objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            log.error("mcp|serialize result failed|tool={}", safe(name, 64), e);
            return ok(error(idNode, -32603, "Internal error: serialize tool result"));
        }

        Map<String, Object> callResult = new LinkedHashMap<>();
        callResult.put("content", List.of(Map.of("type", "text", "text", text)));
        callResult.put("isError", result.getCode() != 0);
        return ok(result(idNode, callResult));
    }

    // ---------- JSON-RPC 响应构造 ----------

    private static ResponseEntity<Object> ok(Object body) {
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Object> accepted() {
        return ResponseEntity.accepted().build();
    }

    private static Map<String, Object> result(JsonNode idNode, Object result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", idNode);
        resp.put("result", result);
        return resp;
    }

    private static Map<String, Object> error(JsonNode idNode, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", idNode);
        resp.put("error", err);
        return resp;
    }

    private static String safe(String s, int max) {
        if (s == null) {
            return "";
        }
        String cleaned = s.replaceAll("[\\r\\n\\t]", " ");
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max);
    }
}
