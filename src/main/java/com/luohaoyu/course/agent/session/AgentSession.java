package com.luohaoyu.course.agent.session;

import lombok.Data;

/**
 * Agent 会话状态（存 Redis agent:session:{tokenHash} 的 JSON）。
 *
 * ★ 会话是【短期访问凭据 + 多轮上下文】，不是学生档案：
 *   studentId 决定"这是谁"，version 用于并发更新 CAS，
 *   intent/lastRecommended/lastPlan 留给 M3/M4 保存上一轮规划结果。
 *   学生身份、成绩、政策这些事实数据永远在 MySQL，不靠本对象保真。
 */
@Data
public class AgentSession {

    /** 随机不透明会话标识（进审计日志；与发给客户端的 token 不是同一个值） */
    private String sessionId;

    /** 会话绑定的学生，由登录态签发时确定，之后不可更改 */
    private Long studentId;

    /** 版本号：每次 CAS 更新 +1，防同一学生多标签页/多端并发覆盖 */
    private Integer version;

    /** 最近一次意图（留给 M4/M5 记录，可为空） */
    private String lastIntent;

    /** 最近一次推荐的课程 ID 列表（M3 写入；M2 只预留字段） */
    private java.util.List<Long> lastRecommended;

    /** 最近一次学期方案摘要 JSON（M3 写入；M2 只预留字段） */
    private String lastPlan;

    /** 创建/最近更新时间（epoch 毫秒） */
    private Long createdAt;

    private Long updatedAt;
}
