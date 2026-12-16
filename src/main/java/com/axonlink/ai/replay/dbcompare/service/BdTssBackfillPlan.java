package com.axonlink.ai.replay.dbcompare.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.parser.Lexer;
import com.alibaba.druid.sql.parser.SQLParserUtils;
import com.alibaba.druid.sql.parser.Token;
import com.axonlink.ai.replay.dbcompare.dto.BdTssProjection;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseColumnOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditDetailDraft;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareChangeType;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Computes changes against the exact configuration that the forward TSS generator would emit. */
final class BdTssBackfillPlan {
    private final ReplayBaseMetadataService metadata;
    private final ReplayDatabaseComparisonScopeCompiler scopes;
    private final ReplayDatabaseComparisonCustomSqlAnalyzer analyzer;

    BdTssBackfillPlan(ReplayBaseMetadataService metadata, ReplayDatabaseComparisonScopeCompiler scopes,
                      ReplayDatabaseComparisonCustomSqlAnalyzer analyzer) {
        this.metadata = metadata;
        this.scopes = scopes;
        this.analyzer = analyzer;
    }

    record Identity(String source, String code) {
        boolean hasTableSubscript() {
            if (code.equals(source)) return true;
            if (!code.startsWith(source + "_")) return false;
            return code.substring(source.length() + 1).matches("[1-9][0-9]*");
        }
    }

    /** customSql is populated when the incoming SQL requires a new native custom registration definition. */
    record Selection(List<ReplayDbCompareField> fields, ReplayDbCompareKeySelection key,
                     ReplayDbCompareCustomSql customSql, Long compareLimit) {}
    record Update(ReplayDbCompareRegistration current, BdTssBackfillScript.Entry entry,
                  BdTssProjection desired, Selection selection, String whereSql, int partition, String configurationName,
                  List<ReplayDbCompareAuditDetailDraft> details) {}

    Update prepare(ReplayDbCompareRegistration current, BdTssBackfillScript.Entry entry) {
        String whereSql = current.whereCondition() == null ? null : scopes.compile(current.whereCondition(),
                current.compareLimit(), metadata.inspectTable(current.sourceTableName()).columns()).whereSql();
        var projectionRow = withLegacyKeyOrder(current);
        var previous = ReplayDatabaseComparisonConfigScriptGenerator.tssProjection(projectionRow, whereSql);
        var desired = new BdTssProjection(entry.origSql(), entry.destSql(), entry.fields().stream()
                .map(f -> new BdTssProjection.Field(normalize(f.name()), f.type(), f.memo(), f.oldIndex(), f.newIndex(), f.key()))
                .toList());
        var details = new ArrayList<ReplayDbCompareAuditDetailDraft>();
        String rawName = new ReplayDbCompareConfigurationIdentity(
                current.sourceTableName(), entry.configurationName()).configurationName();
        String configurationName = rawName.isEmpty() ? "默认配置" : rawName;
        change(details, "configurationName", "配置名称", current.configurationName(), configurationName);
        int previousPartition = ReplayDatabaseComparisonConfigScriptGenerator.effectiveTssPartitionNum(current);
        change(details, "partitionNum", "读取分区数", previousPartition, entry.partitionNum());
        change(details, "sampleLimit", "样本数", current.sampleLimit(), entry.sampleLimit());
        change(details, "maxPartitionNum", "最大HASH分区数", current.maxPartitionNum(), entry.maxPartitionNum());
        change(details, "origSql", "BD 源侧查询", previous.origSql(), desired.origSql());
        change(details, "destSql", "BD 目标侧查询", previous.destSql(), desired.destSql());
        fieldChanges(details, previous.fields(), desired.fields());

        var selection = new Selection(current.fields(), current.comparisonKey(), null, current.compareLimit());
        boolean sqlChanged = !previous.origSql().equals(desired.origSql()) || !previous.destSql().equals(desired.destSql());
        if (sqlChanged || !names(previous).equals(names(desired)) || !keys(previous).equals(keys(desired))) {
            selection = select(projectionRow, whereSql, previous, desired, sqlChanged);
        } else if (current.customSql() != null && !details.isEmpty()) {
            // Recheck a changed registration even when only its settings changed. Keep its saved SQL and field order.
            select(projectionRow, whereSql, previous, desired, false);
        }
        int partition = entry.partitionNum() == previousPartition ? current.partitionNum() : entry.partitionNum();
        return new Update(current, entry, desired, selection, whereSql, partition, configurationName, List.copyOf(details));
    }

