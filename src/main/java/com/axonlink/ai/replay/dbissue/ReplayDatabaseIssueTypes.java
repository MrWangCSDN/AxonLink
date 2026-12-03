package com.axonlink.ai.replay.dbissue;

import java.util.List;
import java.util.Set;

/** The issue type catalog and status-specific choices for database replay issues. */
public final class ReplayDatabaseIssueTypes {
    public static final List<String> ALL = List.of(
            "不参与比对", "修改比对规则", "迁移数据问题", "联机代码问题", "设计差异问题", "合理差异",
            "前序交易问题", "基础参数问题", "批量执行问题", "外围问题", "其他问题", "批量代码问题", "比对主键问题");
    public static final Set<String> NO_ACTION = Set.of("不参与比对", "设计差异问题", "合理差异");
    public static final Set<String> ACTIONABLE = Set.of(
            "修改比对规则", "迁移数据问题", "联机代码问题", "设计差异问题", "前序交易问题", "基础参数问题",
            "批量执行问题", "外围问题", "其他问题", "批量代码问题", "比对主键问题");

    public static List<String> allowedForStatus(String status) {
        Set<String> types = "无需处理".equals(status) ? NO_ACTION : ACTIONABLE;
        return ALL.stream().filter(type -> types.contains(type)
                || ("打开".equals(status) && "合理差异".equals(type))).toList();
    }

    private ReplayDatabaseIssueTypes() {
    }
}
