package com.luohaoyu.course.agent.gateway;

import com.luohaoyu.course.agent.rule.PolicyNotConfiguredException;
import com.luohaoyu.course.agent.session.AgentSession;
import com.luohaoyu.course.agent.session.AgentSessionService;
import com.luohaoyu.course.agent.tool.ToolDefinition;
import com.luohaoyu.course.agent.tool.ToolRegistry;
import com.luohaoyu.course.agent.tool.ToolResult;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Agent 工具调用网关（M2）：所有 MCP tools/call 的唯一入口。
 *
 * 执行顺序（每一步失败都有明确结果码，且能审计的都落审计）：
 *   1. 解析 X-Agent-Session → 会话（无效/过期 2001，无法审计因为没有合法 studentId）
 *   2. 入口限流 rl:agent:{studentId}（超频 2005）
 *   3. 查工具定义（不存在 2003）
 *   4. 参数校验：任何身份字段（studentId/userId）直接 2002 拒绝；未知参数/缺参/类型错 400
 *   5. 线程池内执行，注入 AgentContext（ThreadLocal）并限时；超时 2004
 *   6. finally 写审计（tool/params_digest/code/latency；参数原文不落库）
 *
 * ★ 身份不可能被参数伪造：工具 schema 没有 studentId（协议层看不到），即使调用方硬塞，
 *   网关在进入工具前也会识别并返回 2002；工具内只读 AgentContextHolder 的 studentId。
 * ★ 为什么用独立线程池 + Future.get(timeout) 而不是桶内直接算：
 *   工具访问 DB/Redis 可能被慢查询拖住；限时返回 2004 并中断任务，
 *   避免一个慢工具把入口线程（Tomcat）耗尽。注意：中断对 JDBC 阻塞不一定立即生效，
 *   超时后服务端放弃等待但不代表 DB 查询一定已停止——只读查询可接受此边界，
 *   写操作（M4）必须另行规定"超时未知不重试"。
 * ★ 为什么超时不静默重试：读操作重复无害但浪费；写操作重试可能重复提交。
 *   统一不自动重试，由调用方决定下一步。
 */
@Slf4j
@Component
public class AgentToolGateway {

    private final AgentSessionService sessionService;
    private final AgentRateLimiter rateLimiter;
    private final ToolRegistry registry;
    private final AgentAuditService auditService;
    private final long defaultTimeoutMs;
    private final ExecutorService toolExecutor;

