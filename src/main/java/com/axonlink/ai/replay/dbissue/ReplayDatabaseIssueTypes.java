package com.axonlink.ai.replay.dbissue;

import java.util.List;
import java.util.Set;

/** The issue type catalog and status-specific choices for database replay issues. */
public final class ReplayDatabaseIssueTypes {
    public static final List<String> ALL = List.of(
            "不参与比对", "修改比对规则", "修改迁移规则", "修改代码", "规则性差异", "合理差异",
            "前后交易差异", "参数问题", "迁移问题", "新老批量执行差异", "528生产版本差异", "数据问题", "规则差异", "其他问题");
    public static final Set<String> NO_ACTION = Set.of("不参与比对", "规则性差异", "合理差异");
    public static final Set<String> ACTIONABLE = Set.of(
            "修改比对规则", "修改迁移规则", "修改代码", "前后交易差异", "参数问题",
            "迁移问题", "新老批量执行差异", "528生产版本差异", "数据问题", "规则差异", "其他问题");

    public static List<String> allowedForStatus(String status) {
        Set<String> types = "无需处理".equals(status) ? NO_ACTION : ACTIONABLE;
        return ALL.stream().filter(type -> types.contains(type)
                || ("打开".equals(status) && "合理差异".equals(type))).toList();
    }

    private ReplayDatabaseIssueTypes() {
    }
}
