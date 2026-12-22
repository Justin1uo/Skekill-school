package com.luohaoyu.course.agent.solver;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 方案硬约束违规项（结构化，供 LLM 逐条修正；code 复用业务错误码语义）。
 *
 * type 取值：
 * - 1001 COURSE_NOT_FOUND / COURSE_NOT_OPEN / NO_SCHEDULE
 * - 1002 FULL
 * - 1003 PLAN_DUPLICATE / ALREADY_SELECTED / ALREADY_PASSED
 * - 1004 PLAN_TIME_CONFLICT / TIME_CONFLICT_SELECTED
 * - 1005 CREDIT_EXCEEDED
 * - 1007 NOT_WARMED
 */
public record PlanViolation(int code, String type, Long courseId, String message, Map<String, Object> evidence) {

    public PlanViolation {
        // 用 LinkedHashMap 保序、允许 null 值（Map.copyOf 遇 null 会抛 NPE，证据字段可能来自 nullable 列）
        evidence = evidence == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(evidence));
    }
}
