package com.axonlink.ai.replay.dbcompare.dto;

import java.util.List;

public record ReplayDbCompareCustomSqlDraftRequest(
        String sql,
        Long compareLimit,
        List<String> resultKeyColumns,
        List<ReplayDbCompareSqlColumn> resultColumns) {
    public ReplayDbCompareCustomSqlDraftRequest {
        resultKeyColumns = resultKeyColumns == null ? List.of() : List.copyOf(resultKeyColumns);
        resultColumns = resultColumns == null ? List.of() : List.copyOf(resultColumns);
    }
}
