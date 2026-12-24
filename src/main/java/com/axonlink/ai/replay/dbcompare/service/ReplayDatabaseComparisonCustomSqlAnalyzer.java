package com.axonlink.ai.replay.dbcompare.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.SQLCurrentTimeExpr;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLExistsExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntervalExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLNotExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource.JoinType;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.dialect.postgresql.ast.stmt.PGSelectQueryBlock;
import com.alibaba.druid.sql.dialect.postgresql.visitor.PGASTVisitorAdapter;
import com.alibaba.druid.sql.parser.SQLParserUtils;
import com.alibaba.druid.sql.parser.Token;
import com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseMetadataSnapshot;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSqlDraft;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSqlDraftRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayBaseDataSourceRegistry;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonCustomSqlKeys.sqlIdentifier;

@Service
public class ReplayDatabaseComparisonCustomSqlAnalyzer {

    private static final int MAX_SQL_BYTES = 65_535;
    private static final int METADATA_TIMEOUT_SECONDS = 5;
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_$]*");
    private static final Pattern SCHEMA = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<JoinType> JOIN_TYPES = Set.of(JoinType.JOIN, JoinType.INNER_JOIN,
            JoinType.LEFT_OUTER_JOIN, JoinType.RIGHT_OUTER_JOIN, JoinType.FULL_OUTER_JOIN,
            JoinType.CROSS_JOIN, JoinType.COMMA, JoinType.NATURAL_JOIN, JoinType.NATURAL_INNER_JOIN,
            JoinType.NATURAL_LEFT_JOIN, JoinType.NATURAL_RIGHT_JOIN);
    private static final Set<JoinType> GROUPED_JOINS = Set.of(JoinType.JOIN, JoinType.INNER_JOIN, JoinType.LEFT_OUTER_JOIN);
    private static final Set<SQLBinaryOperator> SCALAR_COMPARISONS = Set.of(
            SQLBinaryOperator.Equality, SQLBinaryOperator.NotEqual, SQLBinaryOperator.LessThanOrGreater,
            SQLBinaryOperator.LessThan, SQLBinaryOperator.LessThanOrEqual,
            SQLBinaryOperator.GreaterThan, SQLBinaryOperator.GreaterThanOrEqual);
    private static final Set<String> AGGREGATES = Set.of("SUM", "COUNT", "AVG", "MIN", "MAX");
    private static final Set<String> FUNCTIONS = Set.of(
            "COALESCE", "NULLIF", "NVL", "CAST", "ROUND", "ABS",
            "TRUNC", "CEIL", "CEILING", "FLOOR", "CONCAT", "SUBSTR", "SUBSTRING", "TRIM", "LTRIM",
            "RTRIM", "UPPER", "LOWER", "LENGTH", "CHAR_LENGTH", "TO_CHAR", "TO_DATE", "TO_TIMESTAMP",
            "DATE_TRUNC", "EXTRACT");
    private static final Set<String> CAST_TYPES = Set.of(
            "smallint", "int2", "integer", "int", "int4", "bigint", "int8", "decimal", "numeric",
            "real", "float", "float4", "float8", "double precision", "char", "character", "varchar",
            "character varying", "text", "boolean", "bool", "date", "time", "timestamp", "timestamptz",
            "timetz", "interval");
    private static final Set<String> SESSION_KEYWORDS = Set.of(
            "CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "LOCALTIME", "LOCALTIMESTAMP",
            "CURRENT_USER", "SESSION_USER", "SYSTEM_USER", "USER", "CURRENT_ROLE", "CURRENT_SCHEMA", "CURRENT_CATALOG");
    private static final String TABLE_SQL = """
            SELECT pg_catalog.obj_description(c.oid) AS table_comment,
                   pg_catalog.pg_table_is_visible(c.oid) AS table_visible
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p')
            """;

    private final ReplayBaseDataSourceRegistry registry;
    private final ReplayDatabaseComparisonProperties properties;
    private final ReplayBaseMetadataService metadataService;
    private final ReplayDatabaseComparisonScopeCompiler scopeCompiler =
            new ReplayDatabaseComparisonScopeCompiler(new ReplayDatabaseComparisonConditionCodec());

    public ReplayDatabaseComparisonCustomSqlAnalyzer(
            ReplayBaseDataSourceRegistry registry,
            ReplayDatabaseComparisonProperties properties,
            ReplayBaseMetadataService metadataService) {
        this.registry = registry;
        this.properties = properties;
        this.metadataService = metadataService;
    }

    private enum Validation { REGISTRATION, STORED }

    public ReplayDbCompareSqlAnalysis analyze(String sql) {
        return inspect(parseSql(sql), Validation.REGISTRATION, false, List.of()).analysis();
    }

    private Inspection inspect(ParsedSql parsed, Validation validation, boolean paired, List<String> preferredKeys) {
        String schema = properties.getBaseSchema();
        if (schema == null || !SCHEMA.matcher(schema.trim()).matches()) {
            throw new ReplayBaseDatabaseUnavailableException("BASE 母库配置无效");
        }
        schema = schema.trim();
        try (Connection connection = registry.requireDataSource().getConnection()) {
            connection.setReadOnly(true);
            connection.setSchema(schema);
            String comment = null;
            for (String table : parsed.referencedTableNames()) {
                String tableComment = sourceTableComment(connection, schema, table);
                if (table.equals(parsed.sourceTableName())) comment = tableComment;
            }
            var outerNames = parsed.outerTables().stream().filter(table -> !table.grouped()).map(TableBinding::tableName);
            var lookupNames = parsed.lookupColumns().stream().flatMap(column -> column.tableNames().stream());
            var names = Stream.concat(outerNames, lookupNames).distinct().toList();
            var metadata = metadataService.inspectTables(connection, schema, names, METADATA_TIMEOUT_SECONDS);
            // PostgreSQL can bind a missing unqualified column to an outer row, even when EXPLAIN succeeds.
            for (var lookup : parsed.lookupColumns()) {
                boolean local = lookup.tableNames().stream().map(metadata::get)
                        .filter(table -> table != null && table.tableExists())
                        .anyMatch(table -> table.columns().stream().anyMatch(c -> c.columnName().equals(lookup.columnName())));
                if (!local) {
                    throw new IllegalArgumentException(lookup.description() + "的表 " + String.join("、", lookup.tableNames())
                            + " 中不存在字段 " + lookup.columnName() + "，请核对字段或用表别名限定");
                }
            }
            ReplayBaseMetadataSnapshot source = metadata.get(parsed.sourceTableName());
            if (source == null || !source.tableExists() || source.keyOptions().isEmpty()) {
                throw new IllegalArgumentException("来源表缺少有效主键或唯一索引：" + parsed.sourceTableName());
            }
            boolean registration = validation == Validation.REGISTRATION;
            var projections = ReplayDatabaseComparisonCustomSqlKeys.inspect(parsed, metadata, registration, paired);
            if (registration) explain(connection, parsed.sql());
            List<ReplayDbCompareSqlColumn> columns = resultColumns(connection, parsed.sql());
            var availableKeys = projections.resolveKeys(columns, preferredKeys, source.tableName());
            var analysis = new ReplayDbCompareSqlAnalysis(parsed.sql(), schema, parsed.sourceTableName(), comment,
                    columns, availableKeys.get(0).columnNames(), availableKeys);
            return new Inspection(analysis, projections);
        } catch (SQLException exception) {
            String state = exception.getSQLState();
            if (state != null && (state.startsWith("22")
                    || state.startsWith("42") && !"42501".equals(state))) {
                throw new IllegalArgumentException("SQL 在 BASE 母库校验失败，请检查字段、分组和函数是否有效");
            }
            throw new ReplayBaseDatabaseUnavailableException("BASE 母库 SQL 解析暂不可用，请检查连接、权限或查询超时");
        }
    }

    public AnalyzedQueries analyzePair(String sql, String targetSql) {
        return analyzePair(sql, targetSql, List.of(), Validation.REGISTRATION);
    }

    private AnalyzedQueries analyzePair(String sql, String targetSql, List<String> preferredKeys, Validation validation) {
        var sourceQuery = forSide("源库", () -> parseSql(sql));
        var targetQuery = forSide("目标库", () -> parseSql(targetSql));
        if (validation == Validation.REGISTRATION && !sourceQuery.sourceTableName().equals(targetQuery.sourceTableName())) {
            throw new IllegalArgumentException("源 SQL 和目标 SQL 主表不一致。源端主表 " + sourceQuery.sourceTableName()
                    + "，目标端主表 " + targetQuery.sourceTableName() + "。请检查两侧外层 FROM 首表");
        }
        var sourceSide = forSide("源库", () -> inspect(sourceQuery, validation, true, preferredKeys));
        var targetSide = forSide("目标库", () -> inspect(targetQuery, validation, true, preferredKeys));
        var source = sourceSide.analysis();
        var target = targetSide.analysis();
        var targetColumns = columnsByName(target);
        if (validation == Validation.REGISTRATION) {
            var sourceColumns = columnsByName(source);
            if (!sourceColumns.keySet().equals(targetColumns.keySet())) {
                throw new IllegalArgumentException("源 SQL 和目标 SQL 查询字段不一致，请核对结果列名或 AS 别名。源端独有 "
                        + difference(sourceColumns, targetColumns) + "，目标端独有 " + difference(targetColumns, sourceColumns));
            }
            for (var column : source.resultColumns()) {
                requireCompatibleTypes(column, targetColumns.get(column.columnName()));
            }
            var keys = source.keyOptions().stream().filter(option ->
                    ReplayDatabaseComparisonCustomSqlKeys.matchesSourceKey(target.keyOptions(), option.columnNames())).toList();
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("两侧最终结果列名或 AS 别名必须覆盖同一组完整主键或唯一索引");
            }
            return new AnalyzedQueries(source, target, source.resultColumns(), keys);
        }
        // Older registrations could explicitly compare a subset of matching columns from different tables.
        var common = source.resultColumns().stream().filter(column -> {
            var other = targetColumns.get(column.columnName());
            return other != null && compatibleTypes(column, other);
        }).toList();
        var eligible = sourceSide.projections().storedPairKeys(targetSide.projections(), common, preferredKeys,
                source.sourceTableName().equals(target.sourceTableName()));
        if (eligible.isEmpty()) {
            throw new IllegalArgumentException("两侧 SQL 没有同名且类型兼容的一组完整主键或唯一索引结果字段，"
                    + "请检查两侧结果列名或 AS 别名。源库候选：" + source.candidateKeyColumns()
                    + "，目标库候选：" + target.candidateKeyColumns());
        }
        return new AnalyzedQueries(source, target, common, eligible);
    }

    private record Inspection(ReplayDbCompareSqlAnalysis analysis,
                              ReplayDatabaseComparisonCustomSqlKeys.Projections projections) {}

    private static <T> T forSide(String side, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(side + " SQL：" + exception.getMessage(), exception);
        } catch (ReplayBaseDatabaseUnavailableException exception) {
            throw new ReplayBaseDatabaseUnavailableException(side + " SQL：" + exception.getMessage());
        }
    }

    private static Map<String, ReplayDbCompareSqlColumn> columnsByName(ReplayDbCompareSqlAnalysis analysis) {
        Map<String, ReplayDbCompareSqlColumn> columns = new LinkedHashMap<>();
        analysis.resultColumns().forEach(column -> columns.put(column.columnName(), column));
        return columns;
    }

    private static List<String> difference(Map<String, ReplayDbCompareSqlColumn> left,
                                           Map<String, ReplayDbCompareSqlColumn> right) {
        return left.keySet().stream().filter(name -> !right.containsKey(name)).limit(12).toList();
    }

    private static void requireCompatibleTypes(ReplayDbCompareSqlColumn source, ReplayDbCompareSqlColumn target) {
        if (!compatibleTypes(source, target)) {
            throw new IllegalArgumentException("结果字段 " + source.columnName() + " 类型不兼容，源库 " + source.dataType()
                    + "，目标库 " + target.dataType() + "，请统一两侧 SQL 的输出类型");
        }
    }

    private static boolean compatibleTypes(ReplayDbCompareSqlColumn left, ReplayDbCompareSqlColumn right) {
        String type = typeFamily(left.dataType());
        return !type.isEmpty() && type.equals(typeFamily(right.dataType()));
    }

    private static String typeFamily(String dataType) {
        if (dataType == null) return "";
        String type = dataType.strip().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "smallint", "integer", "bigint", "int", "int2", "int4", "int8", "numeric", "decimal",
                    "real", "float", "float4", "float8", "double precision" -> "numeric";
            case "char", "character", "bpchar", "varchar", "character varying", "varchar2", "nvarchar2", "text" -> "text";
            case "bool", "boolean" -> "boolean";
            case "timestamp without time zone" -> "timestamp";
            case "timestamp with time zone" -> "timestamptz";
            case "time without time zone" -> "time";
            case "time with time zone" -> "timetz";
            default -> type;
        };
    }

    public PreparedSql prepare(String sql, List<String> fieldNames,
                               List<String> resultKeyColumns, Long compareLimit) {
        return prepare(sql, null, fieldNames, resultKeyColumns, compareLimit);
    }

    public PreparedSql prepare(String sql, String targetSql, List<String> fieldNames,
                               List<String> resultKeyColumns, Long compareLimit) {
        return prepare(sql, targetSql, fieldNames, resultKeyColumns, compareLimit, Validation.REGISTRATION);
    }

    /** Only for the saved definition read from the registration store, never a user-supplied draft. */
    PreparedSql prepareStored(ReplayDbCompareCustomSql definition, List<String> fields, List<String> keys, Long limit) {
        return prepare(definition.sql(), definition.targetSql(), fields, keys, limit, Validation.STORED);
    }

    private PreparedSql prepare(String sql, String targetSql, List<String> fieldNames,
                                List<String> resultKeyColumns, Long compareLimit, Validation validation) {
        scopeCompiler.compile(null, compareLimit, List.of());
        if (compareLimit != null) {
            checkLegacyLimit(sql, targetSql == null ? "" : "源库 ");
            if (targetSql != null) checkLegacyLimit(targetSql, "目标库 ");
        }
        List<String> selected = selectedNames(fieldNames, "至少选择一个比对字段");
        List<String> keys = selectedNames(resultKeyColumns, "至少选择一个结果比对键");
        if (!selected.containsAll(keys)) {
            throw new IllegalArgumentException("结果比对键必须包含在所选比对字段中");
        }
        var queries = targetSql == null ? AnalyzedQueries.shared(inspect(parseSql(sql), validation, false, keys).analysis())
                : analyzePair(sql, targetSql, keys, validation);
        if (!ReplayDatabaseComparisonCustomSqlKeys.matchesSourceKey(queries.keyOptions(), keys)) {
            throw new IllegalArgumentException(queries.target() == null ? "结果比对键必须选择来源表一组完整主键或唯一索引字段"
                    : "所选结果比对键 " + keys + " 必须是两侧同名、类型兼容的一组完整主键或唯一索引字段");
        }
        var columns = columnsByName(queries.source());
        var targetColumns = queries.target() == null ? Map.<String, ReplayDbCompareSqlColumn>of() : columnsByName(queries.target());
        List<ReplayDbCompareField> fields = new ArrayList<>();
        for (String name : selected) {
            ReplayDbCompareSqlColumn column = columns.get(name);
            if (column == null) {
                throw new IllegalArgumentException((queries.target() == null ? "" : "源库 ") + "SQL 结果字段不存在：" + name);
            }
            if (queries.target() != null) {
                var targetColumn = targetColumns.get(name);
                if (targetColumn == null) throw new IllegalArgumentException("目标库 SQL 结果字段不存在：" + name);
                requireCompatibleTypes(column, targetColumn);
            }
            fields.add(new ReplayDbCompareField(name, column.columnLabel(), column.ordinalPosition(),
                    false, fields.size() + 1, null, true));
        }
        return new PreparedSql(queries.source(), queries.target(), fields,
                new ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", keys));
    }

    private static void checkLegacyLimit(String sql, String side) {
        ParsedSql parsed;
        try {
            parsed = parseSql(sql);
        } catch (IllegalArgumentException exception) {
            if (side.isEmpty()) throw exception;
            throw new IllegalArgumentException(side + "SQL：" + exception.getMessage(), exception);
        }
        if (parsed.select().getLimit() != null || parsed.query().getLimit() != null) {
            throw new IllegalArgumentException(side + "SQL LIMIT 不能同时与独立比对条数配置使用，请先将历史范围带入 SQL");
        }
    }

    public ReplayDbCompareCustomSqlDraft prepareDraft(ReplayDbCompareCustomSqlDraftRequest request) {
        ParsedSql parsed = parseSql(request.sql());
        if (request.compareLimit() == null) {
            return new ReplayDbCompareCustomSqlDraft(parsed.sql(), parsed.sourceTableName());
        }
        var limit = new SQLLimit(new SQLIntegerExpr(request.compareLimit()));
        validateLimit(limit);
        if (parsed.select().getLimit() != null || parsed.query().getLimit() != null) {
            throw new IllegalArgumentException("SQL 已有 LIMIT，无法自动带入历史范围，请先修正 SQL 后重试");
        }
        if (parsed.query() instanceof PGSelectQueryBlock pg
                && pg.getDistinctOn() != null && !pg.getDistinctOn().isEmpty()) {
            throw new IllegalArgumentException("DISTINCT ON 的行选择依赖原排序，无法自动带入历史范围，请修改 SQL 后重试");
        }
        List<String> keys = selectedNames(request.resultKeyColumns(), "历史范围缺少完整结果比对键");
        Map<String, String> labels = new LinkedHashMap<>();
        for (ReplayDbCompareSqlColumn column : request.resultColumns()) {
            String name = canonicalColumnName(column.columnLabel());
            if (!name.equals(column.columnName()) || labels.putIfAbsent(name, column.columnLabel()) != null) {
                throw new IllegalArgumentException("历史范围的结果字段标签无效或重复，请重新解析 SQL");
            }
        }
        SQLOrderBy orderBy = new SQLOrderBy();
        for (String key : keys) {
            String label = labels.get(key);
            if (label == null) {
                throw new IllegalArgumentException("历史范围的结果比对键缺少字段标签：" + key);
            }
            orderBy.addItem(new SQLIdentifierExpr("\"" + label.replace("\"", "\"\"") + "\""));
        }
        // Legacy execution ordered the projected result by keys, independently of the query's own ORDER BY.
        if (parsed.preserveSqlText()) {
            String ordered = originalSqlText(parsed.sql(), true) + "\n" + SQLUtils.toSQLString(orderBy, DbType.postgresql)
                    + "\n" + SQLUtils.toSQLString(limit, DbType.postgresql);
            return new ReplayDbCompareCustomSqlDraft(parseSql(ordered).sql(), parsed.sourceTableName());
        }
        parsed.select().setOrderBy(null);
        parsed.query().setOrderBy(orderBy);
        parsed.query().setLimit(limit);
        ParsedSql prepared = parseSql(SQLUtils.toSQLString(parsed.select(), DbType.postgresql));
        return new ReplayDbCompareCustomSqlDraft(prepared.sql(), prepared.sourceTableName());
    }

    static ParsedSql parseSql(String sql) {
        requireSqlSize(sql);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(sql.trim(), DbType.postgresql);
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("SQL 语法无法解析，请检查 SELECT 查询");
        }
        if (statements.size() != 1 || !(statements.get(0) instanceof SQLSelectStatement statement)) {
            throw new IllegalArgumentException("仅支持一条 SELECT 查询");
        }
        SQLSelect select = statement.getSelect();
        if (select.getWithSubQuery() != null || !(select.getQuery() instanceof SQLSelectQueryBlock query)) {
            throw new IllegalArgumentException("暂不支持 WITH、UNION 或子查询");
        }
        validateClauses(select, query, true);
        Set<SQLSelect> allowedSubqueries = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> filterTables = new LinkedHashSet<>();
        Set<LookupColumn> lookupColumns = new LinkedHashSet<>();
        forEachWhereLeaf(query.getWhere(), leaf -> {
            if (leaf instanceof SQLExistsExpr exists) collectWhereExists(exists, allowedSubqueries, filterTables, lookupColumns);
        });
        boolean containsJoin = query.getFrom() instanceof SQLJoinTableSource || allowedSubqueries.stream()
                .anyMatch(subquery -> subquery.getQueryBlock().getFrom() instanceof SQLJoinTableSource);
        // Only the grouped IN can have GROUP BY here. Outer JOIN subqueries are added below.
        boolean groupedIn = allowedSubqueries.stream().anyMatch(subquery -> subquery.getQueryBlock().getGroupBy() != null);
        SQLSelectQueryBlock projectionQuery;
        List<TableBinding> outerTables;
        if (query.getFrom() instanceof SQLSubqueryTableSource derived) {
            outerTables = List.of(numberedSource(query, derived));
            allowedSubqueries.add(derived.getSelect());
            projectionQuery = derived.getSelect().getQueryBlock();
        } else {
            outerTables = tableBindings(query, containsJoin, allowedSubqueries);
            projectionQuery = query;
        }
        boolean preserveSqlText = containsJoin || groupedIn || projectionQuery != query;
        Set<String> referencedTables = new LinkedHashSet<>();
        outerTables.forEach(table -> referencedTables.add(table.tableName()));
        referencedTables.addAll(filterTables);
        lookupColumns.forEach(column -> referencedTables.addAll(column.tableNames()));
        statement.accept(new PGASTVisitorAdapter() {
            @Override
            public void preVisit(SQLObject object) {
                if (object instanceof SQLSelect nested && nested != select && !allowedSubqueries.contains(nested)) {
                    throw new IllegalArgumentException("子查询仅支持外层 WHERE 的 EXISTS/NOT EXISTS、其内部 WHERE 的单值日期比较或分组计数 IN、JOIN 右侧的单层分组汇总，以及单层 ROW_NUMBER 分组取首行");
                }
                if (object instanceof SQLVariantRefExpr) {
                    throw new IllegalArgumentException("SQL 不支持参数占位符");
                }
                if (groupedIn && object instanceof SQLExprTableSource source
                        && source.getColumnsDirect() != null && !source.getColumnsDirect().isEmpty()) {
                    throw new IllegalArgumentException("分组 IN 的基础表不支持列别名列表，请按实际字段分组");
                }
                if (object instanceof SQLMethodInvokeExpr function) {
                    String name = function.getMethodName().toUpperCase(Locale.ROOT);
                    // TO_TIMESTAMP is not on BD's read-only function list.
                    if (groupedIn && "TO_TIMESTAMP".equals(name)) {
                        throw new IllegalArgumentException("分组 IN 筛选暂不支持 TO_TIMESTAMP");
                    }
                    if ("ROW_NUMBER".equals(name)) {
                        validateRowNumber(function, projectionQuery, outerTables.get(0).qualifier());
                    } else if (function.getOwner() != null || !(FUNCTIONS.contains(name) || AGGREGATES.contains(name))) {
                        String hint = name.length() <= 100 && IDENTIFIER.matcher(name.toLowerCase(Locale.ROOT)).matches()
                                ? "：" + name : "";
                        throw new IllegalArgumentException("SQL 包含未支持的函数" + hint);
                    } else if (function instanceof SQLAggregateExpr aggregate
                            && (aggregate.getOver() != null || aggregate.getOverRef() != null)) {
                        throw new IllegalArgumentException("暂不支持窗口函数：" + name);
                    }
                }
                if (object instanceof SQLCurrentTimeExpr
                        || object instanceof SQLIdentifierExpr identifier
                        && SESSION_KEYWORDS.contains(identifier.getName().toUpperCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("SQL 仅支持约定的纯内置函数");
                }
                if (object instanceof SQLCastExpr cast
                        && !CAST_TYPES.contains(cast.getDataType().getName().toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("CAST 仅支持内置基础类型");
                }
            }
        });
        for (SQLSelectItem item : query.getSelectList()) {
            if (item.getAlias() == null && !(item.getExpr() instanceof SQLIdentifierExpr)
                    && !(item.getExpr() instanceof SQLPropertyExpr) && !(item.getExpr() instanceof SQLAllColumnExpr)) {
                throw new IllegalArgumentException("计算列和聚合列必须设置明确的英文别名");
            }
        }
        statement.setAfterSemi(false);
        String normalized = preserveSqlText ? originalSqlText(sql, false) : SQLUtils.toSQLString(statement, DbType.postgresql).trim();
        requireSqlSize(normalized);
        return new ParsedSql(normalized, outerTables, query, projectionQuery, referencedTables, lookupColumns,
                select, containsJoin, preserveSqlText);
    }

    // Druid can drop parentheses from "a CROSS JOIN (b RIGHT JOIN c ...)" and change the result rows.
    // Keep validated JOIN and grouped IN text intact, stripping statement terminators using SQL tokens, never string splitting.
    private static String originalSqlText(String sql, boolean removeOuterOrderBy) {
        var lexer = SQLParserUtils.createLexer(sql, DbType.postgresql);
        int start = 0;
        int end = -1;
        int depth = 0;
        for (lexer.nextToken(); lexer.token() != Token.EOF; lexer.nextToken()) {
            Token token = lexer.token();
            if (token == Token.ERROR) throw new IllegalArgumentException("无法识别查询中的 SQL 标记");
            if (token == Token.SEMI) {
                if (end >= 0) break;
                start = lexer.pos();
                continue;
            }
            if (removeOuterOrderBy && depth == 0 && token == Token.ORDER) break;
            if (token == Token.LPAREN) depth++;
            if (token == Token.RPAREN) depth--;
            end = lexer.pos();
        }
        if (end <= start) throw new IllegalArgumentException("未找到有效的查询");
        return sql.substring(start, end).trim();
    }

    private static List<TableBinding> tableBindings(SQLSelectQueryBlock query, boolean traceResultKeys,
                                                     Set<SQLSelect> allowedSubqueries) {
        List<TableBinding> bindings = new ArrayList<>();
        collectTables(query.getFrom(), traceResultKeys, bindings, allowedSubqueries);
        return bindings;
    }

    private static void collectTables(SQLTableSource from, boolean traceResultKeys, List<TableBinding> bindings,
                                      Set<SQLSelect> allowedSubqueries) {
        if (from instanceof SQLJoinTableSource join) {
            if (!JOIN_TYPES.contains(join.getJoinType()) || join.isAsof() || join.isGlobal()) {
                throw new IllegalArgumentException("请使用标准 JOIN 或逗号关联基础表");
            }
            // Druid 1.2.24 reads the keyword in "a NATURAL LEFT JOIN b" as the alias of a.
            if (join.getCondition() == null && join.getUsing().isEmpty()
                    && join.getJoinType() != JoinType.COMMA && join.getJoinType() != JoinType.CROSS_JOIN
                    && "natural".equalsIgnoreCase(join.getLeft().getAlias())) {
                join.getLeft().setAlias(null);
                join.setNatural(true);
            }
            if (traceResultKeys && join.getAlias() != null) {
                throw new IllegalArgumentException("请分别给外层 JOIN 的基础表设置别名，以便识别登记表的结果键");
            }
            collectTables(join.getLeft(), traceResultKeys, bindings, allowedSubqueries);
            if (traceResultKeys && join.getRight() instanceof SQLSubqueryTableSource derived) {
                bindings.add(groupedJoin(join, derived));
                allowedSubqueries.add(derived.getSelect());
            } else {
                collectTables(join.getRight(), traceResultKeys, bindings, allowedSubqueries);
            }
            return;
        }
        bindings.add(physicalTable(from, traceResultKeys));
    }

    private static TableBinding physicalTable(SQLTableSource from, boolean traceResultKeys) {
        if (!(from instanceof SQLExprTableSource source)
                || !(source.getExpr() instanceof SQLIdentifierExpr identifier)
                || source.getSampling() != null || source.getPartitionSize() != 0
                || traceResultKeys && source.getColumnsDirect() != null && !source.getColumnsDirect().isEmpty()) {
            throw new IllegalArgumentException("FROM 首表须为不带 Schema 的基础表，JOIN 右侧可用基础表或分组汇总子查询，列别名请写在 SELECT 中");
        }
        String name = SQLUtils.normalize(identifier.getName());
        String table = name.toLowerCase(Locale.ROOT);
        if (!IDENTIFIER.matcher(table).matches() || table.length() > 256
                || identifier.getName().startsWith("\"") && !name.equals(table)) {
            throw new IllegalArgumentException("来源表必须使用普通小写表名");
        }
        String qualifier = source.getAlias() == null ? table : sqlIdentifier(source.getAlias());
        return new TableBinding(table, qualifier, Set.of(), Set.of());
    }

    // The outer query filters the generated sequence, even when its name also exists on the base table.
    // Retain both levels for execution, but resolve the table and validate the window against the inner input.
    private static TableBinding numberedSource(SQLSelectQueryBlock outer, SQLSubqueryTableSource derived) {
        SQLSelect select = derived.getSelect();
        if (derived.getAlias() == null || !derived.getColumns().isEmpty() || select.getWithSubQuery() != null
                || !(select.getQuery() instanceof SQLSelectQueryBlock inner)
                || !(inner.getFrom() instanceof SQLExprTableSource)
                || inner.getDistionOption() != 0 || inner.getGroupBy() != null
                || inner.getOrderBy() != null || select.getOrderBy() != null
                || outer.getDistionOption() != 0 || outer.getGroupBy() != null) {
            throw new IllegalArgumentException("FROM 子查询仅支持单张基础表用 ROW_NUMBER 分组取首行，请设置子查询别名");
        }
        validateClauses(select, inner, false);
        var base = physicalTable(inner.getFrom(), true);
        String sequence = null;
        Set<String> outputs = new HashSet<>();
        for (var item : inner.getSelectList()) {
            String name;
            if (item.getExpr() instanceof SQLAggregateExpr row && "ROW_NUMBER".equalsIgnoreCase(row.getMethodName())) {
                if (sequence != null || item.getAlias() == null) {
                    throw new IllegalArgumentException("FROM 子查询仅支持一个带别名的 ROW_NUMBER 序号列");
                }
                sequence = sqlIdentifier(item.getAlias());
                name = sequence;
            } else {
                name = forwardedColumn(item, base.qualifier());
            }
            if (!outputs.add(name)) throw new IllegalArgumentException("FROM 子查询的结果字段名重复：" + name);
        }
        String alias = sqlIdentifier(derived.getAlias());
        if (sequence == null || !(outer.getWhere() instanceof SQLBinaryOpExpr condition)
                || condition.getOperator() != SQLBinaryOperator.Equality
                || !sequence.equals(localColumn(condition.getLeft(), alias))
                || !(condition.getRight() instanceof SQLIntegerExpr number) || !"1".equals(number.getNumber().toString())) {
            throw new IllegalArgumentException("FROM 子查询须用 ROW_NUMBER 分组编号，外层 WHERE 仅支持序号列 = 1");
        }
        for (var item : outer.getSelectList()) {
            String name = forwardedColumn(item, alias);
            if (!outputs.contains(name)) throw new IllegalArgumentException("ROW_NUMBER 子查询未输出字段：" + name);
        }
        return base;
    }

    private static String forwardedColumn(SQLSelectItem item, String qualifier) {
        String message = "ROW_NUMBER 分组取首行时，其余字段只能从当前表直接选取并保留原字段名";
        String name = physicalColumn(item.getExpr(), qualifier, message);
        if (item.getAlias() != null && !name.equals(sqlIdentifier(item.getAlias()))) {
            throw new IllegalArgumentException(message);
        }
        return name;
    }

    // Authorize this SELECT only. Nested SELECTs and every function are still checked by the whole-tree visitor.
    private static TableBinding groupedJoin(SQLJoinTableSource join, SQLSubqueryTableSource derived) {
        SQLSelect select = derived.getSelect();
        if (!GROUPED_JOINS.contains(join.getJoinType()) || join.isNatural() || join.getCondition() == null
                || !join.getUsing().isEmpty() || derived.getAlias() == null || !derived.getColumns().isEmpty()) {
            throw new IllegalArgumentException("分组子查询请使用 LEFT JOIN 或 INNER JOIN，设置表别名并用 ON 关联");
        }
        if (select.getWithSubQuery() != null || !(select.getQuery() instanceof SQLSelectQueryBlock query)
                || !(query.getFrom() instanceof SQLExprTableSource) || query.getDistionOption() != 0
                || query.getOrderBy() != null || select.getOrderBy() != null) {
            throw new IllegalArgumentException("JOIN 子查询仅支持从单张基础表分组汇总，不支持 WITH、UNION、排序或 DISTINCT");
        }
        validateClauses(select, query, false);
        var base = physicalTable(query.getFrom(), true);
        var group = query.getGroupBy();
        if (group == null || group.getItems().isEmpty() || group.isWithCube() || group.isWithRollUp()
                || group.isDistinct() || group.getHaving() != null) {
            throw new IllegalArgumentException("JOIN 子查询须按基础表字段 GROUP BY 汇总，不支持 HAVING 或小计");
        }
        Set<String> keys = new HashSet<>();
        for (var expression : group.getItems()) keys.add(groupColumn(expression, base.qualifier()));
        Set<String> outputs = new HashSet<>();
        Set<String> aggregates = new HashSet<>();
        for (var item : query.getSelectList()) {
            String alias = item.getAlias() == null ? null : sqlIdentifier(item.getAlias());
            if (item.getExpr() instanceof SQLAggregateExpr aggregate
                    && AGGREGATES.contains(aggregate.getMethodName().toUpperCase(Locale.ROOT))) {
                if (alias == null) throw new IllegalArgumentException("JOIN 子查询的汇总列须通过 AS 指定别名");
                aggregates.add(alias);
            } else {
                String name = groupColumn(item.getExpr(), base.qualifier());
                if (!keys.contains(name)) throw new IllegalArgumentException("JOIN 子查询中未分组的字段须先汇总：" + name);
                if (alias == null) alias = name;
            }
            if (!outputs.add(alias)) throw new IllegalArgumentException("JOIN 子查询的结果字段名重复：" + alias);
        }
        if (aggregates.isEmpty()) throw new IllegalArgumentException("JOIN 子查询须包含带别名的 SUM、COUNT、AVG、MIN 或 MAX");
        return new TableBinding(base.tableName(), sqlIdentifier(derived.getAlias()),
                Set.copyOf(outputs), Set.copyOf(aggregates));
    }

    private static String groupColumn(SQLExpr expression, String qualifier) {
        return physicalColumn(expression, qualifier, "JOIN 子查询只可返回分组字段和带别名的汇总列");
    }

    // A BD sequence is an output expression. Its window refers to input columns, even when
    // a different SELECT item reuses one of their names as an alias.
    private static void validateRowNumber(SQLMethodInvokeExpr function, SQLSelectQueryBlock query, String qualifier) {
        if (!(function instanceof SQLAggregateExpr row) || row.getOwner() != null
                || !(row.getParent() instanceof SQLSelectItem item) || item.getParent() != query
                || item.getExpr() != row || item.getAlias() == null || !row.getArguments().isEmpty()
                || row.getOption() != null || row.getFilter() != null || row.getKeep() != null
                || row.getOrderBy() != null || row.getLimit() != null || row.isWithinGroup()
                || row.isIgnoreNulls() || row.isRespectNulls() || row.getOverRef() != null) {
            throw new IllegalArgumentException("ROW_NUMBER() 仅支持在主查询 SELECT 中直接输出并指定结果别名");
        }
        var window = row.getOver();
        if (window == null || window.getPartitionBy().isEmpty() || window.getOrderBy() == null
                || window.getOrderBy().getItems().isEmpty() || window.getOrderBy().isSiblings()
                || window.getWindowingType() != null || window.isExcludeCurrentRow() || window.getOf() != null
                || window.getClusterBy() != null || window.getDistributeBy() != null || window.getSortBy() != null) {
            throw new IllegalArgumentException("ROW_NUMBER() 仅支持 OVER (PARTITION BY 主表字段 ORDER BY 主表字段)");
        }
        for (var column : window.getPartitionBy()) {
            physicalColumn(column, qualifier, "ROW_NUMBER 的 PARTITION BY 只能引用主表字段");
        }
        for (var order : window.getOrderBy().getItems()) {
            if (order.getCollate() != null || order.getOpclass() != null) {
                throw new IllegalArgumentException("ROW_NUMBER 的 ORDER BY 不支持额外的排序规则或运算符");
            }
            physicalColumn(order.getExpr(), qualifier, "ROW_NUMBER 的 ORDER BY 只能引用主表字段");
        }
    }

    private static String physicalColumn(SQLExpr expression, String qualifier, String error) {
        String column = localColumn(expression, qualifier);
        if (column == null) throw new IllegalArgumentException(error);
        return column;
    }

    private static String localColumn(SQLExpr expression, String qualifier) {
        if (expression instanceof SQLIdentifierExpr id) return sqlIdentifier(id.getName());
        if (expression instanceof SQLPropertyExpr property && property.getOwner() instanceof SQLIdentifierExpr owner
                && qualifier.equals(sqlIdentifier(owner.getName()))
                && !"*".equals(property.getName())) {
            return sqlIdentifier(property.getName());
        }
        return null;
    }

    /** Follow boolean connectors only. Never grant permission to a SELECT buried in another expression. */
    private static void forEachWhereLeaf(SQLExpr expression, Consumer<SQLExpr> visit) {
        if (expression instanceof SQLBinaryOpExpr binary && booleanConnector(binary.getOperator())) {
            forEachWhereLeaf(binary.getLeft(), visit);
            forEachWhereLeaf(binary.getRight(), visit);
        } else if (expression instanceof SQLBinaryOpExprGroup group && booleanConnector(group.getOperator())) {
            for (SQLExpr item : group.getItems()) forEachWhereLeaf(item, visit);
        } else if (expression instanceof SQLNotExpr not) {
            if (not.getExpr() instanceof SQLInSubQueryExpr)
                throw new IllegalArgumentException("暂不支持 NOT IN 子查询，请使用正向的分组 IN 条件");
            forEachWhereLeaf(not.getExpr(), visit);
        } else if (expression != null) {
            visit.accept(expression);
        }
    }

    private static void collectWhereExists(SQLExistsExpr exists, Set<SQLSelect> allowed, Set<String> tables,
                                           Set<LookupColumn> lookupColumns) {
        SQLSelect nested = exists.getSubQuery();
        if (nested == null || nested.getWithSubQuery() != null
                || !(nested.getQuery() instanceof SQLSelectQueryBlock query)) {
            throw new IllegalArgumentException("EXISTS 内层仅支持基础表 SELECT 关联查询");
        }
        validateClauses(nested, query, false);
        if (query.getDistionOption() != 0 || query.getGroupBy() != null
                || query.getOrderBy() != null || nested.getOrderBy() != null
                || query.getSelectList().size() != 1) {
            throw new IllegalArgumentException("EXISTS 内层仅支持 SELECT 1 或 SELECT *，不支持分组、排序或 DISTINCT");
        }
        SQLSelectItem projection = query.getSelectItem(0);
        if (projection.getAlias() != null || !oneOrStar(projection.getExpr())) {
            throw new IllegalArgumentException("EXISTS 内层仅支持无别名的 SELECT 1 或 SELECT *");
        }
        tableBindings(query, false, allowed).forEach(table -> tables.add(table.tableName()));
        allowed.add(nested);
        // Identity matters: a matching COUNT elsewhere in the predicate is still forbidden.
        Set<SQLAggregateExpr> counts = Collections.newSetFromMap(new IdentityHashMap<>());
        forEachWhereLeaf(query.getWhere(), leaf -> {
            if (leaf instanceof SQLInSubQueryExpr in) counts.add(collectGroupedIn(in, allowed, tables, lookupColumns));
            else collectDateLookup(leaf, allowed, lookupColumns);
        });
        nested.accept(new PGASTVisitorAdapter() {
            @Override public void preVisit(SQLObject object) {
                if (object instanceof SQLExistsExpr) {
                    throw new IllegalArgumentException("外层 WHERE 支持多个并列的 EXISTS/NOT EXISTS，不支持在 EXISTS 内再嵌套 EXISTS/NOT EXISTS");
                }
                if (object instanceof SQLAggregateExpr aggregate && !counts.contains(aggregate)) {
                    throw new IllegalArgumentException("EXISTS 内只允许分组 IN 的 HAVING 使用 COUNT(*) 或 COUNT(1)");
                }
            }
        });
    }

    /** A grouped IN only filters rows. Its fields must never become result columns or candidate keys. */
    private static SQLAggregateExpr collectGroupedIn(SQLInSubQueryExpr in, Set<SQLSelect> allowed, Set<String> tables,
                                                      Set<LookupColumn> lookupColumns) {
        SQLSelect select = in.getSubQuery();
        if (in.isNot() || in.isGlobal() || !(in.getExpr() instanceof SQLIdentifierExpr || in.getExpr() instanceof SQLPropertyExpr)
                || select == null || select.getWithSubQuery() != null
                || !(select.getQuery() instanceof SQLSelectQueryBlock query)
                || query.getDistionOption() != 0 || query.getSelectList().size() != 1
                || query.getOrderBy() != null || select.getOrderBy() != null) {
            throw new IllegalArgumentException("EXISTS 的 WHERE 中仅支持单列分组 IN 子查询，不支持 NOT IN、排序或 DISTINCT");
        }
        validateClauses(select, query, false);
        var sources = tableBindings(query, false, allowed);
        var group = query.getGroupBy();
        if (group == null || group.getItems().size() != 1 || group.isWithCube() || group.isWithRollUp()
                || group.isDistinct() || sources.stream().noneMatch(table -> {
                    String column = localColumn(query.getSelectItem(0).getExpr(), table.qualifier());
                    return column != null && column.equals(localColumn(group.getItems().get(0), table.qualifier()));
                })) {
            throw new IllegalArgumentException("IN 子查询须从基础表选一列，并按该列 GROUP BY");
        }
        if (query.getSelectItem(0).getExpr() instanceof SQLIdentifierExpr id
                && group.getItems().get(0) instanceof SQLIdentifierExpr) {
            // An explicit qualifier is already bound above and checked by EXPLAIN.
            lookupColumns.add(new LookupColumn(sources.stream().map(TableBinding::tableName).distinct().toList(),
                    sqlIdentifier(id.getName()), "IN 子查询"));
        }
        if (group.getHaving() instanceof SQLBinaryOpExpr comparison && SCALAR_COMPARISONS.contains(comparison.getOperator())) {
            var left = comparison.getLeft();
            var right = comparison.getRight();
            var count = integer(left) ? right : integer(right) ? left : null;
            if (count instanceof SQLAggregateExpr aggregate && rowCount(aggregate)) {
                sources.forEach(table -> tables.add(table.tableName()));
                allowed.add(select);
                return aggregate;
            }
        }
        throw new IllegalArgumentException("IN 子查询的 HAVING 只支持 COUNT(*) 或 COUNT(1) 与整数比较");
    }

    private static boolean integer(SQLExpr value) {
        return value instanceof SQLIntegerExpr || value instanceof SQLUnaryExpr signed
                && (signed.getOperator() == SQLUnaryOperator.Plus || signed.getOperator() == SQLUnaryOperator.Negative)
                && signed.getExpr() instanceof SQLIntegerExpr;
    }

    private static boolean rowCount(SQLAggregateExpr aggregate) {
        return "COUNT".equalsIgnoreCase(aggregate.getMethodName()) && aggregate.getOwner() == null
                && aggregate.getOption() == null && aggregate.getOrderBy() == null && aggregate.getLimit() == null
                && aggregate.getOver() == null && aggregate.getOverRef() == null && aggregate.getFilter() == null
                && aggregate.getKeep() == null && !aggregate.isWithinGroup() && !aggregate.isIgnoreNulls()
                && !aggregate.isRespectNulls() && aggregate.getArguments().size() == 1 && oneOrStar(aggregate.getArgument(0));
    }

    private static boolean oneOrStar(SQLExpr value) {
        return value instanceof SQLIntegerExpr number && "1".equals(number.getNumber().toString())
                || value instanceof SQLAllColumnExpr star && star.getOwner() == null
                && (star.getExcept() == null || star.getExcept().isEmpty())
                && (star.getReplace() == null || star.getReplace().isEmpty());
    }

    /** A scalar comparison preserves SQL's zero-row NULL and multiple-row error semantics. */
    private static void collectDateLookup(SQLExpr leaf, Set<SQLSelect> allowed, Set<LookupColumn> lookupColumns) {
        if (!(leaf instanceof SQLBinaryOpExpr comparison) || !SCALAR_COMPARISONS.contains(comparison.getOperator())) return;
        boolean scalarOnLeft = comparison.getLeft() instanceof SQLQueryExpr;
        SQLExpr value = scalarOnLeft ? comparison.getLeft() : comparison.getRight();
        SQLExpr column = scalarOnLeft ? comparison.getRight() : comparison.getLeft();
        if (!(value instanceof SQLQueryExpr scalar)
                || !(column instanceof SQLIdentifierExpr || column instanceof SQLPropertyExpr)) return;

        SQLSelect select = scalar.getSubQuery();
        if (select == null || select.getWithSubQuery() != null
                || !(select.getQuery() instanceof SQLSelectQueryBlock query)
                || !(query.getFrom() instanceof SQLExprTableSource) || query.getSelectList().size() != 1
                || query.getDistionOption() != 0 || query.getGroupBy() != null
                || query.getOrderBy() != null || select.getOrderBy() != null) {
            throw new IllegalArgumentException("EXISTS 内的日期子查询仅支持单表单列，可用 WHERE 限定至多一行");
        }
        validateClauses(select, query, false);
        var base = physicalTable(query.getFrom(), true);
        SQLExpr result = query.getSelectItem(0).getExpr();
        if (result instanceof SQLBinaryOpExpr date
                && (date.getOperator() == SQLBinaryOperator.Add || date.getOperator() == SQLBinaryOperator.Subtract)
                && date.getRight() instanceof SQLIntervalExpr interval && interval.getValue() instanceof SQLCharExpr) {
            result = date.getLeft();
        }
        String name = physicalColumn(result, base.qualifier(), "日期子查询只可返回本表字段或该字段加减 INTERVAL 常量");
        lookupColumns.add(new LookupColumn(List.of(base.tableName()), name, "日期子查询"));
        // Authorize this exact SELECT only. The whole-tree visitor still validates its WHERE and any nested nodes.
        allowed.add(select);
    }

    private static boolean booleanConnector(SQLBinaryOperator operator) {
        return operator == SQLBinaryOperator.BooleanAnd || operator == SQLBinaryOperator.BooleanOr;
    }

    private static void validateClauses(SQLSelect select, SQLSelectQueryBlock query, boolean outer) {
        if (select.getOffset() != null || select.getRowCount() != null
                || query.getOffset() != null
                || select.getLimit() != null && select.getLimit().getOffset() != null
                || query.getLimit() != null && query.getLimit().getOffset() != null
                || query instanceof PGSelectQueryBlock pg && pg.getFetch() != null) {
            throw new IllegalArgumentException("SQL 中不支持 OFFSET 或 FETCH，请使用外层 LIMIT 正整数");
        }
        if (!outer && (select.getLimit() != null || query.getLimit() != null)) {
            throw new IllegalArgumentException("子查询内层不支持 LIMIT");
        }
        validateLimit(select.getLimit());
        validateLimit(query.getLimit());
        if (query.getInto() != null || query.isForUpdate() || query.isForShare()
                || query instanceof PGSelectQueryBlock pg && pg.getForClause() != null) {
            throw new IllegalArgumentException("SQL 不支持 INTO 或加锁查询");
        }
        if (query.getWindows() != null && !query.getWindows().isEmpty()
                || query.getQualify() != null || query.getStartWith() != null || query.getConnectBy() != null
                || query.getHintsSize() != 0) {
            throw new IllegalArgumentException("SQL 包含暂不支持的查询子句");
        }
    }

    private static void validateLimit(SQLLimit limit) {
        if (limit == null) return;
        if (!(limit.getRowCount() instanceof SQLIntegerExpr integer)
                || limit.getBy() != null && !limit.getBy().isEmpty()) {
            throw new IllegalArgumentException("SQL LIMIT 必须是 1 到 10000000 之间的正整数字面量");
        }
        BigInteger value = new BigInteger(integer.getNumber().toString());
        if (value.signum() <= 0 || value.compareTo(BigInteger.valueOf(10_000_000L)) > 0) {
            throw new IllegalArgumentException("SQL LIMIT 必须是 1 到 10000000 之间的正整数字面量");
        }
    }

    private static void requireSqlSize(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("自定义 SQL 不能为空");
        }
        if (sql.getBytes(StandardCharsets.UTF_8).length > MAX_SQL_BYTES) {
            throw new IllegalArgumentException("自定义 SQL 不能超过 65535 字节");
        }
    }

    static String canonicalColumnName(String label) {
        if (label == null || label.length() > 100 || !IDENTIFIER.matcher(label.toLowerCase(Locale.ROOT)).matches()) {
            throw new IllegalArgumentException("SQL 结果字段别名必须是100字符以内的英文标识符");
        }
        return label.toLowerCase(Locale.ROOT);
    }

    private List<String> selectedNames(List<String> values, String emptyMessage) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException(emptyMessage);
        }
        List<String> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String value : values) {
            String name = canonicalColumnName(value == null ? null : value.trim());
            if (!seen.add(name)) {
                throw new IllegalArgumentException("SQL 字段或结果键重复：" + name);
            }
            result.add(name);
        }
        return List.copyOf(result);
    }

    private String sourceTableComment(Connection connection, String schema, String tableName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(TABLE_SQL)) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            statement.setString(1, schema);
            statement.setString(2, tableName);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("BASE 母库中不存在来源表：" + tableName);
                }
                if (!rows.getBoolean("table_visible")) {
                    throw new IllegalArgumentException("BASE 母库来源表被同名系统表或临时表遮蔽：" + tableName);
                }
                return rows.getString("table_comment");
            }
        }
    }

    /** Validate the plan only. Do not run EXPLAIN ANALYZE or return driver text containing the submitted SQL. */
    private static void explain(Connection connection, String sql) {
        try (PreparedStatement plan = connection.prepareStatement("EXPLAIN SELECT * FROM (\n" + sql + "\n) result_q")) {
            plan.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            try (ResultSet ignored = plan.executeQuery()) {
                // Only successful planning is required.
            }
        } catch (SQLException failure) {
            String state = failure.getSQLState();
            if (state != null && (state.startsWith("08") || "42501".equals(state) || "57014".equals(state))) {
                throw new ReplayBaseDatabaseUnavailableException("BASE 母库 EXPLAIN 失败，请检查连接、权限和超时设置");
            }
            String code = state != null && state.matches("[0-9A-Z]{5}") ? state : "";
            String reason = switch (code) {
                case "42703" -> "查询字段在表中不存在，请检查列名和表别名";
                case "42702" -> "字段名有歧义，请加上表别名";
                case "42P01" -> "找不到引用的表或表别名";
                case "42803" -> "聚合与分组不匹配，请检查 GROUP BY 和聚合函数";
                case "42883" -> "找不到匹配的函数或运算符，请检查参数类型";
                case "42804" -> "字段或表达式类型不匹配";
                case "42601" -> "SQL 语法错误";
                case "22012" -> "除数不能为零";
                case "22P02" -> "字段值无法转换为指定类型";
                default -> "请检查字段、分组和函数是否有效";
            };
            String detail = code.isEmpty() ? "" : "（SQLSTATE " + code + "）";
            throw new IllegalArgumentException("BASE 母库 EXPLAIN 校验失败" + detail + "，" + reason);
        }
    }

    private List<ReplayDbCompareSqlColumn> resultColumns(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM (\n" + sql + "\n) result_q WHERE 1=0")) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            try (ResultSet rows = statement.executeQuery()) {
                ResultSetMetaData metadata = rows.getMetaData();
                List<ReplayDbCompareSqlColumn> columns = new ArrayList<>();
                Set<String> names = new HashSet<>();
                for (int index = 1; index <= metadata.getColumnCount(); index++) {
                    String label = metadata.getColumnLabel(index);
                    String name = canonicalColumnName(label);
                    if (!names.add(name)) {
                        throw new IllegalArgumentException("SQL 结果字段别名重复：" + name);
                    }
                    columns.add(new ReplayDbCompareSqlColumn(name, label, metadata.getColumnTypeName(index), index));
                }
                if (columns.isEmpty()) {
                    throw new IllegalArgumentException("SQL 必须返回至少一个结果字段");
                }
                return List.copyOf(columns);
            }
        }
    }

    record TableBinding(String tableName, String qualifier, Set<String> outputs, Set<String> aggregates) {
        boolean grouped() { return !aggregates.isEmpty(); }
    }

    record LookupColumn(List<String> tableNames, String columnName, String description) {}

    record ParsedSql(String sql, List<TableBinding> outerTables, SQLSelectQueryBlock query,
                     SQLSelectQueryBlock projectionQuery, Set<String> referencedTableNames,
                     Set<LookupColumn> lookupColumns, SQLSelect select, boolean containsJoin, boolean preserveSqlText) {
        String sourceTableName() {
            return outerTables.get(0).tableName();
        }

        ParsedSql {
            outerTables = List.copyOf(outerTables);
            referencedTableNames = Collections.unmodifiableSet(new LinkedHashSet<>(referencedTableNames));
            lookupColumns = Collections.unmodifiableSet(new LinkedHashSet<>(lookupColumns));
        }
    }

    public record AnalyzedQueries(ReplayDbCompareSqlAnalysis source, ReplayDbCompareSqlAnalysis target,
                                  List<ReplayDbCompareSqlColumn> resultColumns, List<ReplayBaseKeyOption> keyOptions) {
        static AnalyzedQueries shared(ReplayDbCompareSqlAnalysis analysis) {
            return new AnalyzedQueries(analysis, null, analysis.resultColumns(), analysis.keyOptions());
        }
    }

    public record PreparedSql(ReplayDbCompareSqlAnalysis analysis, ReplayDbCompareSqlAnalysis targetAnalysis,
                              List<ReplayDbCompareField> fields, ReplayDbCompareKeySelection comparisonKey) {
        public PreparedSql(ReplayDbCompareSqlAnalysis analysis, List<ReplayDbCompareField> fields,
                           ReplayDbCompareKeySelection comparisonKey) {
            this(analysis, null, fields, comparisonKey);
        }

        public PreparedSql {
            fields = List.copyOf(fields);
        }

        public ReplayDbCompareCustomSql definition() {
            if (targetAnalysis == null) {
                return new ReplayDbCompareCustomSql(analysis.sql(), analysis.sourceTableName(), analysis.resultColumns());
            }
            return new ReplayDbCompareCustomSql(analysis.sql(), analysis.sourceTableName(), analysis.resultColumns(),
                    targetAnalysis.sql(), targetAnalysis.sourceTableName(), targetAnalysis.resultColumns());
        }
    }
}
