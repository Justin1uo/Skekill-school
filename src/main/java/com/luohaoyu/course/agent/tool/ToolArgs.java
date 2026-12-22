package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 工具参数解析（严格类型校验，不信任 LLM 传来的 JSON 形状）。
 *
 * 规则：缺必填 → 400；数字字段只接受整数 Number 或纯整数字符串（LLM 常把 id 写成 "1"），
 * 浮点/布尔/对象/数组一律拒绝；字符串字段限长防超长 payload 进日志与 SQL 参数。
 */
public final class ToolArgs {

    private ToolArgs() {
    }

    public static long requirePositiveLong(Map<String, Object> args, String key) {
        Long v = optionalPositiveLong(args, key);
        if (v == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少必填参数: " + key);
        }
        return v;
    }

    public static Long optionalPositiveLong(Map<String, Object> args, String key) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        Object raw = args.get(key);
        long value;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (d != Math.rint(d)) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 必须为正整数");
            }
            value = n.longValue();
        } else if (raw instanceof String s) {
            String t = s.trim();
            if (!t.matches("\\d{1,18}")) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 必须为正整数");
            }
            value = Long.parseLong(t);
        } else {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 必须为正整数");
        }
        if (value <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 必须为正整数");
        }
        return value;
    }

    public static String requireString(Map<String, Object> args, String key, int maxLen) {
        String v = optionalString(args, key, maxLen);
        if (v == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少必填参数: " + key);
        }
        return v;
    }

    public static String optionalString(Map<String, Object> args, String key, int maxLen) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        Object raw = args.get(key);
        if (!(raw instanceof String s)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 应为字符串");
        }
        if (s.length() > maxLen) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 过长（最多 " + maxLen + " 字符）");
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    // ==================== M3：数组参数（LLM 常传 [1,2] 或 ["1","2"]，统一严格校验） ====================

    public static List<Long> requirePositiveLongList(Map<String, Object> args, String key, int maxSize) {
        List<Long> v = optionalPositiveLongList(args, key, maxSize);
        if (v == null || v.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "缺少必填参数: " + key + "（不能为空数组）");
        }
        return v;
    }

    public static List<Long> optionalPositiveLongList(Map<String, Object> args, String key, int maxSize) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        Object raw = args.get(key);
        if (!(raw instanceof List<?> list)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 应为整数数组");
        }
        if (list.size() > maxSize) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "参数 " + key + " 元素过多（最多 " + maxSize + " 个）");
        }
        List<Long> out = new ArrayList<>(list.size());
        for (Object el : list) {
            if (el == null) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 不能包含 null 元素");
            }
            long value;
            if (el instanceof Number n) {
                double d = n.doubleValue();
                if (d != Math.rint(d)) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 的每个元素必须为正整数");
                }
                value = n.longValue();
            } else if (el instanceof String s) {
                String t = s.trim();
                if (!t.matches("\\d{1,18}")) {
                    throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 的每个元素必须为正整数");
                }
                value = Long.parseLong(t);
            } else {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 的每个元素必须为正整数");
            }
            if (value <= 0) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 的每个元素必须为正整数");
            }
            out.add(value);
        }
        return out;
    }

    public static List<String> optionalStringList(Map<String, Object> args, String key, int maxSize, int maxLen) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        Object raw = args.get(key);
        if (!(raw instanceof List<?> list)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 应为字符串数组");
        }
        if (list.size() > maxSize) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "参数 " + key + " 元素过多（最多 " + maxSize + " 个）");
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object el : list) {
            if (!(el instanceof String s)) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 的每个元素应为字符串");
            }
            if (s.length() > maxLen) {
                throw new BizException(ErrorCode.PARAM_ERROR,
                        "参数 " + key + " 的元素过长（最多 " + maxLen + " 字符）");
            }
            String t = s.trim();
            if (t.isEmpty()) {
                throw new BizException(ErrorCode.PARAM_ERROR, "参数 " + key + " 不能包含空字符串");
            }
            out.add(t);
        }
        return out;
    }
}
