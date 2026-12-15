package com.luohaoyu.course.service;

import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.concurrent.TokenBucketLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 选课编排层（Stage 3 + Stage 4）：限流 → 学生锁 → 事务层。
 *
 * ★ 本类【不加 @Transactional】——事务只在 SelectionTxService 里。
 *   原因：事务由 AOP 代理管理，如果把锁和事务放在同一个 @Transactional 方法里，
 *   方法返回时【锁先释放、事务后提交】——另一请求拿到锁时读到的还是旧数据，
 *   冲突检测/学分校验全部失效（面试第 3 问的标准答案）。
 *   正确顺序：加锁 → 事务内校验+写 → 事务提交 → 释放锁。
 *
 * ★ 朴素 v1 基线已被替换：v1 代码保留在 git tag v1-baseline，
 *   Stage 5 压测时 git checkout v1-baseline 即可跑对照组，不会丢失基线。
 *
 * ★ 洪峰下"快速失败"优先于"排队等待"：
 *   tryLock(waitTime=500ms, leaseTime=10s) —— 抢不到锁就在 500ms 内返回 1006，
 *   不让学生请求堆积成几万条线程把 Tomcat 拖垮。
 *   leaseTime 显式 10s 意味着【不启用看门狗】：业务正常在毫秒级完成，
 *   10s 足够兜底；万一线程卡死，10s 后锁自动释放，避免死锁堆积。
 *   （若业务可能超过 10s，才改用不传 leaseTime 的看门狗模式——这是取舍点，
 *    已写进技术笔记；当前选课是短事务，固定租期更可控。）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SelectionService {

    private final RedissonClient redissonClient;
    private final SelectionTxService selectionTxService;
    private final TokenBucketLimiter tokenBucketLimiter;

    @Value("${selection.rate-limit.enabled:false}")
    private boolean rateLimitEnabled;

    public Long select(Long studentId, Long courseId) {
        // ---- Stage 4：令牌桶限流（按 studentId，不按 IP）----
        // 开关默认关：Stage 3 验证先不看限流干扰；Stage 5 压测 v4 打开。
        if (rateLimitEnabled && !tokenBucketLimiter.tryAcquire(studentId)) {
            log.warn("select|reject rate-limit|studentId={}|courseId={}", studentId, courseId);
            throw new BizException(ErrorCode.BUSY);
        }

        // ---- Stage 3：学生维度锁（粒度 = 一个学生，不同学生之间零竞争）----
        RLock lock = redissonClient.getLock(CacheKeys.selectLock(studentId));
        boolean locked = false;
        try {
            // ★ 单位陷阱（2026-12-15 实测踩到）：waitTime=500ms、leaseTime=10_000ms。
            //   曾误写成 tryLock(500, 10, MILLISECONDS)=10ms 租期，锁在事务完成前就过期，
            //   unlock 抛 IllegalMonitorStateException → 用户看到 500。毫秒单位下 10 与 10000 差三个数量级。
            locked = lock.tryLock(500, 10_000, TimeUnit.MILLISECONDS);
            if (!locked) {
                log.warn("select|reject lock busy|studentId={}|courseId={}", studentId, courseId);
                throw new BizException(ErrorCode.BUSY);
            }

            // ★ 关键：事务方法在独立 Bean 中调用，@Transactional 才会生效
            return selectionTxService.doSelect(studentId, courseId);

        } catch (InterruptedException e) {
            // 等待锁时被中断：恢复中断标志，向上抛系统繁忙（不是业务失败）
            Thread.currentThread().interrupt();
            log.error("select|lock interrupted|studentId={}", studentId, e);
            throw new BizException(ErrorCode.BUSY);
        } finally {
            // ★ 为什么判 isHeldByCurrentThread：
            //   若租期到期后锁已被别人持有，直接 unlock 会释放【别人的锁】→ 并发灾难。
            //   tryLock 有 leaseTime 时必须先确认锁还属于自己。
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
