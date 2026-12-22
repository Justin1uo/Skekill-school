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

    /** 可变参数形式：key1, type1, desc1, key2, type2, desc2... */
    private static Map<String, Object> props(String... triples) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 2 < triples.length; i += 3) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("type", triples[i + 1]);
            p.put("description", triples[i + 2]);
            map.put(triples[i], p);
        }
        return map;
    }
}