    /** Older limited registrations did not snapshot the physical PK order. Read it as version generation does. */
    ReplayDbCompareRegistration withLegacyKeyOrder(ReplayDbCompareRegistration row) {
        if (row.compareLimit() == null || row.comparisonKey() != null || !row.orderingPrimaryKeyNames().isEmpty()) return row;
        var snapshot = metadata.inspectTable(row.sourceTableName());
        if (snapshot == null || !snapshot.tableExists())
            throw new IllegalArgumentException("无法读取母库表的历史比对键顺序");
        var key = ReplayDatabaseComparisonKeys.choose(row.sourceTableName(), snapshot.keyOptions(), null, null);
        ReplayDatabaseComparisonKeys.requireFields(row.sourceTableName(), key,
                row.fields().stream().map(ReplayDbCompareField::columnName).toList());
        return row.withComparisonKey(key);
    }

    private Selection select(ReplayDbCompareRegistration current, String whereSql, BdTssProjection previous,
                             BdTssProjection desired, boolean sqlChanged) {
        List<String> names = names(desired);
        List<String> keys = keys(desired);
        if (keys.isEmpty()) throw new IllegalArgumentException("回补字段须包含完整的结果比对键");
        if (current.comparisonKey() != null
                && new HashSet<>(current.comparisonKey().columnNames()).equals(new HashSet<>(keys))) {
            keys = current.comparisonKey().columnNames();
        }
        // An unchanged explicit SELECT may omit a newly added field. Validate both projections in that case.
        if (!sqlChanged && current.customSql() == null && new HashSet<>(names(previous)).containsAll(names)) {
            var table = metadata.requireTableWithColumns(current.sourceTableName(), names);
            var available = table.columns().stream().collect(Collectors.toMap(c -> normalize(c.columnName()), Function.identity()));
            var fields = new ArrayList<ReplayDbCompareField>();
            for (String name : names) {
                ReplayBaseColumnOption column = available.get(name);
                if (column == null) throw new IllegalArgumentException("母库缺少回补字段：" + name);
                fields.add(new ReplayDbCompareField(column.columnName(), column.columnComment(),
                        column.ordinalPosition(), column.primaryKey(), fields.size() + 1));
            }
            var key = matchingKey(table.keyOptions(), current.comparisonKey(), keys);
            return new Selection(List.copyOf(fields), key, null, current.compareLimit());
        }

        var nativeProjection = ReplayDatabaseComparisonConfigScriptGenerator.nativeTssProjection(current, whereSql);
        var definition = current.customSql();
        var source = sideQuery("源库", desired.origSql(), previous.origSql(), nativeProjection.origSql(),
                definition == null ? null : definition.sql(), current.compareLimit());
        var target = sideQuery("目标库", desired.destSql(), previous.destSql(), nativeProjection.destSql(),
                definition == null ? null : definition.targetSql() == null ? definition.sql() : definition.targetSql(), current.compareLimit());
        if (!Objects.equals(source.limit(), target.limit()))
            throw new IllegalArgumentException("两侧查询的外层生成条数限制不一致，请在 BD 使用明确的两侧 SELECT 条件");
        var prepared = analyzer.prepare(source.sql(), source.sql().equals(target.sql()) ? null : target.sql(),
                names, keys, source.limit());
        source.verifyProjection("源库", names, keys, prepared.analysis());
        target.verifyProjection("目标库", names, keys, prepared.targetAnalysis() == null ? prepared.analysis() : prepared.targetAnalysis());
        if (!current.schemaName().equals(prepared.analysis().schemaName())
                || !current.sourceTableName().equals(prepared.analysis().sourceTableName()))
            throw new IllegalArgumentException("源查询的主表与登记的来源表不一致");
        return new Selection(prepared.fields(), prepared.comparisonKey(), prepared.definition(), source.limit());
    }

