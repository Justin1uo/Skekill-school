package com.luohaoyu.course.mq;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * 选课消息生产者（Stage 3）。
 *
 * ★ 为什么在事务提交之后才发消息（关键顺序）：
 *   若在 @Transactional 方法内直接 convertAndSend，消息可能先于 DB 事务提交到达消费者，
 *   消费端按消息里的 studentId/courseId 去查库发现"不存在"→ 误判为重复/无效消息。
 *   所以用 TransactionSynchronizationManager 注册 afterCommit 回调，事务提交后才发。
 *   ★ 代价：提交成功但发消息失败 = DB 有选课记录但 Redis 名额已扣、消息丢失。
 *     这是"事务消息"要解决的问题完整版才有的能力（需 local-message 表 / RocketMQ 事务消息）。
 *     本项目的兜底：消费端幂等 + 定时对账（P1，压测用 SQL 直接核对超卖数），
 *     且发消息失败会打 error 日志并抛异常让编排层感知（不做静默吞掉）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SelectionProducer {

    private final RabbitTemplate rabbitTemplate;

    public void send(SelectionMessage message) {
        rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, message);
        log.info("mq|send|studentId={}|courseId={}|selectionId={}",
                message.getStudentId(), message.getCourseId(), message.getSelectionId());
    }
}
