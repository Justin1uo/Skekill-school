package com.luohaoyu.course.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Agent 审计日志（M1 只建表 + 实体；写入逻辑在 M2 网关门面统一落）。
 *
 * 只追加不修改；params_digest 存摘要，不落用户原文（防敏感信息进入审计表）。
 * degraded 记录 Jev/LLM 降级标记，评测时用它统计降级率。
 */
@Data
@TableName("agent_audit_log")
public class AgentAuditLog {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    private String traceId;

    private String sessionId;

    private Long studentId;

    private String intent;

    private String toolName;

    /** 参数摘要，不存敏感原文 */
    private String paramsDigest;

    private String resultCode;

    private Integer latencyMs;

    /** Jev/LLM 降级标记：1 降级 0 正常 */
    private Integer degraded;

    private LocalDateTime createdAt;
}
