package com.luohaoyu.course.concurrent;

import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.List;

/**
 * 课程维度 Lua 扣减封装（Stage 3 主实现，蓝图 7.2）。
 *
 * ★ 为什么课程维度用 Lua 不用锁（面试区分度最高的一问）：
 *   一门课有上千学生同时抢，若给课程加锁，所有人串行 → QPS 崩。
 *   Lua 把 GET cap / SISMEMBER 判重 / DECR / SADD 全部放进一个脚本，
 *   Redis 单线程顺序执行脚本，中间不会插入其他命令——check-then-act 的
 *   竞态窗口被整个消掉，所以【无锁】也能保证不超卖、不重复。
 *
 * ★ 为什么用 StringRedisTemplate 而不是 RedisTemplate<Object,Object>：
 *   Lua 侧 KEYS 是纯 string，对象序列化器会把值写成带引号的 JSON，
 *   TONUMBER/SISMEMBER 的字节级比对会失败（边界约定见 RedisConfig 注释）。
 *
 * ★ 返回码映射集中在这里，不让 1/0/-1/-2 散落到 Service 层——
 *   Lua 返回值变了只需改这一处，压测脚本按业务码分类统计才稳定。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SelectionLua {

    private final StringRedisTemplate stringRedisTemplate;

    private DefaultRedisScript<Long> deductScript;
    private DefaultRedisScript<Long> refundScript;

    @PostConstruct
    public void init() {
        deductScript = load("lua/deduct_course.lua");
        refundScript = load("lua/refund_course.lua");
    }

    private DefaultRedisScript<Long> load(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource(path)));
        script.setResultType(Long.class);   // Lua 返回 1/0/-1/-2 → Java Long
        return script;
    }

    /**
     * 扣减名额 + 判重，原子完成。成功返回 true，失败抛对应业务异常。
     *
     * ★ 为什么"未预热(-1)"直接拒绝而不是回源 DB 扣减：
     *   洪峰下回源会把 MySQL 打穿；1007 让客户端稍后重试即可，
     *   这是热点系统将流量挡在缓存层的标准取舍。
     */
    public void deductOrThrow(long studentId, long courseId) {
        Long r = stringRedisTemplate.execute(
                deductScript,
                List.of(CacheKeys.courseCap(courseId), CacheKeys.courseSelected(courseId)),
                String.valueOf(studentId));

        log.debug("lua|deduct|studentId={}|courseId={}|code={}", studentId, courseId, r);
        if (r == null) {
            throw new BizException(ErrorCode.SYSTEM_ERROR);
        }
        switch (r.intValue()) {
            case 1:
                return;
            case 0:
                throw new BizException(ErrorCode.COURSE_FULL);
            case -1:
                throw new BizException(ErrorCode.NOT_WARMED_UP);
            case -2:
                throw new BizException(ErrorCode.DUPLICATE_SELECTION);
            default:
                log.error("lua|unknown code|studentId={}|courseId={}|code={}", studentId, courseId, r);
                throw new BizException(ErrorCode.SYSTEM_ERROR);
        }
    }

    /**
     * 扣减后的补偿回退（仅 DB 写入失败时调用）。
     *
     * ★ 为什么必须补偿：Lua 的副作用不在 MySQL 事务里，事务回滚时 Redis 不会跟着回滚。
     *   若只回滚 DB 不回退 Redis，名额会"凭空消失"（少卖），
     *   压测时表现为 selected_count 与实际余量对不上。
     *
     * ★ 为什么单独写一个 Lua 而不是 Java 里 SREM + INCR 两条命令：
     *   两条命令之间可能被其他请求插入；虽然学生锁串行化了同一学生的操作，
     *   但 INCR 与另一个学生的 DECR 交错时执行顺序不确定。放进 Lua 后
     *   "判断成员→移除→回补名额"是一个原子序列，回退不会重复加名额
     *   （脚本内先 SISMEMBER 确认存在，避免重复补偿导致名额虚增）。
     */
    public void refund(long studentId, long courseId) {
        Long r = stringRedisTemplate.execute(
                refundScript,
                List.of(CacheKeys.courseCap(courseId), CacheKeys.courseSelected(courseId)),
                String.valueOf(studentId));
        log.warn("lua|refund|studentId={}|courseId={}|done={}", studentId, courseId, r);
    }
}
