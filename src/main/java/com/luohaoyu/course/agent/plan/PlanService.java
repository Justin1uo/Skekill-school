package com.luohaoyu.course.agent.plan;

import com.luohaoyu.course.agent.rule.CreditSummary;
import com.luohaoyu.course.agent.solver.CourseOffering;
import com.luohaoyu.course.agent.solver.OccupiedSlot;
import com.luohaoyu.course.agent.solver.PlanChecker;
import com.luohaoyu.course.agent.solver.PlanSolver;
import com.luohaoyu.course.agent.solver.PlanViolation;
import com.luohaoyu.course.agent.solver.SlotMask;
import com.luohaoyu.course.agent.solver.SolverOutcome;
import com.luohaoyu.course.agent.solver.SolverProblem;
import com.luohaoyu.course.agent.solver.TimeSlot;
import com.luohaoyu.course.common.BizException;
import com.luohaoyu.course.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * L2 规划服务（M3，只读）：
 *   - list_candidates     候选供给（硬过滤 + 语义信息；不替 LLM 做选择/推荐结论）
 *   - validate_plan       对任意方案（含 LLM 自拟方案）做全部硬约束校验，收集所有违规项
 *   - plan_semester       确定性参考解/兜底（回溯/分支限界；不含语义偏好，可选使用）
 *   - analyze_drop_impact 退选影响只读推演
 *   - compare_courses     多门课结构化对比事实
 *   - find_alternatives   满课/换课时的替代课候选（同类别、有余量、不冲突、时段接近）
 *
 * ★ 自由与约束的分工（2026-12-22 与项目主人确认）：
 *   - "探索性/规范性/想换轻松一点"这类模糊偏好，代码不做判定、也不硬编码成权重——留给 LLM
 *     结合对话、课程 description/tags 自行选择；本服务的 list_candidates 只保证候选满足硬约束；
 *   - 硬约束（学分上限、时段冲突、余量、已修/已选、重复）必须由代码守门：validate_plan 可被
 *     LLM 反复调用，任何方案都绕不过校验；写操作阶段还会再走 prepare_selection 预检与令牌；
 *   - plan_semester 只是"参考解/兜底/可证明基线"，不是唯一出口——LLM 不采用它完全合法。
 * ★ 本服务不写数据库、不 DECR Redis、不发 MQ；唯一写入发生在 M4 的确认写工具。
 */
@Slf4j
@Service
public class PlanService {

    private static final List<String> CATEGORY_ORDER = PlanCategories.ORDER;

    private final PlanDataLoader loader;
    private final PlanSolver solver;
    private final PlanValidator validator;
    private final boolean strictGap;
    private final int maxCandidates;

    public PlanService(PlanDataLoader loader, PlanSolver solver, PlanValidator validator,
                       @Value("${agent.solver.strict-gap:true}") boolean strictGap,
                       @Value("${agent.solver.max-candidates:50}") int maxCandidates) {
        this.loader = loader;
        this.solver = solver;
        this.validator = validator;
        this.strictGap = strictGap;
        this.maxCandidates = Math.max(1, maxCandidates);
    }

    // ==================== FR-07 候选供给 ====================

