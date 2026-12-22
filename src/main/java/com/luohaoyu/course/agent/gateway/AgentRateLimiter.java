package com.luohaoyu.course.agent.gateway;

import com.luohaoyu.course.common.CacheKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.List;

/**
 * Agent 入口限流（M2）：按 studentId 的独立令牌桶，key = rl:agent:{studentId}。
 *
 * ★ 为什么不复用选课的 TokenBucketLimiter / rl:select：
 *   Agent 一次对话会连续调用多个只读工具（盘点 → 缺口 → 预检 → 解释），
 *   若与选课共用桶，正常问一个问题就可能把学生自己的选课额度挤掉；
 *   保护目标不同（选课防刷名额 vs Agent 防刷工具/LLM 成本），桶必须独立。
 * ★ 为什么按 studentId 不按 IP：校园网 NAT 出口共享 IP，按 IP 会误杀整栋楼。
 * ★ 建议参数 capacity=20、rate=10/s：一个多步对话通常 1–5 次工具调用，
 *   20 的突发容量够宽松；持续 10/s 已远超人工提问速度，可拦住脚本刷工具。
 * ★ Redis 异常 fail-open：限流是保护层，自身故障不应让只读查询不可用；
 *   写操作的正确性另有确认令牌/Lua/唯一索引兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentRateLimiter {

    private final StringRedisTemplate stringRedisTemplate;

    @Value("${agent.rate-limit.capacity:20}")
    private int capacity;

    @Value("${agent.rate-limit.rate:10}")
    private int rate;

    private DefaultRedisScript<Long> script;

    @PostConstruct
    public void init() {
        script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/token_bucket.lua")));
        script.setResultType(Long.class);
    }

    /** true 放行；false 表示该学生请求过频（网关转 2005） */
    public boolean tryAcquire(long studentId) {
        try {
            Long r = stringRedisTemplate.execute(
                    script,
                    List.of(CacheKeys.agentRateLimit(studentId)),
                    String.valueOf(capacity), String.valueOf(rate), String.valueOf(System.currentTimeMillis()));
            if (r == null) {
                log.warn("agent|rate-limit redis null, fail-open|studentId={}", studentId);
                return true;
            }
            if (r == 0) {
                log.warn("agent|rate-limit reject|studentId={}", studentId);
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("agent|rate-limit redis error, fail-open|studentId={}|err={}", studentId, e.getMessage());
            return true;
        }
    }
}
