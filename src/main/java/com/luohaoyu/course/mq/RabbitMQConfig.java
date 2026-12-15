package com.luohaoyu.course.mq;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 拓扑（Stage 3）：Direct 交换机 + 主队列 + 死信队列。
 *
 * ★ 为什么用 Direct 而不是 Fanout：
 *   选课落库只有一个消费者组，Fanout 会把同一条消息广播给所有绑定队列，
 *   将来加"选课通知"消费者时会重复落库。Direct 用 routingKey 精确路由，
 *   新增消费者只需新队列 + 新 key，互不干扰。
 *
 * ★ 死信链路的设计取舍：
 *   主队列 x-dead-letter-exchange 指向 DLX，x-dead-letter-routing-key 固定为 dlq。
 *   消息被拒绝（basic.reject/nack 且不重入队）或 TTL 过期 → 自动进死信队列，
 *   不阻塞主链路。重试策略：消费端固定重投 3 次后转死信，避免坏消息无限循环
 *   （无限重试会把 RabbitMQ 变成"死循环泵"，占满连接与 CPU）。
 *
 * ★ 队列持久化 + 消息持久化（convertMessageToMessage 默认 deliveryMode=PERSISTENT）：
 *   洪峰期间 RabbitMQ 重启不能丢选课记录——这是"异步落库"敢用的前提。
 *   代价是每次落盘有 IO 开销，但比同步写 MySQL 的锁竞争便宜得多。
 */
@Configuration
public class RabbitMQConfig {

    public static final String EXCHANGE = "course.selection.exchange";
    public static final String ROUTING_KEY = "selection.created";
    public static final String QUEUE = "course.selection.queue";
    public static final String DLX_EXCHANGE = "course.selection.dlx.exchange";
    public static final String DLQ_ROUTING_KEY = "selection.dead";
    public static final String DLQ = "course.selection.dlq";

    @Bean
    public DirectExchange selectionExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    @Bean
    public Queue selectionQueue() {
        return QueueBuilder.durable(QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Binding selectionBinding() {
        return BindingBuilder.bind(selectionQueue()).to(selectionExchange()).with(ROUTING_KEY);
    }

    @Bean
    public DirectExchange dlxExchange() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue dlq() {
        return QueueBuilder.durable(DLQ).build();
    }

    @Bean
    public Binding dlqBinding() {
        return BindingBuilder.bind(dlq()).to(dlxExchange()).with(DLQ_ROUTING_KEY);
    }

    /** JSON 转换器：与生产者/消费者共用同一契约类，避免字节级 hand-rolled JSON */
    @Bean
    public Jackson2JsonMessageConverter jackson2JsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
