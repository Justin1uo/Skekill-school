package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.domain.entity.GraduationPolicy;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 培养方案匹配器（M1，纯函数）。
 *
 * 规则（04-需求文档 B3.3）：
 * 1. 匹配键 = policy_version + grade + major，三个维度都要对得上；
 * 2. grade/major 允许 'ALL' 通配，精确匹配优先于通配；
 * 3. ★ 版本隔离：policy_version 不同一律不认——学校改培养方案后，老生仍按自己
 *    入学时的版本算，绝不能被新版本"追溯"；
 * 4. 一条都匹配不到 → 抛 PolicyNotConfiguredException（显式报错，不兜底）。
 */
public final class PolicyMatcher {

    public static final String ALL = "ALL";

    private PolicyMatcher() {
    }

    /**
     * @param policies      全量政策行（可含多个版本、多个年级/专业）
     * @param policyVersion 学生身上的培养方案版本（student.policy_version）
     * @param grade         学生年级（student.grade）
     * @param major         学生专业（student.major）
     */
    public static PolicyRequirements match(List<GraduationPolicy> policies,
                                           String policyVersion, String grade, String major) {
        if (policyVersion == null || policyVersion.isBlank()) {
            throw new PolicyNotConfiguredException(
                    "学生未绑定培养方案版本（policy_version 为空），无法匹配毕业要求");
        }
        if (policies == null || policies.isEmpty()) {
            throw new PolicyNotConfiguredException("培养方案规则表为空，未配置任何政策");
        }

        // 同一 categoryCode 可能同时命中"通用(ALL)"与"精确(年级/专业)"，按具体程度择优
        Map<String, GraduationPolicy> chosen = new TreeMap<>();
        for (GraduationPolicy p : policies) {
            if (p == null || p.getCategoryCode() == null) {
                continue;
            }
            // 规则 3：版本不同直接跳过，不参与比较
            if (!Objects.equals(policyVersion, p.getPolicyVersion())) {
                continue;
            }
            if (!scopeMatches(p.getGrade(), grade) || !scopeMatches(p.getMajor(), major)) {
                continue;
            }
            GraduationPolicy current = chosen.get(p.getCategoryCode());
            if (current == null || specificity(p) > specificity(current)) {
                chosen.put(p.getCategoryCode(), p);
            }
        }

        if (chosen.isEmpty()) {
            throw new PolicyNotConfiguredException(
                    "未配置培养方案：policyVersion=" + policyVersion
                            + ", grade=" + grade + ", major=" + major);
        }

        Map<String, Integer> required = new TreeMap<>();
        for (Map.Entry<String, GraduationPolicy> e : chosen.entrySet()) {
            Integer credits = e.getValue().getRequiredCredits();
            if (credits == null) {
                throw new PolicyNotConfiguredException(
                        "培养方案缺少要求学分：policyVersion=" + policyVersion
                                + ", category=" + e.getKey());
            }
            required.put(e.getKey(), credits);
        }
        return new PolicyRequirements(policyVersion, required);
    }

    private static boolean scopeMatches(String policyScope, String actual) {
        return ALL.equals(policyScope) || Objects.equals(policyScope, actual);
    }

    /** 具体程度：精确匹配年级 +2，精确匹配专业 +2；'ALL' 不加分 */
    private static int specificity(GraduationPolicy p) {
        int score = 0;
        if (!ALL.equals(p.getGrade())) {
            score += 2;
        }
        if (!ALL.equals(p.getMajor())) {
            score += 2;
        }
        return score;
    }
}
