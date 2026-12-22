package com.luohaoyu.course.agent.tool;

import com.luohaoyu.course.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 数组参数解析单测（M3）：LLM 传数组时同样严格校验元素类型/正数/长度。
 */
class ToolArgsListTest {

    @Test
    @DisplayName("正整数数组：接受 Number/数字字符串，保持顺序")
    void positiveLongListAcceptsNumbersAndStrings() {
        Map<String, Object> args = new HashMap<>();
        args.put("ids", Arrays.asList(3, "1", 2));
        assertEquals(List.of(3L, 1L, 2L), ToolArgs.requirePositiveLongList(args, "ids", 5));
        assertNull(ToolArgs.optionalPositiveLongList(args, "missing", 5));
    }

    @Test
    @DisplayName("正整数数组：拒绝非数组/null 元素/0/负数/浮点/注入文本/超长")
    void positiveLongListRejectsBadValues() {
        Map<String, Object> args = new HashMap<>();
        args.put("ids", "1,2");
        assertThrows(BizException.class, () -> ToolArgs.requirePositiveLongList(args, "ids", 5));

        args.put("ids", Arrays.asList(1, null));
        assertThrows(BizException.class, () -> ToolArgs.requirePositiveLongList(args, "ids", 5));

        for (Object bad : new Object[]{0, -1, 1.5, "0", "-2", "1; DROP TABLE selection", true}) {
            List<Object> list = new ArrayList<>();
            list.add(1);
            list.add(bad);
            args.put("ids", list);
            assertThrows(BizException.class, () -> ToolArgs.requirePositiveLongList(args, "ids", 5),
                    "应拒绝元素: " + bad);
        }

        args.put("ids", List.of(1, 2, 3, 4, 5, 6));
        assertThrows(BizException.class, () -> ToolArgs.requirePositiveLongList(args, "ids", 5));

        args.put("ids", List.of());
        assertThrows(BizException.class, () -> ToolArgs.requirePositiveLongList(args, "ids", 5));
    }

    @Test
    @DisplayName("字符串数组：去空白；拒绝非字符串/空串/超长/超数量")
    void stringListRules() {
        Map<String, Object> args = new HashMap<>();
        args.put("pref", List.of(" MAJOR_ELECTIVE ", "GENERAL"));
        assertEquals(List.of("MAJOR_ELECTIVE", "GENERAL"), ToolArgs.optionalStringList(args, "pref", 4, 32));

        args.put("pref", List.of("a", 1));
        assertThrows(BizException.class, () -> ToolArgs.optionalStringList(args, "pref", 4, 32));

        args.put("pref", List.of("a", "   "));
        assertThrows(BizException.class, () -> ToolArgs.optionalStringList(args, "pref", 4, 32));

        args.put("pref", List.of("x".repeat(33)));
        assertThrows(BizException.class, () -> ToolArgs.optionalStringList(args, "pref", 4, 32));

        args.put("pref", List.of("a", "b", "c", "d", "e"));
        assertThrows(BizException.class, () -> ToolArgs.optionalStringList(args, "pref", 4, 32));
    }
}
