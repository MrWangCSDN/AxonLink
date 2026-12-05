package com.axonlink.ai.replay.dbcompare.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;

public record ReplayDbCompareCustomSqlSaveRequest(
        String displayName,
        String sourceTableName,
        String sql,
        List<String> fieldNames,
        List<String> resultKeyColumns,
        Long version,
        Long compareLimit,
        @JsonDeserialize(using = ReplayDbComparePartitionNumDeserializer.class) Integer partitionNum,
        @JsonDeserialize(using = ReplayDbCompareSampleLimitDeserializer.class) Integer sampleLimit,
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = ReplayDbCompareMaxPartitionNumDeserializer.class)
        Integer maxPartitionNum,
        Boolean createAdditionalConfiguration,
        @JsonProperty("targetSql") @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode targetSqlInput) {
    public ReplayDbCompareCustomSqlSaveRequest(String displayName, String sourceTableName, String sql,
            List<String> fieldNames, List<String> resultKeyColumns, Long version, Long compareLimit,
            Integer partitionNum, Integer sampleLimit, Integer maxPartitionNum, Boolean createAdditionalConfiguration) {
        this(displayName, sourceTableName, sql, fieldNames, resultKeyColumns, version, compareLimit,
                partitionNum, sampleLimit, maxPartitionNum, createAdditionalConfiguration, null);
    }

    /** Absence indicates a legacy client. An explicit JSON null requests switching an existing pair to shared SQL. */
    public String targetSql() {
        return targetSqlInput == null ? null : targetSqlInput.textValue();
    }

    public ReplayDbCompareCustomSqlSaveRequest(
        String displayName,
        String sourceTableName,
        String sql,
        List<String> fieldNames,
        List<String> resultKeyColumns,
        Long version,
        Long compareLimit,
        @JsonDeserialize(using = ReplayDbComparePartitionNumDeserializer.class) Integer partitionNum,
        @JsonDeserialize(using = ReplayDbCompareSampleLimitDeserializer.class) Integer sampleLimit,
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = ReplayDbCompareMaxPartitionNumDeserializer.class)
        Integer maxPartitionNum) {
        this(displayName, sourceTableName, sql, fieldNames, resultKeyColumns, version, compareLimit, partitionNum, sampleLimit, maxPartitionNum, null);
    }


    public ReplayDbCompareCustomSqlSaveRequest(
        String displayName,
        String sourceTableName,
        String sql,
        List<String> fieldNames,
        List<String> resultKeyColumns,
        Long version,
        Long compareLimit,
        Integer partitionNum,
        Integer sampleLimit) {
        this(displayName, sourceTableName, sql, fieldNames, resultKeyColumns, version, compareLimit, partitionNum, sampleLimit, null);
    }

    public ReplayDbCompareCustomSqlSaveRequest {
        if (targetSqlInput != null && !targetSqlInput.isNull() && !targetSqlInput.isTextual()) {
            throw new IllegalArgumentException("目标库 SQL 必须是字符串");
        }
        fieldNames = fieldNames == null ? List.of() : List.copyOf(fieldNames);
        resultKeyColumns = resultKeyColumns == null ? List.of() : List.copyOf(resultKeyColumns);
    }
}
