package com.luohaoyu.course.service;

import com.luohaoyu.course.mapper.AdminMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * 压测数据生成（Stage 1）+ M1 数据底座扩展（课程类别 / 已修记录 / 培养方案）。
 *
 * 三个刻意的设计决策（面试可讲）：
 * 1. 【固定随机种子】时段/学分可复现——v1 和 v4 压测用的是同一份数据分布，
 *    对照组之间差异才只来自技术改造，而不是"这次随机出的课更热门"。
 * 2. 【ID 用连续小整数 1..N】而不是业务路径的雪花 ID：
 *    curl 验证、JMeter CSV、redis-cli 抽查都能肉眼写死 courseId=1，
 *    确定性测试数据是压测可信度的地基。
 * 3. 【幂等策略选"先清空再生成"而不是"已存在则跳过"】：
 *    压测要求每轮初始状态完全一致（selected_count=0、selection 表空），
 *    "跳过"会残留上一轮选课记录，v1 的超卖计数（SQL 查 selection 表）直接失真。
 *
 * 实现用 JdbcTemplate 批量插入而非逐条 mapper.insert：
 * 5000 次单条 INSERT 走 5000 个网络往返，配合 JDBC URL 里的
 * rewriteBatchedStatements=true，batchUpdate 被 MySQL 合并成真·多值 INSERT，
 * 整个 gen 在秒级完成（这也是一次对"为什么连接串要加这个参数"的实证）。
 *
 * M1 扩展的边界（不破坏原有 5000×50 压测基线）：
 * - 原 student/course/schedule 的随机调用顺序与次数一个字没动（同一 SEED 下
 *   生成结果与 M0 完全一致）；新数据用独立的 Random 流（SEED+11 / SEED+23），
 *   所以已修/已选数据不会扰动压测分布。
 * - 新表在事务最前清空（DELETE 可回滚，理由同 AdminMapper 注释）。
 * - "当前学期已选"默认不生成（withSelection=false），保护 M0 压测起点
 *   （selection 空、selected_count=0）；需要演示"已选≠已修"时显式传 true。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataGenService {

    private static final int STUDENT_COUNT = 5000;
    private static final int COURSE_COUNT = 50;
    private static final int COURSE_CAPACITY = 100;
    private static final long SEED = 20260926L;

    private static final String[] GRADES = {"2022", "2023", "2024", "2025"};
    private static final String[] MAJORS = {"电子信息工程", "计算机", "自动化", "数学", "英语"};

    // ---------- M1 数据底座常量 ----------

    /** 每个学生的已修记录条数区间（8-12 条，5000 学生约 5 万行） */
    private static final int PROGRESS_MIN = 8;
    private static final int PROGRESS_MAX = 12;

    /** 历史学期（已完成、可出成绩）；当前学期（2026-2027-1）不在这里生成成绩 */
    private static final String[] HISTORY_SEMESTERS = {
            "2024-2025-1", "2024-2025-2", "2025-2026-1", "2025-2026-2"
    };

    /** Demo 培养方案版本 A：150 = 80 + 30 + 20 + 20；版本 B：160 = 80 + 40 + 20 + 20 */
    private static final String POLICY_VERSION_A = "DEMO-2026A";
    private static final String POLICY_VERSION_B = "DEMO-2026B";
    private static final String SCOPE_ALL = "ALL";
    private static final String DEMO_NOTE = "Demo 规则（非真实学校培养方案），仅用于演示与测试";

    private static final String[] POLICY_CATEGORY_CODES = {
            "TOTAL", "MAJOR_REQUIRED", "MAJOR_ELECTIVE", "GENERAL", "PUBLIC_ELECTIVE"
    };
    /** 与 POLICY_CATEGORY_CODES 一一对应：A 版 150/80/30/20/20，B 版 160/80/40/20/20 */
    private static final int[] REQUIRED_A = {150, 80, 30, 20, 20};
    private static final int[] REQUIRED_B = {160, 80, 40, 20, 20};

    /** 课程类别映射（按 courseId 段划分的 Demo 映射，真实场景由教务导入）：1-20 / 21-35 / 36-45 / 46-50 */
    private static final int MAJOR_REQUIRED_MAX_ID = 20;
    private static final int MAJOR_ELECTIVE_MAX_ID = 35;
    private static final int GENERAL_MAX_ID = 45;

    /**
     * 课程名/教师名：手工精选的静态清单（各 50 条，按 id 一一对应），不用爬虫——
     * 名单必须内容固定 + 可复现（决策 1），爬虫源不稳定且引入新依赖。
     * 注意：本课表把教师从"rnd 随机抽"改成"按下标直取"后，同一 SEED 下
     * 后续学分/时段的随机序列整体变化——无碍，压测只要求【自 v1-baseline
     * tag 起冻结生成器代码】，所有对照组跑同一份冻结分布。
     */
    private static final String[] COURSE_NAMES = {
            "信号与系统", "模拟电子技术", "数字电路逻辑设计", "电磁场与电磁波", "数字信号处理",
            "通信原理", "微机原理与接口技术", "嵌入式系统设计", "传感器原理与应用", "高频电子线路",
            "数据结构与算法", "计算机组成原理", "操作系统", "计算机网络", "数据库系统原理",
            "编译原理", "Java程序设计", "Python数据分析", "人工智能导论", "机器学习",
            "分布式系统", "软件工程", "计算机图形学", "信息安全概论", "高等数学（上）",
            "高等数学（下）", "线性代数", "概率论与数理统计", "离散数学", "复变函数与积分变换",
            "数学建模", "大学英语（三）", "大学英语（四）", "英语视听说", "英语写作",
            "综合英语", "教育心理学", "现代教育技术", "创新创业基础", "大学物理",
            "物理实验", "电子线路实验", "FPGA设计与应用", "单片机原理及应用", "图像处理与计算机视觉",
            "自然语言处理", "云计算与虚拟化", "大数据技术基础", "物联网通信技术", "数字逻辑设计实验"
    };

    private static final String[] TEACHER_NAMES = {
            "陈志强", "刘雨欣", "王建国", "李慧敏", "张宏伟",
            "赵静", "周立群", "吴晓东", "徐若兰", "孙德彪",
            "胡海涛", "朱明辉", "高雅琴", "林国栋", "何秀英",
            "郭永年", "马文倩", "罗志勇", "梁思远", "宋佳怡",
            "唐鹏程", "许晴岚", "韩立文", "冯玉柱", "邓春霞",
            "曹锦程", "彭飞", "曾宪明", "肖正平", "田佳禾",
            "董雪", "袁斌", "潘越", "蒋大伟", "钟秀荣",
            "戴文远", "John Smith", "Mary Johnson", "James Miller", "Sarah Cooper",
            "David Wilson", "范晓娟", "方蕙", "石亮", "龚霞",
            "白慧", "崔浩", "雷冬梅", "侯敏", "贺东"
    };

    private final AdminMapper adminMapper;

    private final JdbcTemplate jdbcTemplate;

    /** 兼容旧调用：不生成当前学期已选（压测基线口径） */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> regenerate() {
        return regenerate(false);
    }

    /**
     * @param withSelection true 时额外生成一批"当前学期已选"（用于演示已选≠已修）。
     *                      默认 false，避免污染压测起点（selection 空、selected_count=0）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> regenerate(boolean withSelection) {
        long start = System.currentTimeMillis();

        // 先清新表再清旧表：新表残留会让"两次 gen-data 结果一致"失真
        adminMapper.clearCreditProgress();
        adminMapper.clearCourseCategory();
        adminMapper.clearGraduationPolicy();
        adminMapper.clearAgentAuditLog();

        adminMapper.clearSelection();
        adminMapper.clearCourseSchedule();
        adminMapper.clearCourse();
        adminMapper.clearStudent();

        Random rnd = new Random(SEED);

        // ---------- 1. 学生（新增 policy_version：按年级分版本，A/B 两版） ----------
        List<Object[]> students = new ArrayList<>(STUDENT_COUNT);
        int studentsA = 0;
        int studentsB = 0;
        for (int i = 1; i <= STUDENT_COUNT; i++) {
            String grade = GRADES[rnd.nextInt(GRADES.length)];
            String major = MAJORS[rnd.nextInt(MAJORS.length)];
            String policyVersion = policyVersionOf(grade);
            if (POLICY_VERSION_A.equals(policyVersion)) {
                studentsA++;
            } else {
                studentsB++;
            }
            students.add(new Object[]{
                    (long) i,
                    String.format("S%05d", i),
                    "学生" + i,
                    grade,
                    major,
                    30,
                    policyVersion
            });
        }
        int nStudent = jdbcTemplate.batchUpdate(
                "INSERT INTO student (id, student_no, name, grade, major, max_credit, policy_version) VALUES (?,?,?,?,?,?,?)",
                students).length;

        // ---------- 2. 课程（随机序列保持与 M0 完全一致） ----------
        // ★ M3 语义信息（description/tags）只由下标 + 课程名确定性推导，**不调用 rnd**，
        //   保证压测数据分布与 M0–M2 完全一致（冻结生成器的纪律）；标签只是给 LLM 的语义线索，
        //   可能宽泛或不准确，最终"探索性/规范性"判断仍由 LLM 结合对话完成，代码不定义这层语义。
        List<Object[]> courses = new ArrayList<>(COURSE_COUNT);
        Map<Long, Integer> creditByCourse = new HashMap<>(COURSE_COUNT);
        for (int i = 1; i <= COURSE_COUNT; i++) {
            int credit = 1 + rnd.nextInt(4);          // 学分 1-4
            creditByCourse.put((long) i, credit);
            String name = COURSE_NAMES[i - 1];
            String teacher = TEACHER_NAMES[i - 1];
            String categoryCode = courseCategoryOf(i);
            String categoryName = categoryNameOf(categoryCode);
            String tags = tagsOf(name);
            String description = descriptionOf(name, credit, categoryName, teacher, tags);
            courses.add(new Object[]{
                    (long) i,
                    String.format("C%03d", i),
                    name,
                    teacher,
                    credit,
                    COURSE_CAPACITY,
                    0,                            // selected_count 归零，与 Redis 预热后的起点一致
                    1,                            // status 开放
                    description,
                    tags
            });
        }
        int nCourse = jdbcTemplate.batchUpdate(
                "INSERT INTO course (id, course_code, name, teacher, credit, capacity, selected_count, status, description, tags) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?)",
                courses).length;

        // ---------- 3. 课程时段（同时留存内存副本供"已选"生成做冲突检查） ----------
        // 每门课 1-2 个时段，时段 = 周几 + 起止节次（1-2 节连排），同一课内允许重叠，冲突语义按"点位集合"处理
        List<Object[]> schedules = new ArrayList<>();
        Map<Long, List<int[]>> slotsByCourse = new HashMap<>(COURSE_COUNT);
        long scheduleId = 1;
        for (int c = 1; c <= COURSE_COUNT; c++) {
            int slotCount = 1 + rnd.nextInt(2);
            List<int[]> courseSlots = new ArrayList<>(slotCount);
            for (int s = 0; s < slotCount; s++) {
                int day = 1 + rnd.nextInt(7);
                int startP = 1 + rnd.nextInt(12);
                int endP = Math.min(12, startP + 1 + rnd.nextInt(2));   // 1-2 节
                schedules.add(new Object[]{scheduleId++, (long) c, day, startP, endP});
                courseSlots.add(new int[]{day, startP, endP});
            }
            slotsByCourse.put((long) c, courseSlots);
        }
        int nSchedule = jdbcTemplate.batchUpdate(
                "INSERT INTO course_schedule (id, course_id, day_of_week, start_period, end_period) VALUES (?,?,?,?,?)",
                schedules).length;

        // ---------- 4. M1：课程类别 ----------
        List<Object[]> categoryRows = new ArrayList<>(COURSE_COUNT);
        for (int i = 1; i <= COURSE_COUNT; i++) {
            String code = courseCategoryOf(i);
            categoryRows.add(new Object[]{(long) i, code, categoryNameOf(code)});
        }
        int nCategory = jdbcTemplate.batchUpdate(
                "INSERT INTO course_category (course_id, category_code, category_name) VALUES (?,?,?)",
                categoryRows).length;

        // ---------- 5. M1：两套 Demo 培养方案（版本隔离有数据可验） ----------
        List<Object[]> policyRows = new ArrayList<>(POLICY_CATEGORY_CODES.length * 2);
        long policyId = 1;
        for (int i = 0; i < POLICY_CATEGORY_CODES.length; i++) {
            policyRows.add(new Object[]{policyId++, POLICY_VERSION_A, SCOPE_ALL, SCOPE_ALL,
                    POLICY_CATEGORY_CODES[i], REQUIRED_A[i], DEMO_NOTE});
        }
        for (int i = 0; i < POLICY_CATEGORY_CODES.length; i++) {
            policyRows.add(new Object[]{policyId++, POLICY_VERSION_B, SCOPE_ALL, SCOPE_ALL,
                    POLICY_CATEGORY_CODES[i], REQUIRED_B[i], DEMO_NOTE});
        }
        int nPolicy = jdbcTemplate.batchUpdate(
                "INSERT INTO graduation_policy (id, policy_version, grade, major, category_code, required_credits, source_note) "
                        + "VALUES (?,?,?,?,?,?,?)",
                policyRows).length;

        // ---------- 6. M1：已修记录（通过/挂科/重修/免修/刷分，固定种子可复现） ----------
        ProgressGenResult progress = buildProgressRows(creditByCourse);
        int nProgress = batchInsert(
                "INSERT INTO student_credit_progress (id, student_id, course_id, semester, score, pass_status, credit_earned, record_type) "
                        + "VALUES (?,?,?,?,?,?,?,?)",
                progress.rows(), 2000);

        // ---------- 7. 可选：当前学期已选（默认不生成，保护压测起点） ----------
        int nSelection = 0;
        int selectionStudents = 0;
        if (withSelection) {
            SelectionGenResult sel = buildSelectionRows(slotsByCourse, creditByCourse);
            nSelection = batchInsert(
                    "INSERT INTO selection (id, student_id, course_id, status) VALUES (?,?,?,?)",
                    sel.rows(), 1000);
            for (Map.Entry<Long, Integer> e : sel.countByCourse().entrySet()) {
                jdbcTemplate.update("UPDATE course SET selected_count = ? WHERE id = ?", e.getValue(), e.getKey());
            }
            selectionStudents = sel.studentCount();
        }

        long cost = System.currentTimeMillis() - start;
        log.info("gen-data done: students={}, courses={}, schedules={}, categories={}, policies={}, progress={}, selections={}, cost={}ms",
                nStudent, nCourse, nSchedule, nCategory, nPolicy, nProgress, nSelection, cost);

        Map<String, Object> versionCounts = new LinkedHashMap<>();
        versionCounts.put(POLICY_VERSION_A, studentsA);
        versionCounts.put(POLICY_VERSION_B, studentsB);

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("passedRows", progress.passRows());
        breakdown.put("failedRows", progress.failRows());
        breakdown.put("exemptRows", progress.exemptRows());
        breakdown.put("retakePassedRows", progress.retakePassed());
        breakdown.put("regradeRetakePairs", progress.regradePairs());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("students", nStudent);
        summary.put("courses", nCourse);
        summary.put("schedules", nSchedule);
        summary.put("capacityPerCourse", COURSE_CAPACITY);
        summary.put("idRange", "student:1-" + STUDENT_COUNT + ", course:1-" + COURSE_COUNT);
        // M1 新增
        summary.put("courseCategories", nCategory);
        summary.put("policies", nPolicy);
        summary.put("policyVersions", versionCounts);
        summary.put("creditProgressRows", nProgress);
        summary.put("progressBreakdown", breakdown);
        summary.put("withSelection", withSelection);
        summary.put("selections", nSelection);
        summary.put("selectionStudents", selectionStudents);
        summary.put("costMs", cost);
        return summary;
    }

    // ==================== M1 生成辅助 ====================

    /**
     * 生成已修记录（独立随机流 SEED+11，不扰动压测数据）。
     *
     * 样本设计（让学分口径单测/SQL 对账在真实数据上有对应行）：
     * - 免修 6%：record_type=3、通过、score=NULL，应计入；
     * - 挂科 10%：record_type=1、未通过、credit=0；其中约一半在下一学期重修通过
     *   （record_type=2）→ 验证"挂科不计、重修只计一次"；
     * - 刷分重修 4%：同一门课先正常通过、再重修通过（两条 pass 记录）→
     *   验证"同一课程多次通过只计一次"；
     * - 其余正常通过（record_type=1、通过）。
     */
    private ProgressGenResult buildProgressRows(Map<Long, Integer> creditByCourse) {
        Random rnd = new Random(SEED + 11);
        List<Object[]> rows = new ArrayList<>(STUDENT_COUNT * 13);
        long id = 1;
        int passRows = 0;
        int failRows = 0;
        int exemptRows = 0;
        int retakePassed = 0;
        int regradePairs = 0;

        for (int studentId = 1; studentId <= STUDENT_COUNT; studentId++) {
            int k = PROGRESS_MIN + rnd.nextInt(PROGRESS_MAX - PROGRESS_MIN + 1);
            Set<Integer> picked = new LinkedHashSet<>();
            while (picked.size() < k) {
                picked.add(1 + rnd.nextInt(COURSE_COUNT));
            }
            for (int courseId : picked) {
                int credit = creditByCourse.get((long) courseId);
                int roll = rnd.nextInt(100);

                if (roll < 6) {
                    // 免修：通过并计入，无成绩
                    int sem = rnd.nextInt(HISTORY_SEMESTERS.length);
                    rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                            HISTORY_SEMESTERS[sem], null, 1, credit, 3});
                    passRows++;
                    exemptRows++;
                } else if (roll < 16) {
                    // 挂科：保留可见、不计学分；部分学生下学期重修通过
                    int sem = rnd.nextInt(HISTORY_SEMESTERS.length);
                    int score = 30 + rnd.nextInt(30);
                    rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                            HISTORY_SEMESTERS[sem], score, 0, 0, 1});
                    failRows++;
                    if (sem < HISTORY_SEMESTERS.length - 1 && rnd.nextBoolean()) {
                        int retakeScore = 60 + rnd.nextInt(40);
                        rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                                HISTORY_SEMESTERS[sem + 1], retakeScore, 1, credit, 2});
                        passRows++;
                        retakePassed++;
                    }
                } else if (roll < 20) {
                    // 刷分重修：同一门课两次通过（正常 + 重修），验证"多次通过只计一次"
                    int sem = rnd.nextInt(HISTORY_SEMESTERS.length - 1);
                    int firstScore = 60 + rnd.nextInt(15);
                    rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                            HISTORY_SEMESTERS[sem], firstScore, 1, credit, 1});
                    int secondScore = 70 + rnd.nextInt(29);
                    rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                            HISTORY_SEMESTERS[sem + 1], secondScore, 1, credit, 2});
                    passRows += 2;
                    regradePairs++;
                } else {
                    int sem = rnd.nextInt(HISTORY_SEMESTERS.length);
                    int score = 60 + rnd.nextInt(39);
                    rows.add(new Object[]{id++, (long) studentId, (long) courseId,
                            HISTORY_SEMESTERS[sem], score, 1, credit, 1});
                    passRows++;
                }
            }
        }
        return new ProgressGenResult(rows, passRows, failRows, exemptRows, retakePassed, regradePairs);
    }

    /**
     * 生成"当前学期已选"（独立随机流 SEED+23）：
     * 约 30% 学生各选 1-3 门课（不超容量、不超 max_credit=30、不与本人已占时段冲突），
     * 写 selection(status=1) 并同步 course.selected_count（与 warmup 的取数口径一致：
     * 之后需再跑一次 /api/admin/warmup 把余量灌进 Redis）。
     */
    private SelectionGenResult buildSelectionRows(Map<Long, List<int[]>> slotsByCourse,
                                                  Map<Long, Integer> creditByCourse) {
        Random rnd = new Random(SEED + 23);
        List<Object[]> rows = new ArrayList<>();
        Map<Long, Integer> countByCourse = new HashMap<>();
        long id = 1;
        int studentCount = 0;

        for (int studentId = 1; studentId <= STUDENT_COUNT; studentId++) {
            if (rnd.nextInt(100) >= 30) {
                continue;
            }
            int want = 1 + rnd.nextInt(3);
            Set<Integer> tried = new HashSet<>();
            Set<String> occupied = new HashSet<>();
            int credits = 0;
            int picked = 0;
            for (int attempt = 0; attempt < 24 && picked < want; attempt++) {
                int courseId = 1 + rnd.nextInt(COURSE_COUNT);
                if (!tried.add(courseId)) {
                    continue;
                }
                if (countByCourse.getOrDefault((long) courseId, 0) >= COURSE_CAPACITY) {
                    continue;
                }
                int credit = creditByCourse.get((long) courseId);
                if (credits + credit > 30) {          // 不超过 student.max_credit 默认 30
                    continue;
                }
                List<String> newSlots = new ArrayList<>();
                boolean conflict = false;
                List<int[]> slots = slotsByCourse.get((long) courseId);
                if (slots != null) {
                    for (int[] sl : slots) {
                        for (int p = sl[1]; p <= sl[2]; p++) {
                            String key = sl[0] + ":" + p;
                            if (occupied.contains(key)) {
                                conflict = true;
                                break;
                            }
                            newSlots.add(key);
                        }
                        if (conflict) {
                            break;
                        }
                    }
                }
                if (conflict) {
                    continue;
                }
                occupied.addAll(newSlots);
                credits += credit;
                countByCourse.merge((long) courseId, 1, Integer::sum);
                rows.add(new Object[]{id++, (long) studentId, (long) courseId, 1});
                picked++;
            }
            if (picked > 0) {
                studentCount++;
            }
        }
        return new SelectionGenResult(rows, countByCourse, studentCount);
    }

    private static String courseCategoryOf(int courseId) {
        if (courseId <= MAJOR_REQUIRED_MAX_ID) {
            return "MAJOR_REQUIRED";
        }
        if (courseId <= MAJOR_ELECTIVE_MAX_ID) {
            return "MAJOR_ELECTIVE";
        }
        if (courseId <= GENERAL_MAX_ID) {
            return "GENERAL";
        }
        return "PUBLIC_ELECTIVE";
    }

    private static String categoryNameOf(String code) {
        return switch (code) {
            case "MAJOR_REQUIRED" -> "专业必修";
            case "MAJOR_ELECTIVE" -> "专业选修";
            case "GENERAL" -> "通识";
            case "PUBLIC_ELECTIVE" -> "校选";
            default -> code;
        };
    }

    /** 版本 A 给 2022/2023 级，版本 B 给 2024/2025 级——用来演示"改版不追溯" */
    /**
     * 课程标签（M3 语义线索）：按课程名关键词确定性归类，无随机数。
     * ★ 标签只作 LLM 的参考信号，不是判定规则；数据缺失或标签不准时由 LLM 结合简介/对话判断。
     */
    private static String tagsOf(String name) {
        if (name.contains("实验")) {
            return "实验操作,动手实践";
        }
        if (name.contains("设计") || name.contains("建模") || name.contains("写作") || name.contains("创新创业")) {
            return "实践项目,设计思维";
        }
        if (name.contains("前沿") || name.contains("人工智能") || name.contains("机器学习")
                || name.contains("大数据") || name.contains("云计算") || name.contains("物联网")
                || name.contains("嵌入式") || name.contains("信息安全") || name.contains("分布式")
                || name.contains("自然语言处理") || name.contains("图像处理") || name.contains("计算机图形学")) {
            return "前沿技术,探索性";
        }
        if (name.contains("导论") || name.contains("概论") || name.contains("高等数学")
                || name.contains("线性代数") || name.contains("概率论") || name.contains("离散数学")
                || name.contains("复变函数") || name.contains("大学物理") || name.contains("大学英语")
                || name.contains("综合英语") || name.contains("英语视听说")) {
            return "基础理论,体系规范";
        }
        return "专业核心,体系规范";
    }

    private static String descriptionOf(String name, int credit, String categoryName,
                                        String teacher, String tags) {
        return "《" + name + "》是" + categoryName + "课程（" + credit + " 学分），方向标签："
                + tags + "，由" + teacher + "讲授。";
    }

    private static String policyVersionOf(String grade) {
        return ("2022".equals(grade) || "2023".equals(grade)) ? POLICY_VERSION_A : POLICY_VERSION_B;
    }

    /** 分批写入：单批过大时 MySQL 会顶到 max_allowed_packet，也便于日志定位 */
    private int batchInsert(String sql, List<Object[]> rows, int chunkSize) {
        int total = 0;
        for (int from = 0; from < rows.size(); from += chunkSize) {
            List<Object[]> chunk = rows.subList(from, Math.min(from + chunkSize, rows.size()));
            total += jdbcTemplate.batchUpdate(sql, chunk).length;
        }
        return total;
    }

    private record ProgressGenResult(List<Object[]> rows, int passRows, int failRows,
                                     int exemptRows, int retakePassed, int regradePairs) {
    }

    private record SelectionGenResult(List<Object[]> rows, Map<Long, Integer> countByCourse, int studentCount) {
    }
}
