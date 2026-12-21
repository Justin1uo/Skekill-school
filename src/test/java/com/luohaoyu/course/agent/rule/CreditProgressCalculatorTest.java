package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.domain.entity.Selection;
import com.luohaoyu.course.domain.entity.StudentCreditProgress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 学分口径单测（M1 门禁）：挂科不计 / 重修只计一次 / 免修计入 / 通过计入 / 已选≠已修。
 * 纯内存测试，不依赖 MySQL / Redis。
 */
class CreditProgressCalculatorTest {

    private static final Map<Long, String> CATEGORY = Map.of(
            1L, "MAJOR_REQUIRED",
            2L, "GENERAL",
            3L, "MAJOR_ELECTIVE",
            4L, "PUBLIC_ELECTIVE");

    private static StudentCreditProgress rec(long courseId, String semester,
                                             int passStatus, int creditEarned, int recordType) {
        StudentCreditProgress r = new StudentCreditProgress();
        r.setStudentId(1L);
        r.setCourseId(courseId);
        r.setSemester(semester);
        r.setPassStatus(passStatus);
        r.setCreditEarned(creditEarned);
        r.setRecordType(recordType);
        return r;
    }

    private static Selection sel(long courseId, int status) {
        Selection s = new Selection();
        s.setStudentId(1L);
        s.setCourseId(courseId);
        s.setStatus(status);
        return s;
    }

    @Test
    @DisplayName("空记录：返回全零汇总，不抛异常")
    void emptyRecords() {
        CreditSummary summary = CreditProgressCalculator.summarize(List.of(), CATEGORY);
        assertEquals(0, summary.earnedTotal());
        assertEquals(0, summary.passedCourseCount());
        assertTrue(summary.byCategory().isEmpty());
        assertTrue(summary.bySemester().isEmpty());
    }

    @Test
    @DisplayName("挂科不计：pass_status=0 保留可见但不计入已修")
    void failedNotCounted() {
        List<StudentCreditProgress> records = List.of(
                rec(1, "2024-2025-1", 0, 0, 1),
                rec(2, "2024-2025-1", 0, 0, 1));
        CreditSummary summary = CreditProgressCalculator.summarize(records, CATEGORY);

        assertEquals(0, summary.earnedTotal());
        assertEquals(0, summary.passedCourseCount());
        assertTrue(summary.byCategory().isEmpty());
        assertTrue(summary.bySemester().isEmpty());
    }

    @Test
    @DisplayName("通过计入：按类别与学期分别汇总")
    void passedCountedByCategoryAndSemester() {
        List<StudentCreditProgress> records = List.of(
                rec(1, "2024-2025-1", 1, 3, 1),
                rec(2, "2024-2025-2", 1, 2, 1));
        CreditSummary summary = CreditProgressCalculator.summarize(records, CATEGORY);

        assertEquals(5, summary.earnedTotal());
        assertEquals(2, summary.passedCourseCount());
        assertEquals(3, summary.byCategory().get("MAJOR_REQUIRED").earned());
        assertEquals(1, summary.byCategory().get("MAJOR_REQUIRED").passedCount());
        assertEquals(2, summary.byCategory().get("GENERAL").earned());
        assertEquals(2, summary.bySemester().size());
        assertEquals("2024-2025-1", summary.bySemester().get(0).semester());
        assertEquals(3, summary.bySemester().get(0).earned());
    }

    @Test
    @DisplayName("重修只计一次：挂科 + 下学期重修通过，只认通过那条且不重复")
    void retakeAfterFailCountsOnce() {
        List<StudentCreditProgress> records = List.of(
                rec(1, "2024-2025-1", 0, 0, 1),
                rec(1, "2024-2025-2", 1, 3, 2));
        CreditSummary summary = CreditProgressCalculator.summarize(records, CATEGORY);

        assertEquals(3, summary.earnedTotal());
        assertEquals(1, summary.passedCourseCount());
        assertEquals(3, summary.byCategory().get("MAJOR_REQUIRED").earned());
        // 按学期：只计入通过的那一学期（挂科那条被跳过）
        assertEquals(1, summary.bySemester().size());
        assertEquals("2024-2025-2", summary.bySemester().get(0).semester());
    }

    @Test
    @DisplayName("多次通过只计一次：同课两条通过记录（刷分重修）按最早学期取一条，输入乱序结果一致")
    void multiplePassedCountsOnce() {
        List<StudentCreditProgress> a = List.of(
                rec(1, "2024-2025-1", 1, 3, 1),
                rec(1, "2024-2025-2", 1, 3, 2));
        List<StudentCreditProgress> reversed = new ArrayList<>(a);
        Collections.reverse(reversed);

        CreditSummary s1 = CreditProgressCalculator.summarize(a, CATEGORY);
        CreditSummary s2 = CreditProgressCalculator.summarize(reversed, CATEGORY);

        assertEquals(3, s1.earnedTotal());
        assertEquals(1, s1.passedCourseCount());
        assertEquals(1, s1.bySemester().size());
        assertEquals("2024-2025-1", s1.bySemester().get(0).semester());
        // 确定性：同一批记录换输入顺序，输出必须完全一致（评测复跑依赖）
        assertEquals(s1, s2);
    }

    @Test
    @DisplayName("免修通过计入对应类别")
    void exemptPassCounted() {
        StudentCreditProgress exempt = rec(3, "2024-2025-1", 1, 2, 3);
        exempt.setScore(null);
        CreditSummary summary = CreditProgressCalculator.summarize(List.of(exempt), CATEGORY);

        assertEquals(2, summary.earnedTotal());
        assertEquals(1, summary.passedCourseCount());
        assertEquals(2, summary.byCategory().get("MAJOR_ELECTIVE").earned());
    }

    @Test
    @DisplayName("缺类别映射不丢分：总学分照算，归入 UNKNOWN 桶")
    void unknownCategoryStillCounted() {
        CreditSummary summary = CreditProgressCalculator.summarize(
                List.of(rec(99, "2024-2025-1", 1, 4, 1)), CATEGORY);

        assertEquals(4, summary.earnedTotal());
        assertNotNull(summary.byCategory().get(CreditProgressCalculator.UNKNOWN_CATEGORY));
        assertEquals(4, summary.byCategory().get(CreditProgressCalculator.UNKNOWN_CATEGORY).earned());
    }

    @Test
    @DisplayName("已选≠已修：本学期已选学分单独统计，绝不混入已修；已退课不计")
    void selectedIsNotEarned() {
        // 已修：只通过课程 1（3 学分）
        CreditSummary earned = CreditProgressCalculator.summarize(
                List.of(rec(1, "2024-2025-1", 1, 3, 1)), CATEGORY);
        // 本学期已选：课程 2（在选）两次、课程 3（已退）、课程 4（在选）
        List<Selection> selections = List.of(
                sel(2, 1), sel(3, 0), sel(2, 1), sel(4, 1));
        Map<Long, Integer> creditByCourse = Map.of(1L, 3, 2L, 4, 3L, 2, 4L, 1);

        CreditProgressCalculator.SelectedSummary selected =
                CreditProgressCalculator.selectedThisTerm(selections, creditByCourse);

        assertEquals(5, selected.credits());      // 课程 2（4）+ 课程 4（1），去重且忽略已退
        assertEquals(2, selected.courseCount());
        // 两个口径完全独立：已修仍是 3，不会因为选了课变成 8
        assertEquals(3, earned.earnedTotal());
    }
}
