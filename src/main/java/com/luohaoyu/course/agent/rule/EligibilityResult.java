package com.luohaoyu.course.agent.rule;

import java.util.List;
import java.util.Map;

/**
 * 选课资格预检结果（只读判断，不改任何状态）。
 *
 * @param eligible  是否当前可选；false 时 blockCode 必为 1001/1002/1003/1004/1005/1007 之一
 * @param blockCode 命中的业务码；eligible=true 时为 null
 * @param reason    面向用户的拒绝原因（eligible=true 时为通过说明）
 * @param nextSteps 可执行下一步建议
 * @param evidence  结构化证据（余量/冲突时段/当前学分与上限等），供解释与测试断言
 */
public record EligibilityResult(boolean eligible, Integer blockCode, String reason,
                                List<String> nextSteps, Map<String, Object> evidence) {

    public static EligibilityResult pass(String reason, List<String> nextSteps, Map<String, Object> evidence) {
        return new EligibilityResult(true, null, reason, nextSteps, evidence);
    }

    public static EligibilityResult block(int code, String reason, List<String> nextSteps,
                                          Map<String, Object> evidence) {
        return new EligibilityResult(false, code, reason, nextSteps, evidence);
    }
}
