package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.domain.entity.Selection;
import com.luohaoyu.course.domain.entity.StudentCreditProgress;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 学分口径计算器（M1，纯函数，无 DB / Redis / Spring 依赖）。
 *
 * 存在的理由：整个 Agent 改造最容易被做错的就是"学分口径"——把已选当已修、
 * 把挂科算进去、或重修刷分重复累加。所以口径不写在 SQL 或散在工具里，
 * 而是集中在这个可单测的纯函数里，M2 的规则引擎只做数据装载后调它。
 *
 * ★ 口径五条（对应 04-需求文档 B3.2 红线）：
 * 1. 只有 pass_status=1 的记录计入已修；
 * 2. 同一学生同一课程多次通过（重修/免修/刷分）只计一次，按课程学分计；
 * 3. 挂科（pass_status=0）保留记录但不计学分；
 * 4. 免修（record_type=3 且通过）计入对应类别学分；
 * 5. selection 里的"本学期已选"不是已修——本类用独立方法统计它，
 *    两个结果永不合并（否则回答"你差几分"会把正在上的课算成已修）。
 */
public final class CreditProgressCalculator {

    /** 课程类别表中查不到时使用的桶：不静默丢分，也不阻断汇总 */
    public static final String UNKNOWN_CATEGORY = "UNKNOWN";

    private CreditProgressCalculator() {
    }

    /**
     * 汇总已修学分（仅处理历史成绩记录，绝不传入 selection）。
     *
     * @param records             同一学生的已修记录（任意顺序）
     * @param categoryByCourseId  课程 → 类别码；缺类别归入 UNKNOWN
     */
    public static CreditSummary summarize(List<StudentCreditProgress> records,
                                          Map<Long, String> categoryByCourseId) {
        if (records == null || records.isEmpty()) {
            return new CreditSummary(0, 0, Map.of(), List.of());
        }

        // 第一步：按 (student, course) 去重，只留通过记录里"最早学期"那一条
        Map<Long, StudentCreditProgress> passedByCourse = new HashMap<>();
        for (StudentCreditProgress r : records) {
            if (r == null || r.getCourseId() == null) {
                continue;
            }
            // 口径 1 + 3：挂科/未通过直接跳过（记录仍保留在 DB，但不计学分）
            if (r.getPassStatus() == null || r.getPassStatus() != 1) {
                continue;
            }
            StudentCreditProgress current = passedByCourse.get(r.getCourseId());
            if (current == null || isEarlier(r, current)) {
                passedByCourse.put(r.getCourseId(), r);
            }
        }

        if (passedByCourse.isEmpty()) {
            return new CreditSummary(0, 0, Map.of(), List.of());
        }

        // 第二步：按类别汇总与按学期汇总（TreeMap 保证输出顺序与输入顺序无关）
        Map<String, int[]> categoryAgg = new TreeMap<>();
        Map<String, int[]> semesterAgg = new TreeMap<>();
        int earnedTotal = 0;

        for (StudentCreditProgress r : passedByCourse.values()) {
            int credit = r.getCreditEarned() == null ? 0 : r.getCreditEarned();
            String category = categoryByCourseId == null ? null
                    : categoryByCourseId.getOrDefault(r.getCourseId(), UNKNOWN_CATEGORY);
            if (category == null) {
                category = UNKNOWN_CATEGORY;
            }
            int[] cat = categoryAgg.computeIfAbsent(category, k -> new int[2]);
            cat[0] += credit;
            cat[1] += 1;

            String semester = r.getSemester() == null ? "" : r.getSemester();
            int[] sem = semesterAgg.computeIfAbsent(semester, k -> new int[2]);
            sem[0] += credit;
            sem[1] += 1;

            earnedTotal += credit;
        }

        Map<String, CreditSummary.CategoryCredit> byCategory = new TreeMap<>();
        categoryAgg.forEach((code, agg) ->
                byCategory.put(code, new CreditSummary.CategoryCredit(code, agg[0], agg[1])));

        List<CreditSummary.SemesterCredit> bySemester = new java.util.ArrayList<>(semesterAgg.size());
        semesterAgg.forEach((sem, agg) ->
                bySemester.add(new CreditSummary.SemesterCredit(sem, agg[0], agg[1])));

        return new CreditSummary(earnedTotal, passedByCourse.size(),
                java.util.Collections.unmodifiableMap(byCategory),
                java.util.Collections.unmodifiableList(bySemester));
    }

    /**
     * 本学期已选学分（口径 5：与已修严格分开，只认 status=1 的选课记录）。
     *
     * @param activeSelections  该学生的选课记录（status=1 有效，0 已退忽略）
     * @param creditByCourseId  课程 → 学分；查不到按 0 计
     */
    public static SelectedSummary selectedThisTerm(List<Selection> activeSelections,
                                                   Map<Long, Integer> creditByCourseId) {
        if (activeSelections == null || activeSelections.isEmpty()) {
            return new SelectedSummary(0, 0);
        }
        Set<Long> seenCourses = new HashSet<>();
        int credits = 0;
        int count = 0;
        for (Selection s : activeSelections) {
            if (s == null || s.getCourseId() == null) {
                continue;
            }
            if (s.getStatus() == null || s.getStatus() != 1) {
                continue;
            }
            if (!seenCourses.add(s.getCourseId())) {
                continue;
            }
            credits += creditByCourseId == null ? 0 : creditByCourseId.getOrDefault(s.getCourseId(), 0);
            count++;
        }
        return new SelectedSummary(credits, count);
    }

    /** 本学期已选汇总（独立于 CreditSummary，防止"已选混入已修"） */
    public record SelectedSummary(int credits, int courseCount) {
    }

    /** 同一课程多条通过记录时选哪条：学期字符串升序 → recordType 升序，保证可复现 */
    private static boolean isEarlier(StudentCreditProgress candidate, StudentCreditProgress current) {
        String cs = candidate.getSemester() == null ? "" : candidate.getSemester();
        String os = current.getSemester() == null ? "" : current.getSemester();
        int cmp = cs.compareTo(os);
        if (cmp != 0) {
            return cmp < 0;
        }
        int ct = candidate.getRecordType() == null ? Integer.MAX_VALUE : candidate.getRecordType();
        int ot = current.getRecordType() == null ? Integer.MAX_VALUE : current.getRecordType();
        return ct < ot;
    }
}
