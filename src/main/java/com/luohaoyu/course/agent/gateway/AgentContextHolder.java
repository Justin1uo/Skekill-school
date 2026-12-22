package com.luohaoyu.course.agent.gateway;

import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;

/**
 * 工具调用上下文的线程级存放（ThreadLocal）。
 *
 * 生命周期严格限定在网关提交给工具线程的那一次调用内：网关设置 → 工具方法读取 → finally 清除。
 * ★ 为什么用完必须 clear：线程池线程会被复用，不清理会把 A 学生的身份带给下一个请求
 *   （经典 ThreadLocal 身份串号事故）。清理放在执行器任务的 finally 中，不依赖工具自觉。
 * 工具方法若读不到上下文（被绕过网关直接调用）直接拒绝，绝不降级为匿名查询。
 */
public final class AgentContextHolder {

    private static final ThreadLocal<AgentContext> HOLDER = new ThreadLocal<>();

    private AgentContextHolder() {
    }

    public static void set(AgentContext context) {
        HOLDER.set(context);
    }

    public static AgentContext require() {
        AgentContext ctx = HOLDER.get();
        if (ctx == null) {
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID, "缺少会话上下文，工具只能通过网关调用");
        }
        return ctx;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
