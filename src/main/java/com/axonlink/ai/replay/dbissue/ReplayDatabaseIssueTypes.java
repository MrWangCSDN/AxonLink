package com.axonlink.ai.replay.dbissue;

import java.util.List;
import java.util.Set;

/** The issue type catalog and status-specific choices for database replay issues. */
public final class ReplayDatabaseIssueTypes {
    public static final List<String> ALL = List.of(
            "迁移数据问题", "迁移规则问题", "联机代码问题", "设计差异问题",
            "前序交易问题", "基础参数问题", "批量执行问题", "非核心问题", "其他问题", "批量代码问题", "比对主键问题");
    public static final Set<String> NO_ACTION = Set.of("设计差异问题");
    public static final Set<String> ACTIONABLE = Set.copyOf(ALL);

    public static List<String> allowedForStatus(String status) {
        Set<String> types = "无需处理".equals(status) ? NO_ACTION : ACTIONABLE;
        return ALL.stream().filter(types::contains).toList();
    }

    private ReplayDatabaseIssueTypes() {
    }
}
