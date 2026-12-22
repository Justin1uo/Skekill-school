package com.luohaoyu.course.agent.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.common.ErrorCode;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;

/**
 * Agent 会话隔离（M2）：绑定、解析、滑动续期、版本号 CAS 更新。
 *
 * ★ 为什么用 Redis 而不是 JVM 内存 / HttpSession：
 *   1. 会话跨请求、跨实例（多实例部署时下一次工具调用可能落到另一台机器）；
 *   2. 原生 TTL 天然表达"会话过期"，无需清理任务；
 *   3. CAS 与 M4 的一次性确认令牌都靠 Lua 原子执行，复用已有 Redis 能力。
 *
 * ★ 为什么 key 存 token 的 SHA-256 而不是 token 本身：
 *   token 是 Bearer 凭据；Redis 快照、监控或运维排查一旦泄露明文就等于泄露登录态。
 *   存摘要后校验只需对请求里的 token 再算一次哈希，安全等价、泄露面更小。
 *
 * ★ TTL 语义：会话是"临时访问凭据"，默认空闲 30 分钟过期（每次调用滑动续期）。
 *   过期后需重新绑定（相当于重新登录），不会丢任何业务数据（数据在 MySQL）；
 *   会话过期时 M4 绑定的确认令牌也随 sessionId 校验一起失效，属预期安全行为。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentSessionService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 32;   // 256-bit 随机凭据，不可猜测
    private static final int SESSION_ID_BYTES = 16;

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${agent.session.ttl-seconds:1800}")
    private long ttlSeconds;

    private DefaultRedisScript<Long> casScript;

    @PostConstruct
    public void init() {
        casScript = new DefaultRedisScript<>();
        casScript.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/session_cas.lua")));
        casScript.setResultType(Long.class);
    }

    /**
     * 绑定会话（由登录态或开发用签发入口调用）。返回的 token 只出现这一次。
     */
    public SessionCredential bind(long studentId) {
        if (studentId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "studentId 必须为正整数");
        }
        String token = randomHex(TOKEN_BYTES);
        AgentSession session = new AgentSession();
        session.setSessionId(randomHex(SESSION_ID_BYTES));
        session.setStudentId(studentId);
        session.setVersion(1);
        session.setCreatedAt(System.currentTimeMillis());
        session.setUpdatedAt(session.getCreatedAt());
        stringRedisTemplate.opsForValue().set(
                CacheKeys.agentSession(hashToken(token)), toJson(session),
                Duration.ofSeconds(ttlSeconds));
        log.info("agent|session bind|sessionId={}|studentId={}|ttl={}s",
                session.getSessionId(), studentId, ttlSeconds);
        return new SessionCredential(token, session.getSessionId(), ttlSeconds);
    }

    /**
     * 解析凭据并滑动续期。任何无效/过期都统一返回 2001，不回显"是格式错还是过期"
     * （避免给探测者提供 oracle）。
     */
    public AgentSession resolve(String token) {
        String normalized = normalizeToken(token);
        if (normalized == null) {
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID);
        }
        String key = CacheKeys.agentSession(hashToken(normalized));
        String raw = stringRedisTemplate.opsForValue().get(key);
        if (raw == null) {
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID);
        }
        AgentSession session;
        try {
            session = objectMapper.readValue(raw, AgentSession.class);
        } catch (Exception e) {
            // 数据损坏按无效会话处理，顺手删除避免反复报错
            log.warn("agent|session corrupted, evict|key={}", key.substring(0, Math.min(20, key.length())));
            stringRedisTemplate.delete(key);
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID);
        }
        if (session.getStudentId() == null || session.getStudentId() <= 0
                || session.getVersion() == null) {
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID);
        }
        // 滑动续期：只要在活跃使用，会话不过期；空闲满 TTL 才失效
        stringRedisTemplate.expire(key, Duration.ofSeconds(ttlSeconds));
        return session;
    }

    public void revoke(String token) {
        String normalized = normalizeToken(token);
        if (normalized != null) {
            stringRedisTemplate.delete(CacheKeys.agentSession(hashToken(normalized)));
        }
    }

    /**
     * 版本号 CAS 更新（M2 提供接口，M3/M4 保存 lastPlan/pendingConfirm 时调用）。
     *
     * ★ 先读版本 → 变更新值 → Lua 比较版本并写入：真正的"比较"在 Redis 脚本内完成，
     *   Java 侧只是准备新 JSON；并发两个更新只有一个成功，另一个抛 2006。
     *
     * @return 更新后的新版本号
     */
    public int updateCas(String token, int expectedVersion, Consumer<AgentSession> mutator) {
        AgentSession session = resolve(token);
        if (session.getVersion() != expectedVersion) {
            throw new BizException(ErrorCode.AGENT_SESSION_CONFLICT);
        }
        if (mutator != null) {
            mutator.accept(session);
        }
        session.setVersion(expectedVersion + 1);
        session.setUpdatedAt(System.currentTimeMillis());
        Long r = stringRedisTemplate.execute(
                casScript,
                List.of(CacheKeys.agentSession(hashToken(normalizeToken(token)))),
                String.valueOf(expectedVersion), toJson(session), String.valueOf(ttlSeconds));
        if (r == null || r == -1) {
            throw new BizException(ErrorCode.AGENT_SESSION_INVALID);
        }
        if (r == 0) {
            throw new BizException(ErrorCode.AGENT_SESSION_CONFLICT);
        }
        return session.getVersion();
    }

    /** 供测试/排查：计算给定 token 的摘要（不暴露 token 本身） */
    public String hashToken(String token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 兼容 "Bearer xxx" 写法，统一去掉前缀并校验形状 */
    private String normalizeToken(String token) {
        if (token == null) {
            return null;
        }
        String t = token.trim();
        if (t.regionMatches(true, 0, "Bearer ", 0, 7)) {
            t = t.substring(7).trim();
        }
        if (t.length() < 32 || t.length() > 256) {
            return null;
        }
        return t;
    }

    private String toJson(AgentSession session) {
        try {
            return objectMapper.writeValueAsString(session);
        } catch (Exception e) {
            throw new IllegalStateException("serialize session failed", e);
        }
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }
}
