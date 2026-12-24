package com.axonlink.ai.replay.dbcompare.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.web.multipart.MultipartFile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** BD's data-only export. SQL-looking lines are decoded in memory, never sent to JDBC. */
public final class BdTssBackfillScript {
    private static final String HEADER = "-- BD TSS BACKFILL V1";
    private static final String PREFIX = "SELECT '";
    private static final String SUFFIX = "' AS bd_tss_config;";
    private static final Set<String> FIELD_TYPES = Set.of("1", "2", "3", "4");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    public record Field(String name, String type, String memo, Long oldIndex, Long newIndex, boolean key) {}
    public record Entry(String sourceTableName, String comparisonCode, String configurationName, Integer partitionNum,
                        Integer sampleLimit, Integer maxPartitionNum, String origSql, String destSql, List<Field> fields) {}
    public record Identity(String sourceTableName, String comparisonCode) {
        boolean hasTableSubscript() {
            if (comparisonCode.equals(sourceTableName)) return true;
            if (!comparisonCode.startsWith(sourceTableName + "_")) return false;
            return comparisonCode.substring(sourceTableName.length() + 1).matches("[1-9][0-9]*");
        }
    }

    public record Row(int lineNumber, Identity identity, Entry entry, String error) {
        Row(int lineNumber, Entry entry) {
            this(lineNumber, new Identity(entry.sourceTableName(), entry.comparisonCode()), entry, null);
        }

        Row failed(String reason) {
            return new Row(lineNumber, identity, null, reason);
        }
    }

    private BdTssBackfillScript() {}

    public static List<Row> read(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择 BD 核对工作台导出的 TSS 配置脚本");
        var rows = new ArrayList<Row>();
        var occurrences = new HashMap<Identity, Integer>();
        try (var reader = new BufferedReader(new InputStreamReader(file.getInputStream(), StandardCharsets.UTF_8.newDecoder()))) {
            String header = reader.readLine();
            if (!(HEADER.equals(header) || ("\uFEFF" + HEADER).equals(header))) {
                throw new IllegalArgumentException("文件头无效，请使用 BD 核对工作台导出的 V1 脚本");
            }
            String line;
            int number = 1;
            while ((line = reader.readLine()) != null) {
                number++;
                if (line.isBlank()) continue;
                Row row = decode(line, number);
                rows.add(row);
                if (!blank(row.identity().sourceTableName()) && !blank(row.identity().comparisonCode())) {
                    occurrences.merge(row.identity(), 1, Integer::sum);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取 UTF-8 配置脚本");
        }
        if (rows.isEmpty()) throw new IllegalArgumentException("TSS 配置脚本没有配置记录");
        // Mark the first occurrence too. A later duplicate must not silently overwrite an earlier edit.
        return rows.stream().map(row -> row.error() == null && occurrences.getOrDefault(row.identity(), 0) > 1
                ? row.failed("同一来源表及配置标识在文件内重复，请只保留一条") : row).toList();
    }

    private static Row decode(String line, int number) {
        Identity identity = new Identity(null, null);
        if (line.length() <= PREFIX.length() + SUFFIX.length() || !line.startsWith(PREFIX) || !line.endsWith(SUFFIX)) {
            return new Row(number, identity, null, "配置行格式无效，请使用 BD 导出的原始数据行");
        }
        JsonNode data;
        try {
            byte[] payload = Base64.getDecoder().decode(line.substring(PREFIX.length(), line.length() - SUFFIX.length()));
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            data = JSON.readTree(json);
        } catch (IOException | IllegalArgumentException e) {
            return new Row(number, identity, null, "配置数据无法解码，请检查 Base64 和 UTF-8 JSON");
        }
        identity = new Identity(data.path("sourceTableName").textValue(), data.path("comparisonCode").textValue());
        Entry entry;
        try {
            entry = JSON.treeToValue(data, Entry.class);
        } catch (JsonMappingException e) {
            // Only expose property names and array indexes. Jackson messages can contain the SQL payload.
            StringBuilder path = new StringBuilder();
            for (var part : e.getPath()) {
                if (part.getIndex() >= 0) path.append('[').append(part.getIndex()).append(']');
                else if (part.getFieldName() != null && part.getFieldName().matches("[a-zA-Z_][a-zA-Z_0-9]{0,63}")) {
                    if (!path.isEmpty()) path.append('.');
                    path.append(part.getFieldName());
                }
            }
            return new Row(number, identity, null, "配置属性 " + path + " 缺失、类型错误或不受支持");
        } catch (IOException | IllegalArgumentException e) {
            return new Row(number, identity, null, "配置数据无效，请核对 BD 脚本版本和字段清单");
        }
        try {
            validate(entry);
            return new Row(number, entry);
        } catch (IllegalArgumentException e) {
            return new Row(number, identity, null, e.getMessage());
        }
    }

    private static void validate(Entry entry) {
        if (entry == null || blank(entry.sourceTableName())) throw new IllegalArgumentException("配置缺少来源表");
        if (blank(entry.comparisonCode())) throw new IllegalArgumentException("缺少配置标识");
        if (entry.configurationName() == null) throw new IllegalArgumentException("缺少配置名称");
        if (blank(entry.origSql())) throw new IllegalArgumentException("缺少源库 SQL");
        if (blank(entry.destSql())) throw new IllegalArgumentException("缺少目标库 SQL");
        if (entry.partitionNum() == null) throw new IllegalArgumentException("缺少读取分区数");
        if (entry.sampleLimit() == null) throw new IllegalArgumentException("缺少样本数");
        if (entry.maxPartitionNum() == null) throw new IllegalArgumentException("缺少最大 HASH 分区数");
        if (entry.fields() == null || entry.fields().isEmpty()) throw new IllegalArgumentException("缺少比对字段清单");
        var names = new HashSet<String>();
        for (Field field : entry.fields()) {
            if (field == null || blank(field.name()) || blank(field.type()))
                throw new IllegalArgumentException("存在不完整的字段配置");
            if (!FIELD_TYPES.contains(field.type())) throw new IllegalArgumentException("字段类型须为 1、2、3 或 4，请检查字段：" + field.name());
            if (containsNul(field.name(), field.memo())) throw new IllegalArgumentException("字段名或备注含有 NUL 字符");
            if (!names.add(field.name().trim().toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("配置内字段名重复：" + field.name());
        }
        if (containsNul(entry.sourceTableName(), entry.comparisonCode(), entry.configurationName(), entry.origSql(), entry.destSql()))
            throw new IllegalArgumentException("配置标识、名称或查询含有 NUL 字符");
    }

    private static boolean containsNul(String... values) {
        for (String value : values) {
            if (value != null && value.indexOf(0) >= 0) return true;
        }
        return false;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
