package com.axonlink.ai.replay.dbcompare.dto;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/** BD-specific differences from Axon's generated projection, frozen with each Axon version. */
public record BdTssOverrides(Change<String> origSql, Change<String> destSql,
                             Map<String, Field> fields, Integer partitionNum) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public BdTssOverrides {
        fields = Collections.unmodifiableMap(new TreeMap<>(fields));
    }

    /** Keep an override only while the Axon value on which it was based still applies. */
    public record Change<T>(T baseline, T value) {
        static <T> Change<T> between(T baseline, T value) {
            return Objects.equals(baseline, value) ? null : new Change<>(baseline, value);
        }

        static <T> T effective(Change<T> change, T current) {
            return change != null && Objects.equals(change.baseline(), current) ? change.value() : current;
        }
    }

    public record Field(String type, Change<String> memo, Change<Long> oldIndex, Change<Long> newIndex) {
        static Field between(BdTssProjection.Field original, BdTssProjection.Field desired) {
            if (original.key() != desired.key()) {
                throw new IllegalArgumentException("回补字段的比对键与登记不一致");
            }
            String type = original.type().equals(desired.type()) ? null : desired.type();
            var memo = Change.between(original.memo(), desired.memo());
            var oldIndex = Change.between(original.oldIndex(), desired.oldIndex());
            var newIndex = Change.between(original.newIndex(), desired.newIndex());
            if (type == null && memo == null && oldIndex == null && newIndex == null) return null;
            return new Field(type, memo, oldIndex, newIndex);
        }

        BdTssProjection.Field apply(BdTssProjection.Field current) {
            return new BdTssProjection.Field(current.name(), type == null ? current.type() : type,
                    Change.effective(memo, current.memo()), Change.effective(oldIndex, current.oldIndex()),
                    Change.effective(newIndex, current.newIndex()), current.key());
        }
    }

    public static BdTssOverrides between(BdTssProjection original, BdTssProjection desired, Integer partitions) {
        Map<String, BdTssProjection.Field> incoming = new LinkedHashMap<>();
        for (var field : desired.fields()) {
            if (incoming.put(field.name().toLowerCase(Locale.ROOT), field) != null) {
                throw new IllegalArgumentException("回补文件包含重复字段");
            }
        }
        Map<String, Field> changed = new TreeMap<>();
        for (var field : original.fields()) {
            String name = field.name().toLowerCase(Locale.ROOT);
            var requested = incoming.remove(name);
            if (requested == null) throw new IllegalArgumentException("回补字段清单与登记不一致");
            var difference = Field.between(field, requested);
            if (difference != null) changed.put(name, difference);
        }
        if (!incoming.isEmpty()) throw new IllegalArgumentException("回补字段清单与登记不一致");
        var orig = Change.between(original.origSql(), desired.origSql());
        var dest = Change.between(original.destSql(), desired.destSql());
        Integer partition = Objects.equals(partitions, 1) ? null : partitions;
        if (orig == null && dest == null && changed.isEmpty() && partition == null) return null;
        return new BdTssOverrides(orig, dest, changed, partition);
    }

    public BdTssProjection apply(BdTssProjection current) {
        List<BdTssProjection.Field> resolved = current.fields().stream().map(field -> {
            Field change = fields.get(field.name().toLowerCase(Locale.ROOT));
            return change == null ? field : change.apply(field);
        }).toList();
        return new BdTssProjection(Change.effective(origSql, current.origSql()),
                Change.effective(destSql, current.destSql()), resolved);
    }

    public static String encode(BdTssOverrides value) {
        try {
            return value == null ? null : JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存 BD 回补设置", e);
        }
    }

    public static BdTssOverrides decode(String json) {
        try {
            return json == null ? null : JSON.readValue(json, BdTssOverrides.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("BD 回补设置数据无效", e);
        }
    }
}
