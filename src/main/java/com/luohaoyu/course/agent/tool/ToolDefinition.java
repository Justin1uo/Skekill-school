package com.luohaoyu.course.agent.tool;

import java.util.Map;

/**
 * 一个 L1 工具的定义：对 LLM 暴露的 name/description/inputSchema + 服务端真正执行的方法引用。
 *
 * ★ 工具签名里没有 studentId：inputSchema 的 properties 只有业务参数，
 *   LLM 与 MCP 客户端从协议层面看不到、也传不了身份字段。
 */
public record ToolDefinition(String name, String description,
                             Map<String, Object> inputSchema, ToolHandler handler) {

    @FunctionalInterface
    public interface ToolHandler {
        ToolResult handle(Map<String, Object> arguments);
    }
}
