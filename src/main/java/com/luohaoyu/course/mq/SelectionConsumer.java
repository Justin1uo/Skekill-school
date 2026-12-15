package com.luohaoyu.course.mq;

import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 选课落库消费者（Stage 3）：幂等 + 死信。
 *
 * ★ 幂等为什么需要两层（面试第 11 问）：
 *   第一层 sel:done:{studentId}:{courseId} 去重键——MQ 是 at-least-once 投递，
 *   网络抖动会让同一条消息重投；先 SETNX 去重键，重复消息直接 ACK 跳过，
 *   连一次 DB 都不打，洪峰回放时对数据库零压力。
 *   第二层 INSERT ... ON DUPLICATE KEY UPDATE + uk_student_course——
 *   去重键在 Redis，Redis 主从切换可能丢，唯一索引是最后一道，
 *   两层合起来才是"消费失败消息不丢、重复消息不脏"的完整答案。
 *
 * ★ 为什么手动 ACK 而不是 auto：
 *   自动 ACK 在消息刚投递就从队列移除，消费端处理到一半崩了 = 消息永久丢失。
 *   手动 ACK 在落库成功后才 basicAck，异常时 basicNack 让消息回到队列（重试 3 次后进死信）。
 *
 * ★ 为什么重试有上限：
 *   坏消息（比如字段缺失）无限重投会把 RabbitMQ 变成死循环泵，占满连接和 CPU。
 *   3 次后 basicNack(requeue=false) → 按主队列的 DLX 配置进 course.selection.dlq，
 *   人工排查后从管理台重新 publish 即可。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SelectionConsumer {

    private final SelectionMapper selectionMapper;
    private final StringRedisTemplate stringRedisTemplate;
    /** 消费失败最大重试次数（含首次投递共 3 次） */
    private static final int MAX_RETRY = 3;
    /** 消息头里的重试计数 key（AMQP 标准没有该字段，自己在 header 里维护） */
    private static final String RETRY_HEADER = "x-retry-count";

    @RabbitListener(queues = RabbitMQConfig.QUEUE, ackMode = "MANUAL")
    public void onMessage(SelectionMessage msg, Message raw, Channel channel) throws IOException {
        long deliveryTag = raw.getMessageProperties().getDeliveryTag();
        String doneKey = CacheKeys.selectionDone(msg.getStudentId(), msg.getCourseId());

        try {
            // 第一层：Redis 去重键。SETNX 返回 false = 之前已消费过，直接 ACK。
            Boolean first = stringRedisTemplate.opsForValue()
                    .setIfAbsent(doneKey, "1", 24, TimeUnit.HOURS);
            if (Boolean.FALSE.equals(first)) {
                log.info("mq|skip duplicate|studentId={}|courseId={}", msg.getStudentId(), msg.getCourseId());
                channel.basicAck(deliveryTag, false);
                return;
            }

            // 第二层：DB 幂等 upsert。唯一索引兜住去重键失效的场景。
            selectionMapper.upsertSelection(msg.getSelectionId(), msg.getStudentId(), msg.getCourseId());
            log.info("mq|persisted|studentId={}|courseId={}|selectionId={}|lagMs={}",
                    msg.getStudentId(), msg.getCourseId(), msg.getSelectionId(),
                    System.currentTimeMillis() - msg.getOccurredAt());
            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            // 落库失败 → 去重键必须删掉，否则下次重投会被当成"已消费"直接跳过 = 丢消息
            stringRedisTemplate.delete(doneKey);

            Map<String, Object> headers = new HashMap<>(raw.getMessageProperties().getHeaders());
            Object prev = headers.get(RETRY_HEADER);
            int attempt = (prev instanceof Number n ? n.intValue() : 0) + 1;
            log.error("mq|consume fail|attempt={}/{}|studentId={}|courseId={}|err={}",
                    attempt, MAX_RETRY, msg.getStudentId(), msg.getCourseId(), e.getMessage());

            if (attempt < MAX_RETRY) {
                // ★ 有限重试的标准写法：把消息重新 publish 回原队列（header 计数 +1），
                //   然后 ACK 掉当前这条。相比 basicNack(requeue=true) 的原地重投，
                //   重发布能携带重试次数，从而精确控制"3 次后进死信"；
                //   直接 nack 重入队无法区分第几次失败，会无限循环。
                headers.put(RETRY_HEADER, attempt);
                AMQP.BasicProperties props = new AMQP.BasicProperties.Builder()
                        .headers(headers)
                        .deliveryMode(2)   // 持久化，与生产者一致
                        .build();
                channel.basicPublish(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, props, raw.getBody());
                channel.basicAck(deliveryTag, false);
            } else {
                // 重试耗尽：requeue=false → 主队列 DLX 把消息送进 course.selection.dlq
                channel.basicNack(deliveryTag, false, false);
            }
        }
    }
}
