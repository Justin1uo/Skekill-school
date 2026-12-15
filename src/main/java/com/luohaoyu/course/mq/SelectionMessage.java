package com.luohaoyu.course.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * 选课落库消息契约。
 *
 * ★ 为什么不用 String/JSON 裸传：消息体是压测可复现数据的一部分，字段契约固定后
 *   JMeter 与管理台重发消息都按这个格式，幂等键 sel:done 的拼装才有唯一口径。
 * ★ 为什么要 implements Serializable：本机 RabbitMQ 用 Jackson2JsonMessageConverter，
 *   这里保留 Serializable 是为了将来切换 JDK 序列化时消息体不重写。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SelectionMessage implements Serializable {
    private Long studentId;
    private Long courseId;
    /** 应用侧雪花 ID，消费端 INSERT 时直接用，不依赖 DB 自增回写 */
    private Long selectionId;
    /** 发消息时间戳（ms），用于观测 MQ 积压时延——压测记录里的"削峰效果"靠它 */
    private Long occurredAt;
}
