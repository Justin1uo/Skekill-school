package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.domain.entity.GraduationPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 培养方案匹配单测（M1 门禁）：政策版本隔离、ALL 通配与精确优先、未配置显式报错。
 */
class PolicyMatcherTest {

    private static GraduationPolicy policy(String version, String grade, String major,
                                           String code, Integer credits) {
        GraduationPolicy p = new GraduationPolicy();
        p.setPolicyVersion(version);
        p.setGrade(grade);
        p.setMajor(major);
        p.setCategoryCode(code);
        p.setRequiredCredits(credits);
        p.setSourceNote("单测");
        return p;
    }

    @Test
    @DisplayName("版本隔离：同一学生只命中自己 policy_version 的方案（A=150，B=160）")
    void versionIsolation() {
        List<GraduationPolicy> policies = List.of(
                policy("DEMO-2026A", "ALL", "ALL", "TOTAL", 150),
                policy("DEMO-2026A", "ALL", "ALL", "MAJOR_REQUIRED", 80),
                policy("DEMO-2026B", "ALL", "ALL", "TOTAL", 160),
                policy("DEMO-2026B", "ALL", "ALL", "MAJOR_REQUIRED", 80));

        PolicyRequirements a = PolicyMatcher.match(policies, "DEMO-2026A", "2022", "计算机");
        PolicyRequirements b = PolicyMatcher.match(policies, "DEMO-2026B", "2024", "计算机");

        assertEquals(150, a.totalRequired());
        assertEquals(160, b.totalRequired());
        assertEquals("DEMO-2026A", a.policyVersion());
        assertEquals("DEMO-2026B", b.policyVersion());
        // 版本 A 的学生绝不会读到版本 B 的规则
        assertEquals(150, a.requiredOf("TOTAL"));
    }

    @Test
    @DisplayName("ALL 通配兜底 + 精确匹配优先于 ALL")
    void allFallbackAndExactPrecedence() {
        List<GraduationPolicy> policies = List.of(
                policy("V1", "ALL", "ALL", "TOTAL", 150),
                policy("V1", "ALL", "ALL", "MAJOR_REQUIRED", 80),
                policy("V1", "2024", "计算机", "TOTAL", 155));

        // 精确命中年级+专业 → 155
        assertEquals(155, PolicyMatcher.match(policies, "V1", "2024", "计算机").totalRequired());
        // 仅年级命中（专业走 ALL）→ 该行 major 不等于学生专业，不参与匹配 → 150
        assertEquals(150, PolicyMatcher.match(policies, "V1", "2024", "数学").totalRequired());
        // 都没命中 → ALL 兜底 150
        assertEquals(150, PolicyMatcher.match(policies, "V1", "2023", "计算机").totalRequired());
        // TOTAL 之外的类别走 ALL
        assertEquals(80, PolicyMatcher.match(policies, "V1", "2024", "计算机")
                .requiredOf("MAJOR_REQUIRED"));
    }

    @Test
    @DisplayName("五类要求（TOTAL + 四个类别）全部解析出来")
    void allCategoriesResolved() {
        List<GraduationPolicy> policies = List.of(
                policy("DEMO-2026A", "ALL", "ALL", "TOTAL", 150),
                policy("DEMO-2026A", "ALL", "ALL", "MAJOR_REQUIRED", 80),
                policy("DEMO-2026A", "ALL", "ALL", "MAJOR_ELECTIVE", 30),
                policy("DEMO-2026A", "ALL", "ALL", "GENERAL", 20),
                policy("DEMO-2026A", "ALL", "ALL", "PUBLIC_ELECTIVE", 20));

        PolicyRequirements req = PolicyMatcher.match(policies, "DEMO-2026A", "2022", "英语");

        assertEquals(5, req.requiredByCategory().size());
        assertEquals(150, req.totalRequired());
        assertEquals(80, req.requiredOf("MAJOR_REQUIRED"));
        assertEquals(30, req.requiredOf("MAJOR_ELECTIVE"));
        assertEquals(20, req.requiredOf("GENERAL"));
        assertEquals(20, req.requiredOf("PUBLIC_ELECTIVE"));
    }

    @Test
    @DisplayName("未配置培养方案：显式抛错，不用默认值猜测")
    void missingPolicyThrows() {
        List<GraduationPolicy> policies = List.of(
                policy("DEMO-2026A", "ALL", "ALL", "TOTAL", 150));

        PolicyNotConfiguredException ex = assertThrows(PolicyNotConfiguredException.class,
                () -> PolicyMatcher.match(policies, "DEMO-2099", "2022", "计算机"));

        assertTrue(ex.getMessage().contains("未配置培养方案"));
        assertTrue(ex.getMessage().contains("DEMO-2099"));
    }

    @Test
    @DisplayName("学生未绑定 policy_version / 政策表为空：均显式抛错")
    void blankVersionAndEmptyTableThrow() {
        List<GraduationPolicy> policies = List.of(
                policy("DEMO-2026A", "ALL", "ALL", "TOTAL", 150));

        assertThrows(PolicyNotConfiguredException.class,
                () -> PolicyMatcher.match(policies, null, "2022", "计算机"));
        assertThrows(PolicyNotConfiguredException.class,
                () -> PolicyMatcher.match(policies, "  ", "2022", "计算机"));
        assertThrows(PolicyNotConfiguredException.class,
                () -> PolicyMatcher.match(List.of(), "DEMO-2026A", "2022", "计算机"));
    }

    @Test
    @DisplayName("规则行缺少要求学分：显式抛错，不按 0 处理")
    void missingCreditsThrows() {
        List<GraduationPolicy> policies = List.of(
                policy("DEMO-2026A", "ALL", "ALL", "TOTAL", null));

        assertThrows(PolicyNotConfiguredException.class,
                () -> PolicyMatcher.match(policies, "DEMO-2026A", "2022", "计算机"));
    }
}
