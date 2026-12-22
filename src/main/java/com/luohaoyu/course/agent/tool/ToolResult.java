package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.common.ErrorCode;
import lombok.Getter;

import java.time.Instant;

/**
 * 工具统一返回：{code, message, data, asOf}（与既有 Result 同构，额外带数据快照时间）。
 *
 * ★ 为什么必须带 asOf：
 *   选课系统有 MQ 异步落库与缓存，读到的数据天然存在"某个时刻"的快照语义。
 *   Agent 回答"余量 3 个"必须能说清是几点几分查到的，否则之后被抢光时无法解释。
 * ★ code 语义：0 = 工具执行成功（业务结论在 data 里，例如 check_eligibility 的 eligible=false）；
 *   非 0 = 工具/查询被拒绝（1001–1007 选课业务码，2001–2007 Agent 层码）。
 */
@Getter
public class ToolResult {

    private final int code;
    private final String message;
    private final Object data;
    private final String asOf;

    private ToolResult(int code, String message, Object data, String asOf) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.asOf = asOf;
    }

    public static ToolResult ok(Object data) {
        return new ToolResult(ErrorCode.SUCCESS.getCode(), ErrorCode.SUCCESS.getMsg(), data, nowAsOf());
    }

    public static ToolResult fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.getMsg());
    }

    public static ToolResult fail(ErrorCode errorCode, String message) {
        return fail(errorCode, message, null);
    }

    public static ToolResult fail(ErrorCode errorCode, String message, Object data) {
        return new ToolResult(errorCode.getCode(), message == null ? errorCode.getMsg() : message, data, nowAsOf());
    }

    /** ISO-8601 UTC 时间戳；所有工具返回的快照时间统一来源 */
    public static String nowAsOf() {
        return Instant.now().toString();
    }
}