    public Map<String, Object> listCandidates(long studentId, String categoryCodeRaw, Integer limitRaw) {
        int limit = limitRaw == null ? 5 : limitRaw;
        if (limit < 1 || limit > 10) {
            throw new BizException(ErrorCode.PARAM_ERROR, "limit 取值范围 1-10");
        }
        String categoryFilter = normalizeCategory(categoryCodeRaw);
        StudentPlanContext ctx = loader.load(studentId);
        int room = ctx.roomCredits();

        Map<String, Integer> excluded = new LinkedHashMap<>();
        List<CourseOffering> eligible = new ArrayList<>();
        for (CourseOffering o : ctx.catalog()) {
            if (!o.open()) {
                continue;
            }
            if (categoryFilter != null && !categoryFilter.equals(o.categoryCode())) {
                continue;
            }
            String reason = candidateRejection(ctx, o, room, Set.of(), true, strictGap);
            if (reason != null) {
                inc(excluded, reason);
                continue;
            }
            eligible.add(o);
        }
        // 确定性展示顺序：类别缺口大→学分高→courseId 升序；仅用于可复现展示，不是"推荐结论"
        eligible.sort(displayOrder(ctx));

        List<Map<String, Object>> items = new ArrayList<>();
        int shown = Math.min(limit, eligible.size());
        for (int i = 0; i < shown; i++) {
            CourseOffering o = eligible.get(i);
            int gap = ctx.categoryGaps().getOrDefault(o.categoryCode(), 0);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("courseId", o.courseId());
            item.put("courseCode", o.courseCode());
            item.put("name", o.name());
            item.put("teacher", o.teacher());
            item.put("credit", o.credit());
            item.put("categoryCode", o.categoryCode());
            item.put("categoryName", o.categoryName());
            item.put("description", o.description());
            item.put("tags", o.tags());
            item.put("remaining", o.remaining());
            item.put("schedules", scheduleMaps(o));
            item.put("gapRemainingForCategory", gap);
            item.put("fillsGapCredits", Math.min(o.credit(), gap));
            items.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("categoryFilter", categoryFilter);
        out.put("limit", limit);
        out.put("totalEligible", eligible.size());
        out.put("returned", items.size());
        out.put("hasMore", eligible.size() > shown);
        out.put("items", items);
        out.put("gaps", gapRows(ctx));
        out.put("selectedCredits", ctx.selectedCredits());
        out.put("maxCredits", ctx.maxCredits());
        out.put("roomCredits", room);
        out.put("excluded", excluded);
        out.put("message", eligible.isEmpty()
                ? "当前没有满足硬约束的候选课程（原因计数见 excluded）"
                : "以下是满足硬约束（未修过/未选/有余量/不冲突/学分不超剩余额度/有缺口类别）的候选课程；"
                + "列表顺序仅为确定性展示，不代表推荐结论——请结合 description/tags 与对话中的偏好自行选择，"
                + "拼出方案后用 validate_plan 校验。");
        out.put("strictGapMode", strictGap);
        return out;
    }

    // ==================== validate_plan ====================

    public Map<String, Object> validatePlan(long studentId, List<Long> courseIds) {
        if (courseIds == null || courseIds.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "courseIds 不能为空");
        }
        StudentPlanContext ctx = loader.load(studentId);
        PlanChecker.ValidationData data = new PlanChecker.ValidationData(
                ctx.maxCredits(), ctx.selectedCredits(), ctx.selectedCourseIds(),
                ctx.passedCourseIds(), ctx.occupiedSlots(), ctx.offeringById());
        PlanChecker.CheckResult r = PlanChecker.check(courseIds, data);

        List<Map<String, Object>> violations = new ArrayList<>();
        for (PlanViolation v : r.violations()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", v.code());
            m.put("type", v.type());
            m.put("courseId", v.courseId());
            m.put("message", v.message());
            m.put("evidence", v.evidence());
            violations.add(m);
        }

        List<Map<String, Object>> coverage = new ArrayList<>();
        List<Map<String, Object>> remainingGaps = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ctx.categoryGaps().entrySet()) {
            String code = e.getKey();
            int gap = e.getValue();
            int planned = r.plannedByCategory().getOrDefault(code, 0);
            int covered = Math.min(gap, planned);
            int gapAfter = Math.max(0, gap - covered);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", PlanCategories.name(code));
            row.put("gapBefore", gap);
            row.put("plannedCredits", planned);
            row.put("covered", covered);
            row.put("gapAfter", gapAfter);
            coverage.add(row);
            if (gapAfter > 0) {
                Map<String, Object> rem = new LinkedHashMap<>();
                rem.put("categoryCode", code);
                rem.put("categoryName", PlanCategories.name(code));
                rem.put("remaining", gapAfter);
                remainingGaps.add(rem);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("courseCount", courseIds.size());
        summary.put("uniqueCourseCount", r.uniqueRequestedIds().size());
        summary.put("planCredits", r.planCredits());
        summary.put("selectedCredits", ctx.selectedCredits());
        summary.put("projectedTotalCredits", r.projectedTotalCredits());
        summary.put("maxCredits", ctx.maxCredits());
        summary.put("remainingRoom", Math.max(0, ctx.maxCredits() - r.projectedTotalCredits()));
        summary.put("withinCreditLimit", r.projectedTotalCredits() <= ctx.maxCredits());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", r.valid());
        out.put("violationCount", violations.size());
        out.put("violations", violations);
        out.put("summary", summary);
        out.put("categoryCoverage", coverage);
        out.put("remainingGaps", remainingGaps);
        out.put("note", "validate_plan 只校验硬约束（存在/开放/排课/重复/已修/已选/余量/时段冲突/学分上限），"
                + "不评价偏好是否满足，也不会生成或修改方案；通过校验不代表方案最优。");
        return out;
    }

    // ==================== FR-08 学期方案参考解 ====================

    public Map<String, Object> planSemester(long studentId, Integer targetCreditsRaw,
                                            List<String> preferenceRaw, List<Long> excludeRaw) {
        StudentPlanContext ctx = loader.load(studentId);
        List<String> preference = normalizePreferences(preferenceRaw);
        Set<Long> exclude = excludeRaw == null ? Set.of() : new LinkedHashSet<>(excludeRaw);
        int room = ctx.roomCredits();

        Map<String, Integer> excluded = new LinkedHashMap<>();
        List<CourseOffering> candidates = new ArrayList<>();
        for (CourseOffering o : ctx.catalog()) {
            if (!o.open()) {
                continue;
            }
            String reason = candidateRejection(ctx, o, room, exclude, false, strictGap);
            if (reason != null) {
                inc(excluded, reason);
                continue;
            }
            candidates.add(o);
        }
        candidates.sort(candidateOrder(ctx, preference));
        int candidatesBeforeCap = candidates.size();
        if (candidates.size() > maxCandidates) {
            candidates = new ArrayList<>(candidates.subList(0, maxCandidates));
        }

        int requestedTarget = targetCreditsRaw != null
                ? targetCreditsRaw : Math.min(room, ctx.totalGap());
        int effectiveTarget = Math.min(requestedTarget, room);
        // ★ 参考解把 targetCredits 同时当作“方案学分上限”：方案总学分不超过目标（尽量贴近目标），
        //   否则会出现“要 18 学分方案却返回 24 学分”的荒谬参考解；
        //   room 参数传给求解器的是本次可用上限 = min(学期剩余额度, 目标学分)。
        int solveRoom = Math.min(room, effectiveTarget);

        SolverOutcome outcome = solver.solve(new SolverProblem(
                solveRoom, ctx.categoryGaps(), preference, candidates, effectiveTarget, strictGap));

        // 独立自检：重新读一份快照校验；任何违规说明求解器有 bug（不静默放行）
        if (!outcome.courseIds().isEmpty()) {
            List<PlanViolation> bugs = validator.validateFresh(studentId, outcome.courseIds());
            if (!bugs.isEmpty()) {
                log.error("plan|solver self-check failed|studentId={}|ids={}|violations={}",
                        studentId, outcome.courseIds(), bugs);
                throw new BizException(ErrorCode.SYSTEM_ERROR, "方案硬约束自检未通过（内部错误，已记录日志）");
            }
        }

        List<Map<String, Object>> plan = new ArrayList<>();
        for (Long id : outcome.courseIds()) {
            CourseOffering o = ctx.offeringById().get(id);
            if (o == null) {
                continue;
            }
            int gap = ctx.categoryGaps().getOrDefault(o.categoryCode(), 0);
            int covered = Math.min(gap, o.credit());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("courseId", o.courseId());
            item.put("courseCode", o.courseCode());
            item.put("name", o.name());
            item.put("teacher", o.teacher());
            item.put("credit", o.credit());
            item.put("categoryCode", o.categoryCode());
            item.put("categoryName", o.categoryName());
            item.put("schedules", scheduleMaps(o));
            item.put("remaining", o.remaining());
            item.put("tags", o.tags());
            item.put("description", o.description());
            item.put("reason", covered > 0
                    ? "补足" + o.categoryName() + "缺口（该类别剩余缺口 " + gap + " 学分，本课可覆盖 "
                    + covered + " 学分）"
                    : "该类别当前无缺口（宽松模式允许选择以接近目标学分）");
            plan.add(item);
        }

        List<Map<String, Object>> coverage = new ArrayList<>();
        List<Map<String, Object>> remainingGaps = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ctx.categoryGaps().entrySet()) {
            String code = e.getKey();
            int gap = e.getValue();
            int planned = outcome.plannedByCategory().getOrDefault(code, 0);
            int covered = Math.min(gap, planned);
            int gapAfter = Math.max(0, gap - covered);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", PlanCategories.name(code));
            row.put("gapBefore", gap);
            row.put("plannedCredits", planned);
            row.put("covered", covered);
            row.put("gapAfter", gapAfter);
            coverage.add(row);
            if (gapAfter > 0) {
                Map<String, Object> rem = new LinkedHashMap<>();
                rem.put("categoryCode", code);
                rem.put("categoryName", PlanCategories.name(code));
                rem.put("remaining", gapAfter);
                remainingGaps.add(rem);
            }
        }

        int planTotal = outcome.totalCredits();
        int sumGaps = ctx.categoryGaps().values().stream().mapToInt(Integer::intValue).sum();
        List<String> unmet = new ArrayList<>();
        if (targetCreditsRaw != null && targetCreditsRaw > room) {
            unmet.add("目标学分 " + targetCreditsRaw + " 超出本学期可选学分额度 " + room
                    + "（max_credit=" + ctx.maxCredits() + "，已选=" + ctx.selectedCredits() + "）");
        }
        if (planTotal < effectiveTarget) {
            unmet.add("目标学分 " + effectiveTarget + "，当前约束下最优方案只能安排 " + planTotal
                    + " 学分（差额 " + (effectiveTarget - planTotal) + "）");
            if (strictGap && sumGaps < effectiveTarget) {
                unmet.add("严格缺口模式下各类别剩余缺口合计仅 " + sumGaps
                        + " 学分，无法达到目标 " + effectiveTarget + " 学分");
            }
        }
        if (candidates.isEmpty()) {
            unmet.add("无满足硬约束的候选课程（原因计数见 excluded）");
        }
        boolean feasible = requestedTarget <= room && planTotal == requestedTarget;

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("nodesVisited", outcome.nodesVisited());
        stats.put("elapsedMs", outcome.elapsedMs());
        stats.put("truncated", outcome.truncated());
        stats.put("nodeBudget", solver.nodeBudget());
        stats.put("timeBudgetMs", solver.timeBudgetMs());
        stats.put("candidatesBeforeCap", candidatesBeforeCap);
        stats.put("candidatesUsed", candidates.size());
        stats.put("maxCandidates", maxCandidates);
        stats.put("strictGap", strictGap);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feasible", feasible);
        out.put("optimal", outcome.optimal());
        out.put("targetCreditsRequested", targetCreditsRaw);
        out.put("targetCreditsEffective", effectiveTarget);
        out.put("totalCredits", planTotal);
        out.put("selectedCredits", ctx.selectedCredits());
        out.put("projectedTotalCredits", ctx.selectedCredits() + planTotal);
        out.put("maxCredits", ctx.maxCredits());
        out.put("roomCredits", room);
        out.put("plan", plan);
        out.put("categoryCoverage", coverage);
        out.put("remainingGaps", remainingGaps);
        out.put("unmetConstraints", unmet);
        out.put("excluded", excluded);
        out.put("stats", stats);
        out.put("searchNote", outcome.truncated()
                ? "搜索达到预算上限，返回当前最优近似解（optimal=false）"
                : "搜索在预算内完成，结果为该目标函数（缺口覆盖→偏好类别→接近目标学分→课程数/ID）下的最优解");
        out.put("message", feasible
                ? (requestedTarget == 0
                    ? "目标学分为 0（未指定目标且当前无缺口/无学分额度），返回空方案"
                    : "已找到达到目标学分的参考方案（确定性求解；不含语义偏好，是否采用由上层判断）")
                : "当前约束下未达到目标学分，返回最优近似方案；未满足项见 unmetConstraints");
        out.put("disclaimer", "plan_semester 是可选参考解/兜底，不包含“探索性/规范性”等语义偏好，"
                + "也不是唯一方案来源；最终方案可由上层 LLM 自拟并用 validate_plan 校验。");
        return out;
    }

