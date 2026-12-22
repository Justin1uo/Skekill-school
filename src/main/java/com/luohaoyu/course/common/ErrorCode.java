package com.luohaoyu.course.common;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 业务错误码（蓝图第 5 节，1001-1007 与蓝图一一对应，不要改数字）。
 *
 * 压测时错误码就是"分类计数器"：JMeter 聚合报告只能看 HTTP 200，
 * 靠 code 才能区分"名额已满(1002)"是正常业务拒绝还是"超卖 bug"。
 */
@Getter
@AllArgsConstructor
public enum ErrorCode {

    SUCCESS(0, "ok"),

    PARAM_ERROR(400, "参数错误"),
    SYSTEM_ERROR(500, "系统异常"),

    COURSE_NOT_FOUND(1001, "课程不存在"),
    COURSE_FULL(1002, "名额已满"),
    DUPLICATE_SELECTION(1003, "重复选课"),
    TIME_CONFLICT(1004, "上课时间冲突"),
    CREDIT_EXCEEDED(1005, "学分超限"),
    BUSY(1006, "系统繁忙，请稍后重试"),   // 限流拒绝 / 抢锁失败，快速失败优于排队
    NOT_WARMED_UP(1007, "选课尚未开放"),  // Redis 中无名额数据 = 未预热，直接拒绝而非回源

    // ---- Agent 工具层错误码（M2 新增；与选课 1001–1007 区分，避免口径混淆）----
    AGENT_SESSION_INVALID(2001, "会话无效或已过期，请重新登录"),
    AGENT_FORBIDDEN(2002, "无权访问该学生的数据"),
    AGENT_TOOL_NOT_FOUND(2003, "工具不存在"),
    AGENT_TOOL_TIMEOUT(2004, "工具执行超时"),
    AGENT_RATE_LIMITED(2005, "请求过于频繁，请稍后重试"),
    AGENT_SESSION_CONFLICT(2006, "会话状态已更新，请刷新后重试"),
    POLICY_NOT_CONFIGURED(2007, "当前培养方案未配置");

    private final int code;
    private final String msg;
}
