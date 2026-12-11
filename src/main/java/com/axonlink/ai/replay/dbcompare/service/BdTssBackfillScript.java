package com.axonlink.ai.replay.dbcompare.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
    private record Identity(String table, String code) {}

    private BdTssBackfillScript() {}

    public static List<Entry> read(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请选择 BD 核对工作台导出的 TSS 配置脚本");
        var entries = new ArrayList<Entry>();
        var identities = new HashSet<Identity>();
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
                var entry = decode(line, number);
                var identity = new Identity(entry.sourceTableName(), entry.comparisonCode());
                if (!identities.add(identity)) throw invalid(number, "同一来源表及配置标识在文件内重复");
                entries.add(entry);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取 UTF-8 配置脚本");
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("TSS 配置脚本没有配置记录");
        return List.copyOf(entries);
    }

    private static Entry decode(String line, int number) {
        if (!line.startsWith(PREFIX) || !line.endsWith(SUFFIX)) throw invalid(number, "配置行格式无效");
        Entry entry;
        try {
            byte[] payload = Base64.getDecoder().decode(line.substring(PREFIX.length(), line.length() - SUFFIX.length()));
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            entry = JSON.readValue(json, Entry.class);
        } catch (IOException | IllegalArgumentException e) {
            throw invalid(number, "配置数据或字段类型无效");
        }
        if (entry == null || blank(entry.sourceTableName()) || blank(entry.comparisonCode()) || entry.configurationName() == null
                || blank(entry.origSql()) || blank(entry.destSql()) || entry.partitionNum() == null
                || entry.sampleLimit() == null || entry.maxPartitionNum() == null || entry.fields() == null || entry.fields().isEmpty()) {
            throw invalid(number, "配置标识、查询、分区、样本数或字段清单缺失");
        }
        var names = new HashSet<String>();
        for (Field field : entry.fields()) {
            if (field == null || blank(field.name()) || blank(field.type()))
                throw invalid(number, "存在不完整的字段配置");
            if (!FIELD_TYPES.contains(field.type())) throw invalid(number, "字段类型须为 1、2、3 或 4");
            if (containsNul(field.name(), field.memo())) throw invalid(number, "字段名或备注含有 NUL 字符");
            if (!names.add(field.name().trim().toLowerCase(Locale.ROOT))) throw invalid(number, "配置内字段名重复");
        }
        if (containsNul(entry.sourceTableName(), entry.comparisonCode(), entry.configurationName(), entry.origSql(), entry.destSql()))
            throw invalid(number, "配置标识、名称或查询含有 NUL 字符");
        return entry;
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

    private static IllegalArgumentException invalid(int number, String reason) {
        return new IllegalArgumentException("TSS 配置脚本第 " + number + " 行：" + reason);
    }
}
