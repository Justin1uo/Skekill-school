package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 工具参数解析单测（M2）：严格类型、拒绝注入文本/浮点/非正数。
 */
class ToolArgsTest {

    @Test
    @DisplayName("正整数：接受 Number 与纯数字字符串")
    void positiveLongAcceptsNumberAndNumericString() {
        Map<String, Object> args = new HashMap<>();
        args.put("a", 12);
        args.put("b", "15");
        args.put("c", " 7 ");
        assertEquals(12L, ToolArgs.requirePositiveLong(args, "a"));
        assertEquals(15L, ToolArgs.requirePositiveLong(args, "b"));
        assertEquals(7L, ToolArgs.requirePositiveLong(args, "c"));
    }

    @Test
    @DisplayName("正整数：拒绝 0/负数/浮点/注入文本/布尔/缺失")
    void positiveLongRejectsBadValues() {
        Map<String, Object> args = new HashMap<>();
        for (Object bad : new Object[]{0, -1, 1.5, "0", "-3", "1; DROP TABLE selection", "1 OR 1=1", true}) {
            args.put("v", bad);
            assertThrows(BizException.class, () -> ToolArgs.requirePositiveLong(args, "v"),
                    "应拒绝: " + bad);
        }
        args.remove("v");
        assertThrows(BizException.class, () -> ToolArgs.requirePositiveLong(args, "v"));
    }

    @Test
    @DisplayName("可选字符串：去空白、空串视为未传、超长拒绝")
    void optionalStringRules() {
        Map<String, Object> args = new HashMap<>();
        args.put("q", "  信号  ");
        assertEquals("信号", ToolArgs.optionalString(args, "q", 10));
        args.put("q", "   ");
        assertNull(ToolArgs.optionalString(args, "q", 10));
        args.put("q", "x".repeat(11));
        assertThrows(BizException.class, () -> ToolArgs.optionalString(args, "q", 10));
        args.put("q", 123);
        assertThrows(BizException.class, () -> ToolArgs.optionalString(args, "q", 10));
    }
}
