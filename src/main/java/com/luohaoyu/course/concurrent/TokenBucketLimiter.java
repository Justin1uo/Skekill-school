package com.luohaoyu.course.concurrent;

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
 * 令牌桶限流（Stage 4，蓝图第 4 节）。
 *
 * ★ 为什么按 studentId 而不是 IP（面试高频）：
 *   校园网 NAT 出口整栋宿舍楼共用一个公网 IP，按 IP 限流 = 一次误杀几千人；
 *   按 studentId 粒度与业务主体一致，恶意刷单也只是限制单个账号。
 *
 * ★ 为什么用令牌桶而不是固定窗口计数器：
 *   固定窗口在窗口边界有 2 倍突刺（前 1s 末 + 后 1s 初各打满）；
 *   令牌桶允许"攒桶"应对页面刚打开的正常连点，同时长期速率被 rate 约束。
 *
 * ★ 时间戳由 Java 传入而不是脚本内 redis.call('TIME')：
 *   含非确定性命令的脚本在主从复制/集群下有回放一致性问题，传参是标准做法。
 *   代价是依赖应用服务器时钟——本机单机部署无影响，多机需保证时钟同步。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TokenBucketLimiter {

    private final StringRedisTemplate stringRedisTemplate;

    @Value("${selection.rate-limit.capacity:10}")
    private int capacity;

    @Value("${selection.rate-limit.rate:5}")
    private int rate;

    private DefaultRedisScript<Long> script;

    @PostConstruct
    public void init() {
        script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/token_bucket.lua")));
        script.setResultType(Long.class);
    }

    /**
     * 尝试取一个令牌。true 放行，false 表示超频（编排层转 1006 快速失败）。
     *
     * ★ 参数选择理由（写进技术笔记，面试要能讲）：
     *   capacity=10：选课页刚打开的正常连点通常在 10 次以内，攒桶让这些请求不误杀；
     *   rate=5/s：单人持续 5 次/秒已经远超人工操作速度，且 5000 学生 × 5 = 25000 req/s
     *   的上限高于压测目标，限流不会成为正常流量的瓶颈。
     */
    public boolean tryAcquire(long studentId) {
        Long r = stringRedisTemplate.execute(
                script,
                List.of(CacheKeys.selectRateLimit(studentId)),
                String.valueOf(capacity), String.valueOf(rate), String.valueOf(System.currentTimeMillis()));
        if (r == null) {
            // Redis 异常时选择放行：限流是保护层，不应因自身故障阻断主链路，
            // 正确性由后面的 Lua + 锁 + 唯一索引保证。
            log.warn("rate-limit|redis error, fail-open|studentId={}", studentId);
            return true;
        }
        if (r.intValue() == 0) {
            log.warn("rate-limit|reject|studentId={}", studentId);
            return false;
        }
        return true;
    }
}
