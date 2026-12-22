package com.luohaoyu.course.agent.solver;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 求解器单测（M3）：
 * - 小规模穷举对照验证最优性（目标字典序与搜索完全一致）
 * - 硬约束恒成立属性测试
 * - 确定性（同输入重复运行一致）
 * - 严格缺口模式、空候选、部分可行、预算截断（optimal=false 但仍可行且确定）
 */
class PlanSolverTest {

    private static CourseOffering course(long id, int credit, String cat, TimeSlot... slots) {
        List<TimeSlot> list = List.of(slots);
        return new CourseOffering(id, "C" + id, "课程" + id, "教师", cat, cat,
                credit, 100, 1, null, null, list, 10, SlotMask.from(list));
    }

    private static Map<String, Integer> gaps(Object... pairs) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], (Integer) pairs[i + 1]);
        }
        return m;
    }

    // ---------- 穷举对照 ----------

    private record Brute(long total, int covered, int prefCovered, int deviation, long[] ids) {
    }

    private static Map<String, Integer> prefWeights(SolverProblem p) {
        Map<String, Integer> m = new HashMap<>();
        int size = p.preferredCategories().size();
        for (int k = 0; k < size; k++) {
            m.putIfAbsent(p.preferredCategories().get(k), size - k);
        }
        return m;
    }

    private static Brute bruteForce(SolverProblem p) {
        int n = p.candidates().size();
        Map<String, Integer> pw = prefWeights(p);
        Brute best = null;
        for (int mask = 0; mask < (1 << n); mask++) {
            int total = 0;
            SlotMask occupied = SlotMask.EMPTY;
            Map<String, Integer> byCat = new HashMap<>();
            List<CourseOffering> chosen = new ArrayList<>();
            boolean ok = true;
            for (int i = 0; i < n && ok; i++) {
                if ((mask & (1 << i)) == 0) {
                    continue;
                }
                CourseOffering o = p.candidates().get(i);
                if (total + o.credit() > p.roomCredits()) {
                    ok = false;
                    break;
                }
                if (occupied.conflicts(o.slotMask())) {
                    ok = false;
                    break;
                }
                total += o.credit();
                occupied = occupied.union(o.slotMask());
                byCat.merge(o.categoryCode(), o.credit(), Integer::sum);
                chosen.add(o);
            }
            if (!ok) {
                continue;
            }
            if (p.strictGap()) {
                for (Map.Entry<String, Integer> e : byCat.entrySet()) {
                    if (e.getValue() > p.categoryGaps().getOrDefault(e.getKey(), 0)) {
                        ok = false;
                        break;
                    }
                }
            }
            if (!ok) {
                continue;
            }
            int covered = 0;
            int prefCovered = 0;
            for (Map.Entry<String, Integer> e : p.categoryGaps().entrySet()) {
                int cov = Math.min(e.getValue(), byCat.getOrDefault(e.getKey(), 0));
                covered += cov;
                prefCovered += cov * pw.getOrDefault(e.getKey(), 0);
            }
            int deviation = Math.abs(total - p.targetCredits());
            long[] ids = chosen.stream().mapToLong(CourseOffering::courseId).sorted().toArray();
            Brute cand = new Brute(total, covered, prefCovered, deviation, ids);
            if (best == null || better(cand, best)) {
                best = cand;
            }
        }
        return best;
    }

    private static boolean better(Brute a, Brute b) {
        if (a.covered != b.covered) {
            return a.covered > b.covered;
        }
        if (a.prefCovered != b.prefCovered) {
            return a.prefCovered > b.prefCovered;
        }
        if (a.deviation != b.deviation) {
            return a.deviation < b.deviation;
        }
        if (a.ids.length != b.ids.length) {
            return a.ids.length < b.ids.length;
        }
        for (int i = 0; i < a.ids.length; i++) {
            if (a.ids[i] != b.ids[i]) {
                return a.ids[i] < b.ids[i];
            }
        }
        return false;
    }

    @Test
    @DisplayName("穷举对照：小规模随机实例上求解结果与暴力枚举一致（含严格/宽松与偏好权重）")
    void matchesBruteForceOnSmallRandomProblems() {
        for (int seed = 1; seed <= 20; seed++) {
            Random rnd = new Random(20261222L + seed);
            List<CourseOffering> cand = new ArrayList<>();
            for (int i = 1; i <= 7; i++) {
                String cat = rnd.nextBoolean() ? "A" : "B";
                int credit = 1 + rnd.nextInt(3);
                int day = 1 + rnd.nextInt(3);
                int start = 1 + rnd.nextInt(8);
                int end = Math.min(12, start + rnd.nextInt(2));
                cand.add(course(i, credit, cat, new TimeSlot(day, start, end)));
            }
            Map<String, Integer> g = new LinkedHashMap<>();
            g.put("A", 2 + rnd.nextInt(5));
            g.put("B", 1 + rnd.nextInt(4));
            int room = 5 + rnd.nextInt(6);
            int target = 4 + rnd.nextInt(7);
            boolean strict = rnd.nextBoolean();
            List<String> pref = seed % 3 == 0 ? List.of("B", "A")
                    : (seed % 3 == 1 ? List.of("A") : List.of());
            SolverProblem p = new SolverProblem(room, g, pref, cand, target, strict);

            SolverOutcome out = new PlanSolver(500_000, 5_000).solve(p);
            Brute brute = bruteForce(p);

            long[] gotIds = out.courseIds().stream().mapToLong(Long::longValue).sorted().toArray();
            assertTrue(out.optimal(), "seed=" + seed + " 应在预算内完成搜索");
            assertArrayEqualsLongs(brute.ids, gotIds, "seed=" + seed + " 课程集合不一致");
            assertEquals(brute.total, out.totalCredits(), "seed=" + seed + " 总学分不一致");
            assertEquals(brute.covered, out.coveredGap(), "seed=" + seed + " 缺口覆盖不一致");
            assertEquals(brute.prefCovered, out.preferredCovered(), "seed=" + seed + " 偏好覆盖不一致");
            assertEquals(brute.deviation, out.deviation(), "seed=" + seed + " 偏差不一致");
        }
    }

    @Test
    @DisplayName("属性测试：随机实例上硬约束恒成立（学分上限/时段不冲突/严格缺口/无重复）")
    void hardConstraintsAlwaysHold() {
        for (int seed = 1; seed <= 25; seed++) {
            Random rnd = new Random(7L + seed);
            List<CourseOffering> cand = new ArrayList<>();
            for (int i = 1; i <= 9; i++) {
                String cat = rnd.nextBoolean() ? "A" : "B";
                int credit = 1 + rnd.nextInt(3);
                int day = 1 + rnd.nextInt(4);
                int start = 1 + rnd.nextInt(8);
                cand.add(course(i, credit, cat, new TimeSlot(day, start, Math.min(12, start + 1))));
            }
            Map<String, Integer> g = new LinkedHashMap<>();
            g.put("A", 1 + rnd.nextInt(6));
            g.put("B", 1 + rnd.nextInt(5));
            int room = 3 + rnd.nextInt(7);
            boolean strict = rnd.nextBoolean();
            SolverProblem p = new SolverProblem(room, g, List.of(), cand, 6, strict);

            SolverOutcome out = new PlanSolver(200_000, 5_000).solve(p);
            SlotMask combined = SlotMask.EMPTY;
            Map<String, Integer> byCat = new HashMap<>();
            int total = 0;
            List<Long> seen = new ArrayList<>();
            for (Long id : out.courseIds()) {
                CourseOffering o = cand.stream().filter(c -> c.courseId() == id).findFirst().orElseThrow();
                assertFalse(seen.contains(id), "不允许重复课程");
                seen.add(id);
                assertFalse(combined.conflicts(o.slotMask()), "选中的课程不允许时段冲突");
                combined = combined.union(o.slotMask());
                total += o.credit();
                byCat.merge(o.categoryCode(), o.credit(), Integer::sum);
            }
            assertTrue(total <= room, "总学分不得超过剩余额度");
            assertEquals(total, out.totalCredits());
            if (strict) {
                for (Map.Entry<String, Integer> e : byCat.entrySet()) {
                    assertTrue(e.getValue() <= g.get(e.getKey()), "严格模式单类别不得超过缺口");
                }
            }
        }
    }

    @Test
    @DisplayName("确定性：同输入重复运行结果与节点数一致")
    void deterministicOnSameInput() {
        List<CourseOffering> cand = List.of(
                course(1, 2, "A", new TimeSlot(1, 1, 2)),
                course(2, 2, "A", new TimeSlot(1, 2, 3)),
                course(3, 3, "B", new TimeSlot(2, 1, 3)),
                course(4, 1, "B", new TimeSlot(2, 4, 4)),
                course(5, 2, "B", new TimeSlot(3, 1, 2)));
        SolverProblem p = new SolverProblem(6, gaps("A", 3, "B", 4), List.of("B"), cand, 5, true);
        PlanSolver solver = new PlanSolver(50_000, 5_000);
        SolverOutcome a = solver.solve(p);
        SolverOutcome b = solver.solve(p);
        assertEquals(a.courseIds(), b.courseIds());
        assertEquals(a.totalCredits(), b.totalCredits());
        assertEquals(a.nodesVisited(), b.nodesVisited());
        assertEquals(a.optimal(), b.optimal());
    }

    @Test
    @DisplayName("严格缺口：单类别方案学分不得超过剩余缺口；宽松模式允许")
    void strictGapBlocksFinance() {
        List<CourseOffering> cand = List.of(course(1, 3, "A", new TimeSlot(1, 1, 2)));
        SolverProblem strict = new SolverProblem(10, gaps("A", 2), List.of(), cand, 3, true);
        SolverOutcome s = new PlanSolver(10_000, 1_000).solve(strict);
        assertTrue(s.courseIds().isEmpty(), "严格模式下 3 学分课程不能塞进 2 学分缺口");
        assertEquals(0, s.totalCredits());

        SolverProblem loose = new SolverProblem(10, gaps("A", 2), List.of(), cand, 3, false);
        SolverOutcome l = new PlanSolver(10_000, 1_000).solve(loose);
        assertEquals(List.of(1L), l.courseIds());
        assertEquals(3, l.totalCredits());
        assertEquals(2, l.coveredGap(), "覆盖缺口只按 min(gap, credits) 计");
    }

    @Test
    @DisplayName("空候选：返回空方案、optimal=true、deviation=目标")
    void emptyCandidates() {
        SolverProblem p = new SolverProblem(6, gaps("A", 4), List.of(), List.of(), 6, true);
        SolverOutcome out = new PlanSolver(10_000, 1_000).solve(p);
        assertTrue(out.courseIds().isEmpty());
        assertEquals(0, out.totalCredits());
        assertEquals(6, out.deviation());
        assertTrue(out.optimal());
        assertFalse(out.truncated());
        assertEquals(1, out.nodesVisited());
    }

    @Test
    @DisplayName("部分可行：候选学分不足以达到目标时返回最优近似解")
    void partialFeasible() {
        List<CourseOffering> cand = List.of(
                course(1, 2, "A", new TimeSlot(1, 1, 2)),
                course(2, 2, "A", new TimeSlot(2, 1, 2)));
        SolverProblem p = new SolverProblem(3, gaps("A", 10), List.of(), cand, 3, true);
        SolverOutcome out = new PlanSolver(10_000, 1_000).solve(p);
        assertEquals(1, out.courseIds().size());
        assertEquals(2, out.totalCredits());
        assertEquals(2, out.coveredGap());
        assertEquals(1, out.deviation());
        assertTrue(out.optimal());
    }

    @Test
    @DisplayName("预算截断：节点超限返回可行近似解并标 optimal=false/truncated=true，且重复调用一致")
    void nodeBudgetTruncation() {
        List<CourseOffering> cand = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            int period = 1 + (i % 12);
            cand.add(course(i, 1, "A", new TimeSlot(1 + (i % 6), period, period)));
        }
        SolverProblem p = new SolverProblem(6, gaps("A", 12), List.of(), cand, 6, false);
        PlanSolver tiny = new PlanSolver(5, 5_000);
        SolverOutcome a = tiny.solve(p);
        SolverOutcome b = tiny.solve(p);

        assertTrue(a.truncated(), "节点预算 5 必然截断");
        assertFalse(a.optimal(), "截断时 optimal 必须为 false");
        assertTrue(a.nodesVisited() <= 6, "超过预算即停，最多多计当前节点");
        assertTrue(a.totalCredits() <= 6);
        assertTrue(a.courseIds().stream().distinct().count() == a.courseIds().size());
        assertEquals(a.courseIds(), b.courseIds(), "截断结果也必须确定性");
        assertEquals(a.totalCredits(), b.totalCredits());
    }

    private static void assertArrayEqualsLongs(long[] expected, long[] actual, String msg) {
        assertEquals(Arrays.toString(expected), Arrays.toString(actual), msg);
    }
}