    // ==================== FR-09 退选影响 ====================

    public Map<String, Object> dropImpact(long studentId, long courseId) {
        StudentPlanContext ctx = loader.load(studentId);
        if (!ctx.selectedCourseIds().contains(courseId)) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "课程 " + courseId + " 不在本学期已选课程中，无法分析退选影响");
        }
        CourseOffering o = ctx.offeringById().get(courseId);
        if (o == null) {
            throw new BizException(ErrorCode.COURSE_NOT_FOUND, "课程不存在: " + courseId);
        }
        int credit = o.credit();
        String cat = o.categoryCode();

        int selBefore = ctx.selectedCredits();
        int selAfter = Math.max(0, selBefore - credit);
        int catSelBefore = ctx.selectedCreditsByCategory().getOrDefault(cat, 0);
        int catSelAfter = Math.max(0, catSelBefore - credit);
        int catGap = ctx.categoryGaps().getOrDefault(cat, 0);
        int totalGap = ctx.totalGap();
        int projectedCatBefore = Math.max(0, catGap - catSelBefore);
        int projectedCatAfter = Math.max(0, catGap - catSelAfter);
        int projectedTotalBefore = Math.max(0, totalGap - selBefore);
        int projectedTotalAfter = Math.max(0, totalGap - selAfter);
        Integer remaining = o.remaining();

        Map<String, Object> selectedCredits = new LinkedHashMap<>();
        selectedCredits.put("before", selBefore);
        selectedCredits.put("after", selAfter);
        selectedCredits.put("delta", -credit);

        Map<String, Object> categoryCredits = new LinkedHashMap<>();
        categoryCredits.put("categoryCode", cat);
        categoryCredits.put("categoryName", o.categoryName());
        categoryCredits.put("before", catSelBefore);
        categoryCredits.put("after", catSelAfter);
        categoryCredits.put("delta", catSelAfter - catSelBefore);

        Map<String, Object> graduationGap = new LinkedHashMap<>();
        graduationGap.put("categoryRemaining", catGap);
        graduationGap.put("totalRemaining", totalGap);
        graduationGap.put("note", "毕业缺口基于已修记录（student_credit_progress），退选已选课程不会改变已修学分");

        Map<String, Object> projectedGaps = new LinkedHashMap<>();
        projectedGaps.put("categoryBefore", projectedCatBefore);
        projectedGaps.put("categoryAfter", projectedCatAfter);
        projectedGaps.put("categoryIncrease", projectedCatAfter - projectedCatBefore);
        projectedGaps.put("totalBefore", projectedTotalBefore);
        projectedGaps.put("totalAfter", projectedTotalAfter);
        projectedGaps.put("totalIncrease", projectedTotalAfter - projectedTotalBefore);
        projectedGaps.put("note", "预估口径：把本学期已选学分视作覆盖缺口（已选不一定通过）；"
                + "退选使已选覆盖减少，预估缺口相应扩大");

        Map<String, Object> released = new LinkedHashMap<>();
        released.put("seatsReleased", 1);
        released.put("redisRemainingBefore", remaining);
        released.put("redisRemainingAfterEstimated", remaining == null ? null : remaining + 1);
        released.put("note", "展示用估算：退选成功后该生释放 1 个名额（Redis course:cap +1）；本工具不执行退选");

        Map<String, Object> creditFloor = new LinkedHashMap<>();
        creditFloor.put("configured", false);
        creditFloor.put("note", "系统未配置最低学分下限（student 表无 min_credit / 无下限规则），"
                + "无法判定是否触发下限；退选后本学期已选学分为 " + selAfter + " 学分");

        Map<String, Object> courseInfo = new LinkedHashMap<>();
        courseInfo.put("courseId", o.courseId());
        courseInfo.put("courseCode", o.courseCode());
        courseInfo.put("name", o.name());
        courseInfo.put("credit", credit);
        courseInfo.put("categoryCode", cat);
        courseInfo.put("categoryName", o.categoryName());
        courseInfo.put("schedules", scheduleMaps(o));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("course", courseInfo);
        out.put("selectedCredits", selectedCredits);
        out.put("categorySelectedCredits", categoryCredits);
        out.put("graduationGap", graduationGap);
        out.put("projectedGaps", projectedGaps);
        out.put("releasedCapacity", released);
        out.put("creditFloor", creditFloor);
        out.put("note", "只读推演，未执行退选；实际退选需走后续写链路（v1 不含退选执行）");
        return out;
    }

    // ==================== FR-11 课程对比 ====================

    public Map<String, Object> compareCourses(long studentId, List<Long> courseIds) {
        if (courseIds == null || courseIds.size() < 2 || courseIds.size() > 5) {
            throw new BizException(ErrorCode.PARAM_ERROR, "courseIds 需包含 2-5 门课程");
        }
        if (new LinkedHashSet<>(courseIds).size() != courseIds.size()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "courseIds 不能包含重复课程");
        }
        StudentPlanContext ctx = loader.load(studentId);
        int room = ctx.roomCredits();

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Long id : courseIds) {
            CourseOffering o = ctx.offeringById().get(id);
            if (o == null) {
                throw new BizException(ErrorCode.COURSE_NOT_FOUND, "课程不存在: " + id);
            }
            boolean selected = ctx.selectedCourseIds().contains(id);
            boolean passed = ctx.passedCourseIds().contains(id);
            int gapCat = ctx.categoryGaps().getOrDefault(o.categoryCode(), 0);
            int contribution = Math.min(o.credit(), gapCat);
            int projectedTotal = ctx.selectedCredits() + (selected ? 0 : o.credit());
            List<Map<String, Object>> conflicts = conflictsWithSelected(ctx, o);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("courseId", o.courseId());
            row.put("courseCode", o.courseCode());
            row.put("name", o.name());
            row.put("teacher", o.teacher());
            row.put("credit", o.credit());
            row.put("categoryCode", o.categoryCode());
            row.put("categoryName", o.categoryName());
            row.put("description", o.description());
            row.put("tags", o.tags());
            row.put("open", o.open());
            row.put("schedules", scheduleMaps(o));
            row.put("remaining", o.remaining());
            row.put("warmed", o.remaining() != null);
            row.put("alreadySelected", selected);
            row.put("alreadyPassed", passed);
            row.put("conflictWithSelected", !conflicts.isEmpty());
            row.put("conflicts", conflicts);
            row.put("withinCreditLimit", projectedTotal <= ctx.maxCredits());
            row.put("projectedTotalCreditsIfChosen", projectedTotal);
            row.put("categoryGapRemaining", gapCat);
            row.put("gapContributionIfPassed", contribution);
            row.put("categoryGapAfterIfPassed", Math.max(0, gapCat - contribution));
            rows.add(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("courses", rows);
        out.put("selectedCredits", ctx.selectedCredits());
        out.put("maxCredits", ctx.maxCredits());
        out.put("roomCredits", room);
        out.put("gaps", gapRows(ctx));
        out.put("note", "以上为结构化对比事实（不构成推荐结论）；结论由上层智能体基于这些字段解释，"
                + "不得自行加总或编造字段；若某门课已被已修通过/已选，请注意对应标记。");
        return out;
    }

    // ==================== FR-10 满课替代推荐 ====================

    public Map<String, Object> findAlternatives(long studentId, long courseId, Integer limitRaw) {
        int limit = limitRaw == null ? 3 : limitRaw;
        if (limit < 1 || limit > 3) {
            throw new BizException(ErrorCode.PARAM_ERROR, "limit 取值范围 1-3");
        }
        StudentPlanContext ctx = loader.load(studentId);
        CourseOffering target = ctx.offeringById().get(courseId);
        if (target == null) {
            throw new BizException(ErrorCode.COURSE_NOT_FOUND, "课程不存在: " + courseId);
        }
        boolean targetSelected = ctx.selectedCourseIds().contains(courseId);
        int adjustedRoom = Math.max(0,
                ctx.maxCredits() - (ctx.selectedCredits() - (targetSelected ? target.credit() : 0)));
        SlotMask occupiedExcludingTarget = SlotMask.from(ctx.occupiedSlots().stream()
                .filter(os -> os.courseId() != courseId)
                .map(OccupiedSlot::slot).toList());

        Map<String, Integer> excluded = new LinkedHashMap<>();
        List<AltCandidate> alts = new ArrayList<>();
        for (CourseOffering o : ctx.catalog()) {
            if (!o.open() || o.courseId() == courseId) {
                continue;
            }
            if (!Objects.equals(target.categoryCode(), o.categoryCode())) {
                continue; // 只比较同类别（不同类别不进候选也不计入原因）
            }
            String reason = null;
            if (o.schedules().isEmpty()) {
                reason = "noSchedule";
            } else if (ctx.passedCourseIds().contains(o.courseId())) {
                reason = "alreadyPassed";
            } else if (ctx.selectedCourseIds().contains(o.courseId())) {
                reason = "alreadySelected";
            } else if (o.remaining() == null) {
                reason = "notWarmed";
            } else if (o.remaining() <= 0) {
                reason = "full";
            } else if (o.credit() > adjustedRoom) {
                reason = "overCreditRoom";
            } else if (o.slotMask().conflicts(occupiedExcludingTarget)) {
                reason = "timeConflict";
            }
            if (reason != null) {
                inc(excluded, reason);
                continue;
            }
            alts.add(new AltCandidate(o, scheduleDistance(target.schedules(), o.schedules())));
        }
        alts.sort(Comparator
                .comparingInt(AltCandidate::distance)
                .thenComparingInt(a -> Math.abs(a.offering().credit() - target.credit()))
                .thenComparingLong(a -> a.offering().courseId()));

        List<Map<String, Object>> items = new ArrayList<>();
        int shown = Math.min(limit, alts.size());
        for (int i = 0; i < shown; i++) {
            AltCandidate a = alts.get(i);
            CourseOffering o = a.offering();
            int creditDiff = o.credit() - target.credit();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("courseId", o.courseId());
            item.put("courseCode", o.courseCode());
            item.put("name", o.name());
            item.put("teacher", o.teacher());
            item.put("credit", o.credit());
            item.put("categoryCode", o.categoryCode());
            item.put("categoryName", o.categoryName());
            item.put("description", o.description());
            item.put("tags", o.tags());
            item.put("schedules", scheduleMaps(o));
            item.put("remaining", o.remaining());
            item.put("scheduleDistance", a.distance());
            item.put("creditDelta", creditDiff);
            Map<String, Object> diff = new LinkedHashMap<>();
            diff.put("sameCategory", true);
            diff.put("scheduleDifference", a.distance() == 0
                    ? "与原课程时段完全重合/最接近（距离 0）"
                    : "与原课程时段距离 " + a.distance() + "（越小越接近；同日重叠=0）");
            diff.put("creditDifference", creditDiff == 0
                    ? "学分相同（" + o.credit() + " 学分）"
                    : (creditDiff > 0 ? "多 " + creditDiff + " 学分" : "少 " + (-creditDiff) + " 学分"));
            diff.put("remainingDifference", "当前余量 " + o.remaining());
            item.put("differences", diff);
            item.put("reason", "同类别（" + o.categoryName() + "）；时段接近度 " + a.distance()
                    + "；学分" + (creditDiff == 0 ? "相同" : (creditDiff > 0 ? " +" : " ") + creditDiff)
                    + "；有余量（" + o.remaining() + "）");
            items.add(item);
        }

        Map<String, Object> targetInfo = new LinkedHashMap<>();
        targetInfo.put("courseId", target.courseId());
        targetInfo.put("courseCode", target.courseCode());
        targetInfo.put("name", target.name());
        targetInfo.put("credit", target.credit());
        targetInfo.put("categoryCode", target.categoryCode());
        targetInfo.put("categoryName", target.categoryName());
        targetInfo.put("schedules", scheduleMaps(target));
        targetInfo.put("remaining", target.remaining());
        targetInfo.put("alreadySelected", targetSelected);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("replacementFor", targetInfo);
        out.put("limit", limit);
        out.put("totalEligible", alts.size());
        out.put("returned", items.size());
        out.put("hasMore", alts.size() > shown);
        out.put("items", items);
        out.put("excluded", excluded);
        out.put("message", items.isEmpty()
                ? "当前没有可替代的课程（同类别且满足余量/时段/学分约束的候选不存在，见 excluded）"
                : "以下为同类别、有余量、不与已选（排除原课程自身占用）冲突的替代候选，按“时段距离→学分差→courseId”确定性排序");
        out.put("note", "不设候补队列，只推荐替代课；本工具不执行换课/退选。");
        return out;
    }

    // ==================== 内部辅助 ====================

    /** 候选硬过滤：返回 null=通过，否则返回拒绝原因 key */
    private static String candidateRejection(StudentPlanContext ctx, CourseOffering o, int room,
                                             Set<Long> excludedIds, boolean requireGapCategory,
                                             boolean strictGapMode) {
        if (!o.open()) {
            return "notOpen";
        }
        if (o.schedules().isEmpty()) {
            return "noSchedule";
        }
        if (excludedIds.contains(o.courseId())) {
            return "excluded";
        }
        if (ctx.passedCourseIds().contains(o.courseId())) {
            return "alreadyPassed";
        }
        if (ctx.selectedCourseIds().contains(o.courseId())) {
            return "alreadySelected";
        }
        if (o.remaining() == null) {
            return "notWarmed";
        }
        if (o.remaining() <= 0) {
            return "full";
        }
        if (o.credit() > room) {
            return "overCreditRoom";
        }
        if (o.slotMask().conflicts(ctx.occupiedMask())) {
            return "timeConflict";
        }
        int gap = ctx.categoryGaps().getOrDefault(o.categoryCode(), 0);
        if (requireGapCategory && gap <= 0) {
            return "gapSatisfied";
        }
        if (strictGapMode && o.credit() > gap) {
            return "exceedsCategoryGap";
        }
        return null;
    }

    /** 展示顺序：类别缺口降序 → 学分降序 → courseId 升序（确定性；不改写任何业务结论） */
    private static Comparator<CourseOffering> displayOrder(StudentPlanContext ctx) {
        return Comparator
                .comparingInt((CourseOffering o) -> ctx.categoryGaps().getOrDefault(o.categoryCode(), 0)).reversed()
                .thenComparing(Comparator.comparingInt(CourseOffering::credit).reversed())
                .thenComparingLong(CourseOffering::courseId);
    }

    /**
     * 求解候选顺序（确定性）：偏好类别顺序优先 → 其余类别按缺口降序 → 学分降序 → courseId 升序。
     * 该顺序同时是回溯的探索顺序，因此影响"预算截断时先找到哪些解"，但固定顺序保证复跑一致。
     */
    private static Comparator<CourseOffering> candidateOrder(StudentPlanContext ctx, List<String> preference) {
        List<String> order = new ArrayList<>(preference);
        List<String> rest = new ArrayList<>(ctx.categoryGaps().keySet());
        rest.removeAll(order);
        rest.sort(Comparator
                .comparingInt((String c) -> -ctx.categoryGaps().getOrDefault(c, 0))
                .thenComparing(Comparator.naturalOrder()));
        order.addAll(rest);
        Map<String, Integer> rank = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            rank.put(order.get(i), i);
        }
        return Comparator
                .comparingInt((CourseOffering o) -> rank.getOrDefault(o.categoryCode(), 999))
                .thenComparing(Comparator.comparingInt(CourseOffering::credit).reversed())
                .thenComparingLong(CourseOffering::courseId);
    }

    private static List<Map<String, Object>> gapRows(StudentPlanContext ctx) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ctx.categoryGaps().entrySet()) {
            String code = e.getKey();
            Integer required = ctx.policy().requiredOf(code);
            CreditSummary.CategoryCredit cc = ctx.summary().byCategory().get(code);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("categoryCode", code);
            row.put("categoryName", PlanCategories.name(code));
            row.put("required", required);
            row.put("earned", cc == null ? 0 : cc.earned());
            row.put("remaining", e.getValue());
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> scheduleMaps(CourseOffering o) {
        List<Map<String, Object>> out = new ArrayList<>(o.schedules().size());
        for (TimeSlot t : o.schedules()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dayOfWeek", t.dayOfWeek());
            m.put("startPeriod", t.startPeriod());
            m.put("endPeriod", t.endPeriod());
            out.add(m);
        }
        return out;
    }

    /** 与当前已选课程的冲突明细：按已选课程聚合重叠时段 */
    private static List<Map<String, Object>> conflictsWithSelected(StudentPlanContext ctx, CourseOffering o) {
        if (o.schedules().isEmpty()) {
            return List.of();
        }
        Map<Long, Map<String, Object>> agg = new LinkedHashMap<>();
        for (OccupiedSlot os : ctx.occupiedSlots()) {
            if (os.courseId() == o.courseId()) {
                continue;
            }
            for (TimeSlot t : o.schedules()) {
                if (!t.overlaps(os.slot())) {
                    continue;
                }
                Map<String, Object> entry = agg.get(os.courseId());
                if (entry == null) {
                    entry = new LinkedHashMap<>();
                    entry.put("courseId", os.courseId());
                    entry.put("courseName", os.courseName());
                    entry.put("overlappingSlots", new ArrayList<String>());
                    agg.put(os.courseId(), entry);
                }
                @SuppressWarnings("unchecked")
                List<String> slots = (List<String>) entry.get("overlappingSlots");
                for (int p = Math.max(t.startPeriod(), os.slot().startPeriod());
                     p <= Math.min(t.endPeriod(), os.slot().endPeriod()); p++) {
                    String key = t.dayOfWeek() + ":" + p;
                    if (!slots.contains(key)) {
                        slots.add(key);
                    }
                }
            }
        }
        return new ArrayList<>(agg.values());
    }

    private static String normalizeCategory(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String code = raw.trim().toUpperCase(Locale.ROOT);
        if (!PlanCategories.isKnown(code)) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "未知课程类别: " + code + "（可选: " + String.join("/", CATEGORY_ORDER) + "）");
        }
        return code;
    }

    private static List<String> normalizePreferences(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) {
                continue;
            }
            String code = s.trim().toUpperCase(Locale.ROOT);
            if (code.isEmpty()) {
                continue;
            }
            if (!PlanCategories.isKnown(code)) {
                throw new BizException(ErrorCode.PARAM_ERROR,
                        "未知课程类别: " + code + "（可选: " + String.join("/", CATEGORY_ORDER) + "）");
            }
            set.add(code);
        }
        return List.copyOf(set);
    }

    private static void inc(Map<String, Integer> counter, String key) {
        counter.merge(key, 1, Integer::sum);
    }

    /** 两门课程表之间的接近度：对每段原课程时段，找候选课表中最接近的一段求和（越小越接近） */
    static int scheduleDistance(List<TimeSlot> target, List<TimeSlot> candidate) {
        if (target.isEmpty() || candidate.isEmpty()) {
            return Integer.MAX_VALUE / 4;
        }
        int total = 0;
        for (TimeSlot t : target) {
            int best = Integer.MAX_VALUE;
            for (TimeSlot c : candidate) {
                best = Math.min(best, slotDistance(t, c));
            }
            total += best;
        }
        return total;
    }

    static int slotDistance(TimeSlot a, TimeSlot b) {
        if (a.overlaps(b)) {
            return 0;
        }
        if (a.dayOfWeek() == b.dayOfWeek()) {
            if (a.endPeriod() < b.startPeriod()) {
                return b.startPeriod() - a.endPeriod();
            }
            return a.startPeriod() - b.endPeriod();
        }
        return Math.abs(a.dayOfWeek() - b.dayOfWeek()) * 12
                + Math.abs(a.startPeriod() - b.startPeriod());
    }

    private record AltCandidate(CourseOffering offering, int distance) {
    }
}
