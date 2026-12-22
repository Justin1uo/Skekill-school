package com.luohaoyu.course.agent.gateway;

/**
 * 工具调用上下文：由入口网关从会话凭据解析后注入，工具层只读它。
 *
 * ★ 为什么工具签名里永远没有 studentId：
 *   LLM 只能看到工具参数 schema，参数里没有学号 → 无法填、无法改、无法注入；
 *   真正身份来自 Gateway 解析出的会话，写操作归属校验也基于这里。
 */
public record AgentContext(long studentId, String sessionId, String traceId) {
}
