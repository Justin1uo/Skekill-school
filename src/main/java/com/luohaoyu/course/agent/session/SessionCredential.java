package com.luohaoyu.course.agent.session;

/**
 * 会话签发结果（只向调用方返回一次原始 token）。
 *
 * @param sessionToken    不透明凭据，调用方通过 X-Agent-Session 头发送；服务端只存其 SHA-256
 * @param sessionId       随机会话标识，写入审计日志与后续令牌绑定
 * @param expiresInSeconds 空闲过期时间（每次使用滑动续期）
 */
public record SessionCredential(String sessionToken, String sessionId, long expiresInSeconds) {
}
