package com.luohaoyu.course.agent.rule;

import com.luohaoyu.course.common.CacheKeys;
import com.luohaoyu.course.domain.entity.Course;
import com.luohaoyu.course.domain.entity.Student;
import com.luohaoyu.course.mapper.AgentQueryMapper;
import com.luohaoyu.course.mapper.CourseMapper;
import com.luohaoyu.course.mapper.SelectionMapper;
import com.luohaoyu.course.mapper.StudentCreditProgressMapper;
import com.luohaoyu.course.mapper.StudentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * EligibilityChecker 单测（M2）：验证判定顺序与只读承诺（绝不写 Redis / 不扣名额）。
 */
@ExtendWith(MockitoExtension.class)
class EligibilityCheckerTest {

    @Mock
    private StudentMapper studentMapper;
    @Mock
    private CourseMapper courseMapper;
    @Mock
    private SelectionMapper selectionMapper;
    @Mock
    private StudentCreditProgressMapper progressMapper;
    @Mock
    private AgentQueryMapper queryMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private EligibilityChecker checker;

    private static final long SID = 3L;
    private static final long CID = 1L;

    @BeforeEach
    void setUp() {
        checker = new EligibilityChecker(studentMapper, courseMapper, selectionMapper,
                progressMapper, queryMapper, redisTemplate);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
    }

    private Course openCourse(int credit) {
        Course c = new Course();
        c.setId(CID);
        c.setCredit(credit);
        c.setCapacity(100);
        c.setStatus(1);
        return c;
    }

    private Student student(int maxCredit) {
        Student s = new Student();
        s.setId(SID);
        s.setMaxCredit(maxCredit);
        return s;
    }

    private void stubBaseAllowed() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(0);
        when(valueOps.get(CacheKeys.courseCap(CID))).thenReturn("48");
        when(selectionMapper.selectCourseSlots(CID)).thenReturn(List.of());
        when(queryMapper.selectOccupiedSlotsWithCourse(SID, CID)).thenReturn(List.of());
        when(studentMapper.selectById(SID)).thenReturn(student(30));
        when(selectionMapper.sumCredits(SID)).thenReturn(6);
    }

    @Test
    @DisplayName("1001：课程不存在或未开放，先于其他校验")
    void courseMissing() {
        when(courseMapper.selectById(CID)).thenReturn(null);
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1001, r.blockCode());
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    @DisplayName("1003：本学期已选 → 重复（不再扣名额/判冲突）")
    void alreadySelected() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(1);
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1003, r.blockCode());
        assertEquals("selected", r.evidence().get("duplicateType"));
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    @DisplayName("1003：已修通过不可重选（2026-12-22 裁决）")
    void alreadyPassed() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(2);
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1003, r.blockCode());
        assertEquals("passed", r.evidence().get("duplicateType"));
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    @DisplayName("1007：名额 key 不存在（未预热）")
    void notWarmedUp() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(0);
        when(valueOps.get(CacheKeys.courseCap(CID))).thenReturn(null);
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1007, r.blockCode());
        verify(valueOps).get(CacheKeys.courseCap(CID));
        verifyNoMoreInteractions(valueOps);
    }

    @Test
    @DisplayName("1002：名额为 0 → 已满")
    void courseFull() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(0);
        when(valueOps.get(CacheKeys.courseCap(CID))).thenReturn("0");
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1002, r.blockCode());
        assertEquals(0, r.evidence().get("remaining"));
    }

    @Test
    @DisplayName("1004：与已选课程时段冲突，证据含冲突课程与时段")
    void timeConflict() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(0);
        when(valueOps.get(CacheKeys.courseCap(CID))).thenReturn("10");
        when(selectionMapper.selectCourseSlots(CID)).thenReturn(List.of(
                Map.of("dayOfWeek", 3, "startPeriod", 3, "endPeriod", 4)));
        when(queryMapper.selectOccupiedSlotsWithCourse(SID, CID)).thenReturn(List.of(
                Map.of("courseId", 9L, "courseName", "离散数学",
                        "dayOfWeek", 3, "startPeriod", 4, "endPeriod", 5)));
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1004, r.blockCode());
        assertEquals(List.of("3:4"), r.evidence().get("conflictSlots"));
    }

    @Test
    @DisplayName("1005：当前 29 + 目标 2 > 上限 30 → 学分超限")
    void creditExceeded() {
        when(courseMapper.selectById(CID)).thenReturn(openCourse(2));
        when(queryMapper.countActiveSelection(SID, CID)).thenReturn(0);
        when(queryMapper.countPassedCourse(SID, CID)).thenReturn(0);
        when(valueOps.get(CacheKeys.courseCap(CID))).thenReturn("10");
        when(selectionMapper.selectCourseSlots(CID)).thenReturn(List.of());
        when(queryMapper.selectOccupiedSlotsWithCourse(SID, CID)).thenReturn(List.of());
        when(studentMapper.selectById(SID)).thenReturn(student(30));
        when(selectionMapper.sumCredits(SID)).thenReturn(29);
        EligibilityResult r = checker.check(SID, CID);
        assertFalse(r.eligible());
        assertEquals(1005, r.blockCode());
        assertEquals(29, r.evidence().get("currentCredits"));
        assertEquals(30, r.evidence().get("maxCredits"));
    }

    @Test
    @DisplayName("可入：eligible=true / blockCode=null，且只对 Redis 做一次 GET（零写入）")
    void eligibleAndReadOnly() {
        stubBaseAllowed();
        EligibilityResult r = checker.check(SID, CID);
        assertTrue(r.eligible());
        assertNull(r.blockCode());
        assertNotNull(r.evidence().get("afterSelectRemaining"));
        assertEquals(47, r.evidence().get("afterSelectRemaining"));
        verify(valueOps).get(CacheKeys.courseCap(CID));
        verifyNoMoreInteractions(valueOps);
        // SelectionMapper 只被调用了只读的 selectCourseSlots / sumCredits（本类接口本身无写路径调用）
        verify(selectionMapper).selectCourseSlots(CID);
        verify(selectionMapper).sumCredits(SID);
    }
}
