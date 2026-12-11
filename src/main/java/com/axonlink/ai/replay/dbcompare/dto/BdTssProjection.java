package com.axonlink.ai.replay.dbcompare.dto;

import java.util.List;

/** The actual SQL fragments and field settings consumed by the TSS comparison engine. */
public record BdTssProjection(String origSql, String destSql, List<Field> fields) {
    public BdTssProjection {
        fields = List.copyOf(fields);
    }

    public record Field(String name, String type, String memo, Long oldIndex, Long newIndex, boolean key) { }
}