    public AgentToolGateway(AgentSessionService sessionService,
                            AgentRateLimiter rateLimiter,
                            ToolRegistry registry,
                            AgentAuditService auditService,
                            @Value("${agent.tool.timeout-ms:1500}") long defaultTimeoutMs,
                            @Value("${agent.tool.executor-size:16}") int executorSize) {
        this.sessionService = sessionService;
        this.rateLimiter = rateLimiter;
        this.registry = registry;
        this.auditService = auditService;
        this.defaultTimeoutMs = defaultTimeoutMs;
        AtomicInteger seq = new AtomicInteger();
        this.toolExecutor = Executors.newFixedThreadPool(Math.max(1, executorSize), r -> {
            Thread t = new Thread(r, "agent-tool-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        toolExecutor.shutdownNow();
    }

    /**
     * 调用工具。所有业务/协议内失败都转成 ToolResult（code 非 0），不向 MCP 层抛业务异常。
     *
     * @param sessionToken X-Agent-Session 原始凭据（可能带 Bearer 前缀）
     * @param toolName     工具名（未经信任，需查注册表）
     * @param arguments    工具参数（未经信任，需白名单/类型校验）
     * @param intent       可选意图标签（M5 Jev 接入前由调用方或留空），进审计
     */
    public ToolResult invoke(String sessionToken, String toolName, Map<String, Object> arguments, String intent) {
        long startMs = System.currentTimeMillis();
        String traceId = UUID.randomUUID().toString().replace("-", "");

        // 1. 会话解析：无效/过期无法归属学生，直接拒绝（不写审计，避免伪造 session 污染审计表）
        AgentSession session;
        try {
            session = sessionService.resolve(sessionToken);
        } catch (BizException e) {
            log.warn("agent|reject session|traceId={}|code={}", traceId, e.getErrorCode().getCode());
            return ToolResult.fail(e.getErrorCode(), e.getMessage());
        }

        AgentContext ctx = new AgentContext(session.getStudentId(), session.getSessionId(), traceId);
        ToolResult result = null;
        String auditTool = toolName == null ? "null" : toolName;

        try {
            // 2. 入口限流（独立令牌桶，按 studentId）
            if (!rateLimiter.tryAcquire(ctx.studentId())) {
                result = ToolResult.fail(ErrorCode.AGENT_RATE_LIMITED);
                return result;
            }

            // 3. 查注册表：不存在返回 2003
            ToolDefinition def = registry.get(toolName);
            if (def == null) {
                result = ToolResult.fail(ErrorCode.AGENT_TOOL_NOT_FOUND,
                        "工具不存在: " + safeText(toolName, 64));
                return result;
            }

            // 4. 参数校验（含 studentId 越权尝试 → 2002）
            Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
            validateArguments(def, safeArgs);

            // 5. 带超时执行（线程池内注入 ThreadLocal 上下文）
            result = executeWithTimeout(def, ctx, safeArgs);
            return result;

        } catch (BizException e) {
            result = ToolResult.fail(e.getErrorCode(), e.getMessage());
            return result;
        } catch (Exception e) {
            log.error("agent|unexpected error|traceId={}|tool={}", traceId, safeText(toolName, 64), e);
            result = ToolResult.fail(ErrorCode.SYSTEM_ERROR);
            return result;
        } finally {
            if (result == null) {
                result = ToolResult.fail(ErrorCode.SYSTEM_ERROR);
            }
            // 6. 审计：只落摘要，不落参数原文；失败不改变工具结果
            auditService.record(ctx, auditTool, arguments, intent, result.getCode(),
                    System.currentTimeMillis() - startMs);
        }
    }

    private ToolResult executeWithTimeout(ToolDefinition def, AgentContext ctx, Map<String, Object> args) {
        Future<ToolResult> future;
        try {
            future = toolExecutor.submit(() -> {
                AgentContextHolder.set(ctx);
                try {
                    return def.handler().handle(args);
                } finally {
                    AgentContextHolder.clear();   // ★ 线程复用前必须清除，防学生身份串号
                }
            });
        } catch (RejectedExecutionException e) {
            throw new BizException(ErrorCode.BUSY, "工具执行队列已满，请稍后重试");
        }

        long timeoutMs = defaultTimeoutMs > 0 ? defaultTimeoutMs : 1500;
        try {
            ToolResult r = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return r == null ? ToolResult.fail(ErrorCode.SYSTEM_ERROR) : r;
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn("agent|tool timeout|traceId={}|tool={}|timeoutMs={}", ctx.traceId(), def.name(), timeoutMs);
            throw new BizException(ErrorCode.AGENT_TOOL_TIMEOUT,
                    "工具执行超时（>" + timeoutMs + "ms），请稍后重试");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.AGENT_TOOL_TIMEOUT, "工具执行被中断，请稍后重试");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof BizException be) {
                throw be;
            }
            if (cause instanceof PolicyNotConfiguredException pe) {
                throw new BizException(ErrorCode.POLICY_NOT_CONFIGURED, pe.getMessage());
            }
            log.error("agent|tool execution error|traceId={}|tool={}", ctx.traceId(), def.name(), cause);
            throw new BizException(ErrorCode.SYSTEM_ERROR);
        }
    }

    /**
     * schema 级参数校验：身份字段拒绝、未知字段拒绝、必填与类型检查。
     * 全部基于 ToolRegistry 的同一份 inputSchema，不另写第二套规则。
     */
    @SuppressWarnings("unchecked")
    private void validateArguments(ToolDefinition def, Map<String, Object> args) {
        Map<String, Object> schema = def.inputSchema() == null ? Map.of() : def.inputSchema();
        Map<String, Object> props = (Map<String, Object>) schema.getOrDefault("properties", Map.of());
        List<String> required = (List<String>) schema.getOrDefault("required", List.of());

        // ① 身份字段企图：任何别名都直接按越权拒绝（2002），不走普通未知参数 400
        for (String key : args.keySet()) {
            if (key == null) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数名不能为空");
            }
            String normalized = key.toLowerCase(Locale.ROOT).replace("_", "");
            if (normalized.equals("studentid") || normalized.equals("userid")) {
                log.warn("agent|reject identity param|tool={}|param={}", def.name(), key);
                throw new BizException(ErrorCode.AGENT_FORBIDDEN,
                        "工具参数不允许指定身份字段（" + key + "），身份只取自会话");
            }
        }

        // ② 未知参数拒绝
        for (String key : args.keySet()) {
            if (!props.containsKey(key)) {
                throw new BizException(ErrorCode.PARAM_ERROR, "未知参数: " + key);
            }
        }

        // ③ 必填
        for (String req : required) {
            if (!args.containsKey(req) || args.get(req) == null) {
                throw new BizException(ErrorCode.PARAM_ERROR, "缺少必填参数: " + req);
            }
        }

        // ④ 类型（整数只接受整数 Number 或整数字符串；字符串必须是 String；空串由 ToolArgs 判缺参）
        for (Map.Entry<String, Object> e : args.entrySet()) {
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            Map<String, Object> p = (Map<String, Object>) props.get(e.getKey());
            String type = p == null ? null : String.valueOf(p.get("type"));
            if ("integer".equals(type)) {
                boolean ok;
                if (v instanceof Number n) {
                    double d = n.doubleValue();
                    ok = d == Math.rint(d);
                } else if (v instanceof String s) {
                    ok = s.trim().matches("\\d{1,18}");
                } else {
                    ok = false;
                }
                if (!ok) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + e.getKey() + " 应为正整数");
                }
            } else if ("string".equals(type)) {
                if (!(v instanceof String s)) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + e.getKey() + " 应为字符串");
                }
                if (s.length() > 256) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + e.getKey() + " 过长");
                }
            } else if ("array".equals(type)) {
                // M3：数组参数校验（items.type = integer/string；单参数最多 50 个元素，
                // 业务层再收紧业务上限，如 compare 2-5 门、validate_plan 1-20 门）
                if (!(v instanceof List<?> list)) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + e.getKey() + " 应为数组");
                }
                if (list.size() > 50) {
                    throw new BizException(ErrorCode.PARAM_ERROR,
                            "参数 " + e.getKey() + " 元素过多（最多 50 个）");
                }
                Map<String, Object> items = (Map<String, Object>) p.get("items");
                String itemType = items == null ? null : String.valueOf(items.get("type"));
                for (Object el : list) {
                    if (el == null) {
                        throw new BizException(ErrorCode.PARAM_ERROR,
                                "参数 " + e.getKey() + " 不能包含 null 元素");
                    }
                    if ("integer".equals(itemType)) {
                        boolean ok;
                        if (el instanceof Number n) {
                            double d = n.doubleValue();
                            ok = d == Math.rint(d);
                        } else if (el instanceof String s) {
                            ok = s.trim().matches("\\d{1,18}");
                        } else {
                            ok = false;
                        }
                        if (!ok) {
                            throw new BizException(ErrorCode.PARAM_ERROR,
                                    "参数 " + e.getKey() + " 的每个元素应为正整数");
                        }
                    } else if ("string".equals(itemType)) {
                        if (!(el instanceof String s)) {
                            throw new BizException(ErrorCode.PARAM_ERROR,
                                    "参数 " + e.getKey() + " 的每个元素应为字符串");
                        }
                        if (s.length() > 256) {
                            throw new BizException(ErrorCode.PARAM_ERROR,
                                    "参数 " + e.getKey() + " 的元素过长");
                        }
                    }
                }
            }
        }
    }

    private static String safeText(String s, int max) {
        if (s == null) {
            return "";
        }
        String cleaned = s.replaceAll("[\\r\\n\\t]", " ");
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max);
    }
}
