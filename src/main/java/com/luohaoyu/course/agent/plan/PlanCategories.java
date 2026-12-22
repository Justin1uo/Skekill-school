package com.luohaoyu.course.agent.plan;

import java.util.List;
import java.util.Map;

/** 培养方案四个课程类别的固定展示顺序与名称（与 L1 盘点/审计保持一致） */
public final class PlanCategories {

    public static final List<String> ORDER =
            List.of("MAJOR_REQUIRED", "MAJOR_ELECTIVE", "GENERAL", "PUBLIC_ELECTIVE");

    private static final Map<String, String> NAMES = Map.of(
            "MAJOR_REQUIRED", "专业必修",
            "MAJOR_ELECTIVE", "专业选修",
            "GENERAL", "通识",
            "PUBLIC_ELECTIVE", "校选",
            "UNKNOWN", "未分类");

    private PlanCategories() {
    }

    public static boolean isKnown(String code) {
        return code != null && ORDER.contains(code);
    }

    public static String name(String code) {
        return code == null ? "未分类" : NAMES.getOrDefault(code, code);
    }

    public static int orderIndex(String code) {
        int i = ORDER.indexOf(code);
        return i >= 0 ? i : 999;
    }
}
