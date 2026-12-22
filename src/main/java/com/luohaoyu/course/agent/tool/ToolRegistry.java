package com.luohaoyu.course.agent.tool;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 工具注册表：工具定义（name/description/inputSchema）与处理器绑定的唯一来源。
 *
 * ★ 为什么集中在这里：
 *   1. MCP tools/list 与网关参数校验读同一份 schema，不会出现"协议暴露的 schema"
 *      与"服务端校验的规则"漂移；
 *   2. 新增工具只改这一处（工具方法与注册），MCP 层/网关无需改动；
 *   3. 顺序固定（LinkedHashMap），tools/list 输出可复现，便于评测与快照对比。
 */
@Component
@RequiredArgsConstructor
public class ToolRegistry {

    private final L1QueryTools tools;
    private final L2PlanTools planTools;

    private final Map<String, ToolDefinition> definitions = new LinkedHashMap<>();

    @PostConstruct
    public void init() {
        register("get_credit_progress",
                "查询当前学生的已修学分：按课程类别与学期汇总已修（仅通过记录、同课重修只计一次），"
                        + "并单独给出本学期已选学分（已选不等于已修）。只读；身份取自会话，不接受 studentId。",
                schema(props("categoryCode", "string",
                                "可选，课程类别过滤：MAJOR_REQUIRED/MAJOR_ELECTIVE/GENERAL/PUBLIC_ELECTIVE"),
                        List.of()),
                tools::getCreditProgress);

        register("audit_graduation",
                "毕业缺口审计：按学生绑定的培养方案版本逐类别计算 required/earned/remaining/satisfied "
                        + "与总学分缺口，并给出未满足类别清单。只读；身份取自会话。",
                schema(props(), List.of()),
                tools::auditGraduation);

        register("resolve_course",
                "按课程名称或课程编号关键字解析课程，最多返回 5 个匹配（courseId/code/name/teacher/credit/categoryCode）。只读。",
                schema(props("query", "string", "课程名称或编号关键字，必填，最多 64 字符"),
                        List.of("query")),
                tools::resolveCourse);

        register("check_eligibility",
                "只读预检某门课程当前是否可选：依次判断课程存在(1001)、已选/已修通过(1003)、"
                        + "名额(1002/1007)、时间冲突(1004)、学分上限(1005)。绝不占用名额、不写库。"
                        + "返回 eligible、blockCode、reason、nextSteps、evidence。",
                schema(props("courseId", "integer", "课程 ID，必填"),
                        List.of("courseId")),
                tools::checkEligibility);

        register("get_course_remaining",
                "查询某门课程的实时剩余名额（来源 Redis course:cap，权威值）；未预热返回 1007。只读。",
                schema(props("courseId", "integer", "课程 ID，必填"),
                        List.of("courseId")),
                tools::getCourseRemaining);

        register("lookup_policy",
                "查询当前学生培养方案的结构化要求（总学分/专业必修/专业选修/通识/校选）；"
                        + "可按主题过滤。只依据 graduation_policy 表，查不到会明确说明，不编造。",
                schema(props("topic", "string", "可选主题，如 总学分/专业必修/通识/校选"),
                        List.of()),
                tools::lookupPolicy);

        register("explain_error",
                "解释选课错误码（1001–1007 或 2001–2005）的原因、结构化证据与下一步建议；"
                        + "传入 courseId 可获得冲突时段/学分/名额等具体证据。只读。",
                schema(props("code", "integer", "错误码，必填（如 1002）",
                                "courseId", "integer", "课程 ID，可选，用于补充证据"),
                        List.of("code")),
                tools::explainError);

        // ==================== M3：L2 规划工具（只读；LLM 主导 + 工具校验） ====================

        register("list_candidates",
                "候选课程供给（只读）：返回满足硬约束（开放、有排课、未修过且未选、Redis 余量>0、"
                        + "不与已选时段冲突、学分不超本学期剩余额度、类别有缺口）的候选课程，"
                        + "含类别/学分/时段/余量/description/tags。只做硬过滤与确定性展示排序，"
                        + "不判断“探索性/规范性”等语义偏好，也不替调用方做最终推荐；选哪些由上层自行决定。",
                schema(props("categoryCode", "string",
                                "可选，只返回该类别课程：MAJOR_REQUIRED/MAJOR_ELECTIVE/GENERAL/PUBLIC_ELECTIVE",
                                "limit", "integer", "可选，返回数量上限，默认 5，范围 1-10"),
                        List.of()),
                planTools::listCandidates);

        register("validate_plan",
                "方案硬约束校验（只读）：对任意一组课程 ID 收集【全部】违规项（1001 课程不存在/未开放/无排课、"
                        + "1003 方案内重复/已选/已修通过、1007 未预热、1002 满员、1004 方案内或与已选课程时间冲突、"
                        + "1005 学分超上限），不短路，一次返回所有需修正项；同时给出方案学分与类别缺口覆盖统计。"
                        + "不生成方案、不修改数据；LLM 自拟方案后应调用本工具验证。",
                schema(props("courseIds", "array<integer>", "方案课程 ID 数组，必填，1-20 个"),
                        List.of("courseIds")),
                planTools::validatePlan);

        register("plan_semester",
                "学期方案确定性参考解/兜底（只读）：回溯+分支限界，在硬约束（学分不超过目标/上限、时段两两不冲突、"
                        + "不与已选冲突、有余量、未修未选）下优化“缺口覆盖→偏好类别→接近目标学分→课程数/ID”，"
                        + "返回 plan、totalCredits、categoryCoverage、remainingGaps、unmetConstraints、optimal。"
                        + "不包含语义偏好（如探索性/规范性），是可选参考而非唯一方案来源。",
                schema(props("targetCredits", "integer",
                                "可选，目标学分（作为方案学分上限，总学分不超过该值并尽量贴近）；"
                                        + "默认 min(本学期剩余学分额度, 培养方案总缺口)",
                                "categoryPreference", "array<string>",
                                "可选，类别偏好顺序（数组，元素为类别码，如 [\"MAJOR_ELECTIVE\",\"GENERAL\"]）",
                                "excludeCourseIds", "array<integer>", "可选，排除的课程 ID 数组"),
                        List.of()),
                planTools::planSemester);

        register("analyze_drop_impact",
                "退选影响只读推演：输入必须是本学期已选课程 ID；输出退选后已选学分、所属类别已选学分、"
                        + "预估缺口变化、展示用释放名额估算、是否配置学分下限（当前未配置）。"
                        + "只计算不执行退选，也不写任何数据。",
                schema(props("courseId", "integer", "本学期已选课程 ID，必填"),
                        List.of("courseId")),
                planTools::analyzeDropImpact);

        register("compare_courses",
                "多门课程结构化对比（只读，2-5 门）：返回每门的类别/学分/时段/余量/简介标签/是否已选已修/"
                        + "与当前已选课表冲突/学分上限影响/缺口贡献。只给事实，不给推荐结论，"
                        + "结论由上层智能体解释且不得自行加总或编造。",
                schema(props("courseIds", "array<integer>", "2-5 门课程 ID 数组，必填，不可重复"),
                        List.of("courseIds")),
                planTools::compareCourses);

        register("find_alternatives",
                "满课/换课时的替代课推荐（只读）：目标课程已满或想换课时，返回同类别、有余量、未修未选、"
                        + "不与已选（排除原课程自身占用）冲突、学分不超调整后额度、时段尽量接近原课程的最多 3 门替代课，"
                        + "并说明时段距离/学分差/余量差异。不设候补队列，不执行换课。",
                schema(props("courseId", "integer", "原课程 ID，必填",
                                "limit", "integer", "可选，返回数量上限，默认 3，范围 1-3"),
                        List.of("courseId")),
                planTools::findAlternatives);
    }

