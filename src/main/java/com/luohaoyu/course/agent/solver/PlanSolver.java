package com.luohaoyu.course.agent.solver;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 学期方案参考求解器（M3，纯确定性回溯/分支限界，不依赖 Spring 上下文以外的任何东西）。
 *
 * ★ 定位（2026-12-22 与项目主人裁决后修正）：
 *   它不是"唯一方案生产者"，而是【可选参考解/兜底/最优性基准】。
 *   最终方案由上层 LLM 决定（LLM 自己拿候选、拼方案、调 validate_plan 校验迭代）；
 *   本求解器只在"需要可复现基线、判断约束下最多能做到什么、或 LLM 想省事时"被调用。
 *   因此目标函数只覆盖可形式化的目标（缺口/偏好类别/学分/课程数），不尝试表达
 *   "探索性/规范性"这类语义偏好——那是 LLM 的职责。
 *
 * ★ 算法：回溯 + 分支限界
 *   - 状态：已选集合 + 已占时段位图(SlotMask) + 各类别已选学分 + 已用学分
 *   - 硬约束（搜索中剪枝）：总学分 ≤ roomCredits；时段位图不冲突；
 *     严格缺口模式下单类别累计学分 ≤ 该类别剩余缺口；候选互斥由不重复取下标天然保证
 *   - 目标（字典序，逐项比较）：
 *       1) coveredGap 大者优先        —— Σ_cat min(gap_cat, planCredits_cat)
 *       2) preferredCovered 大者优先  —— 偏好类别按偏好顺序降权计覆盖
 *       3) deviation 小者优先         —— |方案学分 - targetCredits|
 *       4) 课程数少者优先
 *       5) 课程 ID 升序字典序小者优先 —— 彻底兜底，保证同输入同输出
 *   - 上界剪枝（可采纳/不误杀）：剩余能新增的覆盖 ≤ 剩余学分额度，且 ≤ Σ_cat min(gap_cat - 已覆盖,
 *     后缀候选中该类别总学分)。若 当前覆盖 + 该上界 < 已找到的最优覆盖 → 不可能更优，剪枝。
 *     只在严格小于时剪：等于仍可能靠 deviation/ID 打破平局，不能剪。
 *   - 预算截断：节点数或耗时任一超限即停止，返回当前最优（仅由可行状态更新，硬约束恒成立），
 *     optimal=false / truncated=true；节点遍历顺序固定（候选顺序固定 + 先纳入后排除），
 *     所以同输入必得同输出（含截断时）。
 *
 * ★ 为什么不在求解器里做"探索性/规范性"：
 *   代码无法定义语义偏好；把模糊需求硬编码成权重等于替 LLM 做决定，自由度被剥夺。
 *   语义选择留给 LLM，代码只保证它给出的方案不违反硬约束（validate_plan）。
 */
@Component
public class PlanSolver {

    private final int nodeBudget;
    private final long timeBudgetMs;

    public PlanSolver(@Value("${agent.solver.node-budget:50000}") int nodeBudget,
                      @Value("${agent.solver.time-budget-ms:200}") long timeBudgetMs) {
        this.nodeBudget = Math.max(1, nodeBudget);
        this.timeBudgetMs = Math.max(1L, timeBudgetMs);
    }

    public SolverOutcome solve(SolverProblem problem) {
        return new Search(problem, nodeBudget, timeBudgetMs).run();
    }

    public int nodeBudget() {
        return nodeBudget;
    }

    public long timeBudgetMs() {
        return timeBudgetMs;
    }

    /** 一次求解的搜索状态（每次 solve 新建，线程安全：无共享可变状态） */
    private static final class Search {

        private final SolverProblem p;
        private final int nodeBudget;
        private final long timeBudgetMs;
        private final long startNanos;

        private final List<CourseOffering> cand;
        private final int n;
        private final List<String> cats;
        private final int catCount;
        private final int[] gaps;
        private final int[] candCat;
        private final int[] prefWeight;
        private final int[] suffixCreditsFlat; // catCount * (n+1)，拍平减少对象分配

        private final int[] usedByCat;
        private final int[] chosenIdx;
        private int chosenLen;
        private int nodes;
        private boolean truncated;
        private boolean aborted;

        private int bestTotal;
        private int bestCovered;
        private int bestPrefCovered;
        private int bestDeviation;
        private int[] bestIdx = new int[0];
        private long[] bestSortedIds = new long[0];

        Search(SolverProblem p, int nodeBudget, long timeBudgetMs) {
            this.p = p;
            this.nodeBudget = nodeBudget;
            this.timeBudgetMs = timeBudgetMs;
            this.startNanos = System.nanoTime();
            this.cand = p.candidates();
            this.n = cand.size();

            this.cats = new ArrayList<>(p.categoryGaps().keySet());
            this.catCount = cats.size();
            Map<String, Integer> catIdx = new HashMap<>();
            for (int c = 0; c < catCount; c++) {
                catIdx.put(cats.get(c), c);
            }
            this.gaps = new int[catCount];
            for (int c = 0; c < catCount; c++) {
                gaps[c] = Math.max(0, p.categoryGaps().getOrDefault(cats.get(c), 0));
            }
            this.prefWeight = new int[catCount];
            int prefSize = p.preferredCategories().size();
            for (int k = 0; k < prefSize; k++) {
                Integer ci = catIdx.get(p.preferredCategories().get(k));
                if (ci != null && prefWeight[ci] == 0) {
                    prefWeight[ci] = prefSize - k;
                }
            }
            this.candCat = new int[n];
            for (int i = 0; i < n; i++) {
                candCat[i] = catIdx.getOrDefault(cand.get(i).categoryCode(), -1);
            }
            this.suffixCreditsFlat = new int[catCount * (n + 1)];
            for (int c = 0; c < catCount; c++) {
                int base = c * (n + 1);
                for (int i = n - 1; i >= 0; i--) {
                    int credit = candCat[i] == c ? cand.get(i).credit() : 0;
                    suffixCreditsFlat[base + i] = suffixCreditsFlat[base + i + 1] + credit;
                }
            }
            this.usedByCat = new int[catCount];
            this.chosenIdx = new int[n];
            this.bestTotal = 0;
            this.bestCovered = 0;
            this.bestPrefCovered = 0;
            this.bestDeviation = p.targetCredits();
        }

