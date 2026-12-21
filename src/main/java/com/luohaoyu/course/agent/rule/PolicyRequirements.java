package com.luohaoyu.course.agent.rule;

import java.util.Map;

/**
 * 已匹配到的培养方案要求：policyVersion + 各类别要求学分（含 TOTAL 总学分伪类别）。
 * requiredByCategory 有序（TreeMap），便于稳定输出与断言。
 */
public record PolicyRequirements(String policyVersion, Map<String, Integer> requiredByCategory) {

    /** 总学分要求；方案里没有配置 TOTAL 时返回 null（由调用方决定如何报错，不猜默认值） */
    public Integer totalRequired() {
        return requiredByCategory.get("TOTAL");
    }

    public Integer requiredOf(String categoryCode) {
        return requiredByCategory.get(categoryCode);
    }
}