    private void register(String name, String description, Map<String, Object> schema,
                          ToolDefinition.ToolHandler handler) {
        definitions.put(name, new ToolDefinition(name, description, schema, handler));
    }

    public ToolDefinition get(String name) {
        return name == null ? null : definitions.get(name);
    }

    /** 按注册顺序返回全部工具定义（给 MCP tools/list） */
    public List<ToolDefinition> list() {
        return Collections.unmodifiableList(new ArrayList<>(definitions.values()));
    }

    // ---------- schema 构造小工具 ----------

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        s.put("required", required);
        return s;
    }

    /** 可变参数形式：key1, type1, desc1, key2, type2, desc2...
     *  type 支持 "array<integer>" / "array<string>"（展开为 JSON Schema 的 array + items） */
    private static Map<String, Object> props(String... triples) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 2 < triples.length; i += 3) {
            String type = triples[i + 1];
            Map<String, Object> p = new LinkedHashMap<>();
            if (type != null && type.startsWith("array<") && type.endsWith(">")) {
                String inner = type.substring("array<".length(), type.length() - 1);
                p.put("type", "array");
                Map<String, Object> items = new LinkedHashMap<>();
                items.put("type", inner);
                p.put("items", items);
            } else {
                p.put("type", type);
            }
            p.put("description", triples[i + 2]);
            map.put(triples[i], p);
        }
        return map;
    }
}
