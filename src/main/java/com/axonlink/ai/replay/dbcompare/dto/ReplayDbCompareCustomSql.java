package com.axonlink.ai.replay.dbcompare.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record ReplayDbCompareCustomSql(
        String sql,
        String sourceTableName,
        List<ReplayDbCompareSqlColumn> resultColumns,
        @JsonInclude(JsonInclude.Include.NON_NULL) String targetSql,
        @JsonInclude(JsonInclude.Include.NON_NULL) String targetTableName,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ReplayDbCompareSqlColumn> targetResultColumns) {

    public ReplayDbCompareCustomSql(String sql, String sourceTableName, List<ReplayDbCompareSqlColumn> resultColumns) {
        this(sql, sourceTableName, resultColumns, null, null, List.of());
    }

    public ReplayDbCompareCustomSql {
        resultColumns = resultColumns == null ? List.of() : List.copyOf(resultColumns);
        targetResultColumns = targetResultColumns == null ? List.of() : List.copyOf(targetResultColumns);
        if (targetSql == null) {
            if (targetTableName != null || !targetResultColumns.isEmpty()) {
                throw new IllegalArgumentException("共享 SQL 配置不能单独包含目标表或目标结果字段");
            }
        } else if (sql == null || sql.isBlank() || sourceTableName == null || sourceTableName.isBlank()
                || targetSql.isBlank() || targetTableName == null || targetTableName.isBlank()
                || targetResultColumns.isEmpty() || resultColumns.isEmpty()) {
            throw new IllegalArgumentException("双 SQL 配置须包含两侧的查询、关联表和结果字段");
        }
    }
}
