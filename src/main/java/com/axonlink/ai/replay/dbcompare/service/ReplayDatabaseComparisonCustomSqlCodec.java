package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.List;

/** The same storage representation is used for live registrations, frozen versions and their hashes. */
public final class ReplayDatabaseComparisonCustomSqlCodec {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAIRED_FORMAT = 2;

    private record PairedSnapshot(int formatVersion, List<ReplayDbCompareSqlColumn> resultColumns,
                                  String targetSql, String targetTableName,
                                  List<ReplayDbCompareSqlColumn> targetResultColumns) { }

    private ReplayDatabaseComparisonCustomSqlCodec() { }

    public static String encodeColumns(ReplayDbCompareCustomSql definition) {
        if (definition == null) {
            return null;
        }
        try {
            if (definition.targetSql() == null) {
                return JSON.writeValueAsString(definition.resultColumns());
            }
            return JSON.writeValueAsString(new PairedSnapshot(PAIRED_FORMAT, definition.resultColumns(),
                    definition.targetSql(), definition.targetTableName(), definition.targetResultColumns()));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("自定义SQL结果字段编码失败", exception);
        }
    }

    public static ReplayDbCompareCustomSql decode(
            String registrationType, String sourceTableName, String sql, String resultColumnsJson) {
        if (!"CUSTOM_SQL".equals(registrationType)) {
            return null;
        }
        if (sourceTableName == null || sql == null || resultColumnsJson == null) {
            throw new IllegalStateException("自定义SQL快照不完整");
        }
        try {
            JsonNode root = JSON.readTree(resultColumnsJson);
            if (root.isArray()) {
                return new ReplayDbCompareCustomSql(sql, sourceTableName,
                        Arrays.asList(JSON.treeToValue(root, ReplayDbCompareSqlColumn[].class)));
            }
            if (!root.isObject() || !root.path("formatVersion").isInt()
                    || root.path("formatVersion").intValue() != PAIRED_FORMAT) {
                throw new IllegalStateException("不支持的自定义SQL快照格式");
            }
            PairedSnapshot pair = JSON.treeToValue(root, PairedSnapshot.class);
            if (pair.targetSql() == null) {
                throw new IllegalStateException("双 SQL 快照缺少目标库 SQL");
            }
            return new ReplayDbCompareCustomSql(sql, sourceTableName, pair.resultColumns(),
                    pair.targetSql(), pair.targetTableName(), pair.targetResultColumns());
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw new IllegalStateException("自定义SQL结果字段快照损坏", exception);
        }
    }
}
