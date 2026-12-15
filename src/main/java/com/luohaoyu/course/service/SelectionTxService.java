package com.luohaoyu.course.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import com.luohaoyu.course.concurrent.SelectionLua;
import com.luohaoyu.course.domain.entity.Course;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.mapper.CourseMapper;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.luohaoyu.course.mapper.StudentMapper;
import com.luohaoyu.course.mq.SelectionMessage;
import com.luohaoyu.course.mq.SelectionProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 选课事务层（Stage 3）：独立 Bean 承载 @Transactional。
 *
 * ★ 为什么必须独立 Bean（面试第 4 问）：
 *   Spring 的 @Transactional 靠 AOP 代理生效。若同类内部方法互相调用（this.doSelect），
 *   走的是目标对象本身、绕过代理 → 事务注解形同虚设。拆成独立 Bean 后
 *   SelectionService 通过注入的代理对象调用，事务才真正开启。
 *
 * ★ 为什么锁在事务外层（面试第 3 问，必考坑）：
 *   若锁加在 @Transactional 方法内部，Spring AOP 在方法返回时先释放锁、
 *   随后才提交事务（事务提交发生在代理层）。另一个请求此刻拿到锁，
 *   读到的仍是未提交的旧数据 → 冲突检测失效。
 *   正确顺序：加锁 → 开事务 → 校验 + 写 → 提交事务 → 释放锁。
 *   锁的生命周期必须【完全包住】事务生命周期，编排层 SelectionService 就是这个包壳。
 *
 * ★ 为什么 Lua 扣减放在校验之后、写库之前：
 *   先做冲突/学分校验（读多写少、可快速失败），校验通过才扣名额——
 *   避免"名额扣了但发现时间冲突"导致频繁补偿。若写库失败，补偿脚本回退名额。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SelectionTxService {

    private final CourseMapper courseMapper;
    private final StudentMapper studentMapper;
    private final SelectionMapper selectionMapper;
    private final SelectionLua selectionLua;
    private final SelectionProducer selectionProducer;

    @Value("${selection.async-db:false}")
    private boolean asyncDb;

    /**
     * 事务方法：由 SelectionService 在【学生锁内】调用，事务在锁内提交。
     * 返回 selectionId；异步落库时该 ID 随消息发送，DB 里由消费端 upsert。
     */
    @Transactional(rollbackFor = Exception.class)
    public Long doSelect(Long studentId, Long courseId) {
        // ---- 1. 课程存在 + 开放状态（DB 读，走主键索引，无缓存穿透风险）----
        Course course = courseMapper.selectById(courseId);
        if (course == null || course.getStatus() == null || course.getStatus() != 1) {
            throw new BizException(ErrorCode.COURSE_NOT_FOUND);
        }

        // ---- 2. 时间冲突检测（学生维度，锁内读，串行保证快照一致）----
        validateTimeConflict(studentId, courseId);

        // ---- 3. 学分上限校验 ----
        validateCredit(studentId, course.getCredit());

        // ---- 4. Lua 原子扣减名额（课程维度，无锁）----
        // 失败（满/重复/未预热）直接抛异常 → 事务回滚（此时还没写库）
        selectionLua.deductOrThrow(studentId, courseId);

        // ---- 5. 落库：同步 INSERT 或 MQ 异步 ----
        long selectionId = IdWorker.getId();
        if (asyncDb) {
            // ★ afterCommit 发消息：消息不能在事务提交前到达消费端，
            //   否则消费端按 message 查库会查不到刚"应该"写入的行。
            //   TransactionSynchronizationManager 是 Spring 提供的标准钩子：
            //   事务提交成功后才回调 send；回滚则不发。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    selectionProducer.send(new SelectionMessage(
                            studentId, courseId, selectionId, System.currentTimeMillis()));
                }
            });
        } else {
            try {
                // 同步INSERT。若唯一索引兜底捕获重复写（Redis 锁失效的极端场景），
                // 补偿回退 Lua 名额（事务会回滚，但 Redis 不在事务里）——
                // 注意：补偿放在 catch 里、事务回滚之前执行；若补偿本身失败，
                // 名额少一个（少卖），但不会产生重复选课——宁可少卖不可超卖。
                selectionMapper.upsertSelection(selectionId, studentId, courseId);
            } catch (Exception e) {
                selectionLua.refund(studentId, courseId);
                throw e;
            }
        }

        log.info("select|tx ok|studentId={}|courseId={}|selectionId={}|async={}",
                studentId, courseId, selectionId, asyncDb);
        return selectionId;
    }

    /**
     * 时间冲突：把两个集合都展开成 "day:period" 离散点位，求交集。
     *
     * ★ 为什么用离散点位而不是区间比较：
     *   选课节次是 1-12 的整数、课表粒度是节，"周三 3-4 节"展开成 "3:3","3:4" 两个元素。
     *   冲突 = 两个 Set 有交集，O(n*m) 且 n,m ≤ 24，无需复杂 SQL 区间重叠判断。
     *   CourseSchedule.toSlot() 就是为这个语义服务的。
     */
    private void validateTimeConflict(Long studentId, Long courseId) {
        List<Map<String, Object>> occupied = selectionMapper.selectOccupiedSlots(studentId, courseId);
        List<Map<String, Object>> target = selectionMapper.selectCourseSlots(courseId);
        if (target == null || target.isEmpty()) {
            return; // 该课无时段记录，视为无时段约束（测试数据允许）
        }

        Set<String> occupiedSlots = new HashSet<>();
        for (Map<String, Object> r : occupied) {
            expandSlots(r, occupiedSlots);
        }
        for (Map<String, Object> r : target) {
            int day = ((Number) r.get("dayOfWeek")).intValue();
            int from = ((Number) r.get("startPeriod")).intValue();
            int to = ((Number) r.get("endPeriod")).intValue();
            for (int p = from; p <= to; p++) {
                if (occupiedSlots.contains(day + ":" + p)) {
                    log.warn("select|reject conflict|studentId={}|courseId={}|slot={}:{}",
                            studentId, courseId, day, p);
                    throw new BizException(ErrorCode.TIME_CONFLICT);
                }
            }
        }
    }

    private void expandSlots(Map<String, Object> r, Set<String> out) {
        int day = ((Number) r.get("dayOfWeek")).intValue();
        int from = ((Number) r.get("startPeriod")).intValue();
        int to = ((Number) r.get("endPeriod")).intValue();
        for (int p = from; p <= to; p++) {
            out.add(day + ":" + p);
        }
    }

    /**
     * 学分校验：current + targetCredit > maxCredit → 1005。
     *
     * ★ 为什么放在学生锁内：同一个学生的两门课选课请求并发时，
     *   如果都在事务外算 current，可能双双看到 current=28、各加 3 → 34 超上限。
     *   学生锁把同一学生的操作串行化，第二个请求才能看到第一个提交的学分总额。
     */
    private void validateCredit(Long studentId, Integer targetCredit) {
        Student student = studentMapper.selectById(studentId);
        if (student == null) {
            throw new BizException(ErrorCode.PARAM_ERROR);
        }
        Integer current = selectionMapper.sumCredits(studentId);
        int max = student.getMaxCredit() == null ? 30 : student.getMaxCredit();
        int add = targetCredit == null ? 0 : targetCredit;
        if ((current == null ? 0 : current) + add > max) {
            log.warn("select|reject credit|studentId={}|current={}|add={}|max={}",
                    studentId, current, add, max);
            throw new BizException(ErrorCode.CREDIT_EXCEEDED);
        }
    }
}