        SolverOutcome run() {
            dfs(0, 0, SlotMask.EMPTY, 0, 0);

            List<Long> ids = new ArrayList<>(bestIdx.length);
            Map<String, Integer> byCat = new LinkedHashMap<>();
            for (String cat : cats) {
                byCat.put(cat, 0);
            }
            for (int idx : bestIdx) {
                CourseOffering o = cand.get(idx);
                ids.add(o.courseId());
                int c = candCat[idx];
                if (c >= 0) {
                    byCat.merge(cats.get(c), o.credit(), Integer::sum);
                }
            }
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
            return new SolverOutcome(List.copyOf(ids), bestTotal, byCat, bestCovered,
                    bestPrefCovered, bestDeviation, !truncated, truncated, nodes, elapsedMs);
        }

        private void dfs(int i, int total, SlotMask mask, int covered, int prefCovered) {
            if (aborted) {
                return;
            }
            nodes++;
            if (nodes > nodeBudget) {
                truncated = true;
                aborted = true;
                return;
            }
            if ((nodes & 63) == 0 && (System.nanoTime() - startNanos) / 1_000_000L > timeBudgetMs) {
                truncated = true;
                aborted = true;
                return;
            }

            consider(total, covered, prefCovered);

            if (i >= n || total >= p.roomCredits()) {
                return;
            }
            if (bestCovered > 0 && optimisticUpperBound(i, total, covered) < bestCovered) {
                return; // 分支限界：剩余候选最多只能达到/低于当前最优覆盖，不可能更优
            }

            // 先尝试纳入（按候选优先级顺序，尽早拿到较好可行解，有利于截断时的质量与上界剪枝）
            CourseOffering o = cand.get(i);
            int c = candCat[i];
            int credit = o.credit();
            boolean canTake = total + credit <= p.roomCredits()
                    && !mask.conflicts(o.slotMask())
                    && (!p.strictGap() || (c >= 0 && usedByCat[c] + credit <= gaps[c]));
            if (canTake) {
                int deltaCovered = 0;
                int deltaPref = 0;
                if (c >= 0) {
                    int before = Math.min(gaps[c], usedByCat[c]);
                    int after = Math.min(gaps[c], usedByCat[c] + credit);
                    deltaCovered = after - before;
                    if (prefWeight[c] > 0) {
                        deltaPref = deltaCovered * prefWeight[c];
                    }
                    usedByCat[c] += credit;
                }
                chosenIdx[chosenLen++] = i;
                dfs(i + 1, total + credit, mask.union(o.slotMask()),
                        covered + deltaCovered, prefCovered + deltaPref);
                chosenLen--;
                if (c >= 0) {
                    usedByCat[c] -= credit;
                }
            }
            if (!aborted) {
                dfs(i + 1, total, mask, covered, prefCovered);
            }
        }

        /** 可采纳上界：剩余学分额度 & 各类别剩余缺口 & 后缀候选学分三者取小后求和 */
        private int optimisticUpperBound(int i, int total, int covered) {
            int remainingRoom = p.roomCredits() - total;
            int addable = 0;
            for (int c = 0; c < catCount; c++) {
                int gapLeft = gaps[c] - Math.min(gaps[c], usedByCat[c]);
                if (gapLeft <= 0) {
                    continue;
                }
                int suffix = suffixCreditsFlat[c * (n + 1) + i];
                addable += Math.min(gapLeft, suffix);
            }
            return covered + Math.min(remainingRoom, addable);
        }

        private void consider(int total, int covered, int prefCovered) {
            int deviation = Math.abs(total - p.targetCredits());
            int count = chosenLen;
            boolean better = false;
            boolean tie = false;
            if (covered != bestCovered) {
                better = covered > bestCovered;
            } else if (prefCovered != bestPrefCovered) {
                better = prefCovered > bestPrefCovered;
            } else if (deviation != bestDeviation) {
                better = deviation < bestDeviation;
            } else if (count != bestIdx.length) {
                better = count < bestIdx.length;
            } else if (count > 0) {
                tie = true;
            }
            if (!better && !tie) {
                return;
            }
            long[] sorted = sortedIds();
            if (tie && compareLex(sorted, bestSortedIds) >= 0) {
                return;
            }
            bestTotal = total;
            bestCovered = covered;
            bestPrefCovered = prefCovered;
            bestDeviation = deviation;
            bestIdx = Arrays.copyOf(chosenIdx, count);
            bestSortedIds = sorted;
        }

        private long[] sortedIds() {
            long[] ids = new long[chosenLen];
            for (int k = 0; k < chosenLen; k++) {
                ids[k] = cand.get(chosenIdx[k]).courseId();
            }
            Arrays.sort(ids);
            return ids;
        }

        private static int compareLex(long[] a, long[] b) {
            int len = Math.min(a.length, b.length);
            for (int i = 0; i < len; i++) {
                int cmp = Long.compare(a[i], b[i]);
                if (cmp != 0) {
                    return cmp;
                }
            }
            return Integer.compare(a.length, b.length);
        }
    }
}
