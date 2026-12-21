package com.luohaoyu.course.agent.rule;

/**
 * 培养方案未配置异常。
 *
 * ★ 为什么单独一个异常而不是返回 null / 默认值：需求红线"匹配不到政策必须显式报错，
 * 不得用默认值猜测"。返回 null 迟早有人写 orElse(150)；异常在单测与 M2 工具层都能被
 * 显式转成面向用户的"当前培养方案未配置"提示。
 */
public class PolicyNotConfiguredException extends RuntimeException {

    public PolicyNotConfiguredException(String message) {
        super(message);
    }
}