    private static ReplayDbCompareKeySelection matchingKey(List<ReplayBaseKeyOption> options,
                                                           ReplayDbCompareKeySelection current, List<String> keys) {
        Set<String> set = new HashSet<>(keys);
        return options.stream().filter(key -> key.columnNames().stream().map(BdTssBackfillPlan::normalize)
                        .collect(Collectors.toSet()).equals(set))
                .sorted(Comparator.comparing((ReplayBaseKeyOption key) -> current == null || !current.indexName().equals(key.indexName()))
                        .thenComparing(key -> !"PRIMARY_KEY".equals(key.indexType())).thenComparing(ReplayBaseKeyOption::indexName))
                .map(key -> new ReplayDbCompareKeySelection(key.indexName(), key.indexType(), key.columnNames()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("回补的比对键未匹配母库的一组完整主键或唯一索引"));
    }

    private static final Pattern TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");
    private static final Pattern SUBQUERY = Pattern.compile("(?is)^\\(\\s*(select\\b.*)\\)\\s*(?:(?:as\\s+)?[A-Za-z_][A-Za-z0-9_$]*)?$");

    record Query(String sql, Long limit, Map<String, String> labels, List<String> ordering) {
        Query(String sql, Long limit) {
            this(sql, limit, Map.of(), List.of());
        }

        void verifyProjection(String side, List<String> names, List<String> keys, ReplayDbCompareSqlAnalysis analysis) {
            if (labels.isEmpty()) return;
            if (!labels.keySet().equals(new HashSet<>(names))) {
                throw new IllegalArgumentException(side + " SQL：result_q 输出字段与回补字段清单不一致");
            }
            if (!ordering.isEmpty() && !ordering.equals(keys)) {
                throw new IllegalArgumentException(side + " SQL：result_q 限量排序须与比对键及其顺序一致");
            }
            for (var column : analysis.resultColumns()) {
                String label = labels.get(column.columnName());
                if (label != null && !label.equals(column.columnLabel())) {
                    throw new IllegalArgumentException(side + " SQL：result_q 引用的字段与内层结果列大小写不一致：" + column.columnName());
                }
            }
        }
    }

    private static Query sideQuery(String side, String incoming, String previous, String generated, String original, Long limit) {
        try {
            return query(incoming, previous, generated, original, limit);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(side + " SQL：" + e.getMessage(), e);
        }
    }

    static Query query(String incoming, String previous, String generated, String original, Long limit) {
        if (original != null && incoming.equals(previous) && previous.equals(generated)) return new Query(original, limit);
        // A terminator inside the SELECT may parse as a standalone query but is invalid in a BD FROM item.
        var lexer = SQLParserUtils.createLexer(incoming, DbType.postgresql);
        for (lexer.nextToken(); lexer.token() != Token.EOF; lexer.nextToken()) {
            if (lexer.token() == Token.SEMI || lexer.token() == Token.ERROR)
                throw new IllegalArgumentException("BD 查询片段包含无效的语句分隔符或 SQL 标记");
        }
        String value = incoming.strip();
        if (TABLE.matcher(value).matches()) return new Query("SELECT * FROM " + value, null);
        var match = SUBQUERY.matcher(value);
        if (!match.matches()) throw new IllegalArgumentException("BD 查询须为表名或带可选别名的单条 SELECT 子查询");
        String select = match.group(1);
        Query projection = generatedProjection(select);
        if (projection != null) return projection;
        return new Query(ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(select).sql(), null);
    }

    // The file can come from a different registration revision. Only unwrap Axon's column forwarding
    // and optional keyed limit. Keep the inner SQL text intact, including JOIN parentheses and literals.
    private static Query generatedProjection(String select) {
        Lexer lexer = SQLParserUtils.createLexer(select, DbType.postgresql);
        lexer.nextToken();
        if (!lexer.nextIf(Token.SELECT)) return null;
        Map<String, String> labels = new LinkedHashMap<>();
        do {
            if (!lexer.nextIfIdentifier("result_q") || !lexer.nextIf(Token.DOT)) return null;
            String label = columnToken(lexer);
            if (label == null) return null;
            String name = lexer.nextIf(Token.AS) ? columnToken(lexer) : label;
            if (!normalize(label).equals(name) || labels.put(name, label) != null) return null;
        } while (lexer.nextIf(Token.COMMA));
        if (!lexer.nextIf(Token.FROM) || lexer.token() != Token.LPAREN) return null;
        int start = lexer.pos();
        int depth = 1;
        while (depth > 0) {
            lexer.nextToken();
            if (lexer.token() == Token.EOF || lexer.token() == Token.ERROR) return null;
            if (lexer.token() == Token.LPAREN) depth++;
            if (lexer.token() == Token.RPAREN) depth--;
        }
        int end = lexer.pos() - 1;
        lexer.nextToken();
        lexer.nextIf(Token.AS);
        if (!lexer.nextIfIdentifier("result_q")) return null;
        List<String> ordering = new ArrayList<>();
        Long limit = null;
        if (lexer.nextIf(Token.ORDER)) {
            if (!lexer.nextIf(Token.BY)) throw unsupportedOuterQuery();
            do {
                String name = columnToken(lexer);
                if (name == null) throw unsupportedOuterQuery();
                ordering.add(name);
            } while (lexer.nextIf(Token.COMMA));
            if (!lexer.nextIf(Token.LIMIT) || lexer.token() != Token.LITERAL_INT) throw unsupportedOuterQuery();
            var count = new BigInteger(lexer.numberString());
            if (count.signum() <= 0 || count.compareTo(BigInteger.valueOf(ReplayDatabaseComparisonScopeCompiler.MAX_COMPARE_LIMIT)) > 0) {
                throw new IllegalArgumentException("result_q 外层 LIMIT 必须在 1 到 "
                        + ReplayDatabaseComparisonScopeCompiler.MAX_COMPARE_LIMIT + " 之间");
            }
            limit = count.longValue();
            lexer.nextToken();
        }
        if (lexer.token() != Token.EOF) throw unsupportedOuterQuery();
        String inner = select.substring(start, end);
        return new Query(ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(inner).sql(), limit, labels, ordering);
    }

    private static IllegalArgumentException unsupportedOuterQuery() {
        return new IllegalArgumentException("result_q 外层仅支持同名字段投影及按比对键排序的 LIMIT，请核对额外的筛选、关联或排序条件");
    }

    private static String columnToken(Lexer lexer) {
        String name;
        if (lexer.token() == Token.IDENTIFIER) {
            name = normalize(lexer.stringVal());
        } else if (lexer.token() == Token.LITERAL_ALIAS && lexer.stringVal().startsWith("\"")) {
            String quoted = lexer.stringVal();
            name = quoted.substring(1, quoted.length() - 1);
        } else {
            return null;
        }
        lexer.nextToken();
        return TABLE.matcher(name).matches() ? name : null;
    }

    private static List<String> names(BdTssProjection projection) {
        return projection.fields().stream().map(f -> normalize(f.name())).toList();
    }

    private static List<String> keys(BdTssProjection projection) {
        return projection.fields().stream().filter(BdTssProjection.Field::key).map(f -> normalize(f.name())).toList();
    }

    private static Map<String, BdTssProjection.Field> byName(List<BdTssProjection.Field> fields) {
        Map<String, BdTssProjection.Field> result = new LinkedHashMap<>();
        fields.forEach(f -> result.put(normalize(f.name()), f));
        return result;
    }

    private static void fieldChanges(List<ReplayDbCompareAuditDetailDraft> details, List<BdTssProjection.Field> before,
                                     List<BdTssProjection.Field> after) {
        var old = byName(before);
        for (var field : after) {
            var previous = old.remove(normalize(field.name()));
            if (previous == null || !previous.type().equals(field.type()) || !Objects.equals(previous.memo(), field.memo())
                    || !Objects.equals(previous.oldIndex(), field.oldIndex()) || !Objects.equals(previous.newIndex(), field.newIndex()) || previous.key() != field.key()) {
                details.add(new ReplayDbCompareAuditDetailDraft(previous == null ? ReplayDbCompareChangeType.ADD : ReplayDbCompareChangeType.MODIFY,
                        "bdField", "比对字段 " + field.name(), describe(previous), describe(field)));
            }
        }
        old.values().forEach(field -> details.add(new ReplayDbCompareAuditDetailDraft(ReplayDbCompareChangeType.DELETE,
                "bdField", "比对字段 " + field.name(), describe(field), null)));
        var oldOrder = before.stream().map(f -> normalize(f.name())).toList();
        var newOrder = after.stream().map(f -> normalize(f.name())).toList();
        if (!oldOrder.equals(newOrder) && new HashSet<>(oldOrder).equals(new HashSet<>(newOrder))) {
            details.add(new ReplayDbCompareAuditDetailDraft(ReplayDbCompareChangeType.REORDER, "comparisonOrder",
                    "字段顺序", String.join(", ", oldOrder), String.join(", ", newOrder)));
        }
    }

    private static String describe(BdTssProjection.Field f) {
        if (f == null) return null;
        return "%s，类型 %s，源位置 %s，目标位置 %s，%s，备注 %s".formatted(f.name(), f.type(),
                Objects.toString(f.oldIndex(), "未设置"), Objects.toString(f.newIndex(), "未设置"), f.key() ? "比对键" : "普通字段", Objects.toString(f.memo(), "未设置"));
    }

    private static void change(List<ReplayDbCompareAuditDetailDraft> details, String code, String label, Object old, Object value) {
        if (!Objects.equals(old, value)) details.add(new ReplayDbCompareAuditDetailDraft(ReplayDbCompareChangeType.MODIFY, code,
                label, Objects.toString(old, null), Objects.toString(value, null)));
    }

    private static String normalize(String value) { return value.trim().toLowerCase(Locale.ROOT); }
}
