package com.axonlink.ai.replay.dbcompare.service;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.dialect.postgresql.visitor.PGASTVisitorAdapter;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonCustomSqlAnalyzer.ParsedSql;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonCustomSqlAnalyzer.TableBinding;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseMetadataSnapshot;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Resolves complete source indexes using the registration mode's result-column rules. */
final class ReplayDatabaseComparisonCustomSqlKeys {
    private ReplayDatabaseComparisonCustomSqlKeys() { }

    private static boolean eligibleIndex(ReplayBaseKeyOption key) {
        return !key.columnNames().isEmpty()
                && ("PRIMARY_KEY".equals(key.indexType()) || "UNIQUE_INDEX".equals(key.indexType()));
    }

    /** Match the final JDBC labels, including aliases of expressions and aggregates. */
    static List<ReplayBaseKeyOption> availableKeys(List<ReplayDbCompareSqlColumn> resultColumns,
            List<ReplayBaseKeyOption> sourceKeys) {
        Set<String> resultNames = new HashSet<>();
        for (ReplayDbCompareSqlColumn column : resultColumns) {
            String name = canonicalName(column.columnName());
            if (name != null) resultNames.add(name);
        }
        List<ReplayBaseKeyOption> available = new ArrayList<>();
        for (ReplayBaseKeyOption key : sourceKeys) {
            if (!eligibleIndex(key)) continue;
            List<String> names = canonicalGroup(key.columnNames());
            if (!names.isEmpty() && resultNames.containsAll(names)) {
                available.add(new ReplayBaseKeyOption(key.indexName(), key.indexType(), names));
            }
        }
        return List.copyOf(available);
    }

    /** Validate new projections. Only old registrations need a physical mapping for renamed keys. */
    static Projections inspect(ParsedSql parsed, Map<String, ReplayBaseMetadataSnapshot> metadata,
                               boolean registration, boolean paired) {
        var query = parsed.query();
        var first = parsed.outerTables().get(0);
        var table = metadata.get(first.tableName());
        if (!registration && !paired && !parsed.containsJoin()) {
            return new Projections(Map.of(), table.keyOptions());
        }
        boolean joined = parsed.outerTables().size() > 1;
        Set<String> firstColumns = new HashSet<>();
        table.columns().forEach(column -> firstColumns.add(column.columnName()));
        Set<String> visible = new HashSet<>(firstColumns);
        if (joined) {
            var output = joinOutput(query.getFrom(), parsed.outerTables().iterator(), first, metadata);
            visible.removeIf(name -> !output.get(name).fromFirst());
        }
        if (registration) {
            validateProjection(parsed, first, firstColumns, visible, joined);
            return new Projections(Map.of(), table.keyOptions());
        }
        String qualifier = first.qualifier();
        Map<String, String> projected = new LinkedHashMap<>();
        for (var item : query.getSelectList()) {
            var expression = item.getExpr();
            String physical;
            if (expression instanceof SQLIdentifierExpr identifier) {
                physical = sqlIdentifier(identifier.getName());
                if (joined && !visible.contains(physical)) continue;
            } else if (expression instanceof SQLPropertyExpr reference
                    && reference.getOwner() instanceof SQLIdentifierExpr owner
                    && sqlIdentifier(owner.getName()).equals(qualifier)) {
                if ("*".equals(reference.getName())) {
                    addStarColumns(projected, firstColumns);
                    continue;
                }
                physical = sqlIdentifier(reference.getName());
            } else if (expression instanceof SQLAllColumnExpr star
                    && (star.getOwner() == null || star.getOwner() instanceof SQLIdentifierExpr owner
                        && sqlIdentifier(owner.getName()).equals(qualifier))
                    && (star.getExcept() == null || star.getExcept().isEmpty())
                    && (star.getReplace() == null || star.getReplace().isEmpty())) {
                addStarColumns(projected, star.getOwner() == null ? visible : firstColumns);
                continue;
            } else {
                continue;
            }
            String label = item.getAlias() == null ? physical : sqlIdentifier(item.getAlias());
            String name = canonicalName(label);
            if (name != null) projected.put(name, physical);
        }
        return new Projections(projected, table.keyOptions());
    }

    /**
     * Inspect SELECT expressions only. JOIN, WHERE and EXISTS may still use the other tables.
     * The SQL parser represents a qualified column as a property whose owner is itself an identifier.
     */
    private static void validateProjection(ParsedSql parsed, TableBinding first, Set<String> columns,
                                           Set<String> visible, boolean joined) {
        if (parsed.projectionQuery().getFrom() instanceof SQLExprTableSource table
                && table.getColumnsDirect() != null && !table.getColumnsDirect().isEmpty()) {
            throw new IllegalArgumentException("请在 SELECT 中指定别名，不能在 FROM 中重命名首表字段");
        }
        Map<String, Set<String>> grouped = new HashMap<>();
        for (var table : parsed.outerTables()) {
            if (table.grouped()) grouped.put(table.qualifier(), table.aggregates());
        }
        var visitor = new PGASTVisitorAdapter() {
            private boolean mainColumn;
            private boolean groupedTotal;

            void check(SQLExpr expression) {
                mainColumn = groupedTotal = false;
                expression.accept(this);
                if (groupedTotal && !mainColumn) {
                    throw new IllegalArgumentException("分组汇总列须与外层 FROM 首表字段在同一结果表达式中计算，不能单独输出");
                }
            }

            private void requireColumn(boolean valid, String name) {
                if (!valid) throw new IllegalArgumentException("查询字段 " + name + " 不属于外层 FROM 首表 "
                        + first.tableName() + " 或在表中不存在。关联表只可用于筛选，分组汇总列可与首表字段共同计算");
            }

            @Override public boolean visit(SQLIdentifierExpr column) {
                // Druid models YEAR in EXTRACT(YEAR FROM value) as an identifier. Still visit value.
                if (column.getParent() instanceof SQLMethodInvokeExpr call
                        && "EXTRACT".equalsIgnoreCase(call.getMethodName()) && call.getFrom() != null
                        && call.getArguments().size() == 1 && call.getArgument(0) == column) {
                    return false;
                }
                requireColumn(visible.contains(sqlIdentifier(column.getName())), column.getName());
                mainColumn = true;
                return false;
            }

            @Override public boolean visit(SQLPropertyExpr column) {
                String qualifier = column.getOwner() instanceof SQLIdentifierExpr owner ? sqlIdentifier(owner.getName()) : "";
                String name = sqlIdentifier(column.getName());
                if (grouped.getOrDefault(qualifier, Set.of()).contains(name)) {
                    groupedTotal = true;
                } else {
                    requireColumn(first.qualifier().equals(qualifier) && ("*".equals(name) || columns.contains(name)),
                            column.toString());
                    if (!"*".equals(name)) mainColumn = true;
                }
                return false;
            }

            @Override public boolean visit(SQLAllColumnExpr star) {
                // COUNT(*) has no owner and is not a projection of every joined column.
                if (star.getOwner() != null) {
                    requireColumn(star.getOwner() instanceof SQLIdentifierExpr owner
                            && first.qualifier().equals(sqlIdentifier(owner.getName())), "*");
                }
                return false;
            }
        };
        for (var item : parsed.projectionQuery().getSelectList()) {
            if (joined && item.getExpr() instanceof SQLAllColumnExpr star && star.getOwner() == null) {
                throw new IllegalArgumentException("多表查询请使用外层 FROM 首表的别名.* 或逐列指定首表字段");
            }
            visitor.check(item.getExpr());
        }
    }

    private static void addStarColumns(Map<String, String> projected, Set<String> names) {
        for (String physical : names) {
            String name = canonicalName(physical);
            if (name != null) projected.put(name, physical);
        }
    }

    /** A bare name or * sees the joined row, whereas first_alias.* reads the base table directly. */
    private record JoinedColumn(String type, boolean fromFirst) { }

    private static Map<String, JoinedColumn> joinOutput(SQLTableSource from, Iterator<TableBinding> tables,
            TableBinding first, Map<String, ReplayBaseMetadataSnapshot> metadata) {
        if (!(from instanceof SQLJoinTableSource join)) {
            TableBinding table = tables.next();
            var columns = new HashMap<String, JoinedColumn>();
            if (table.grouped()) {
                // Raw detail columns are not visible outside the subquery, even in a self join.
                table.outputs().forEach(name -> columns.put(name, new JoinedColumn(null, false)));
                return columns;
            }
            var snapshot = metadata.get(table.tableName());
            if (snapshot == null || !snapshot.tableExists()) {
                throw new IllegalArgumentException("缺少外层关联表的结构：" + table.tableName());
            }
            for (var column : snapshot.columns()) {
                columns.put(column.columnName(), new JoinedColumn(column.dataType(), table.equals(first)));
            }
            return columns;
        }
        var left = joinOutput(join.getLeft(), tables, first, metadata);
        var right = joinOutput(join.getRight(), tables, first, metadata);
        Set<String> merged = new HashSet<>();
        for (var column : join.getUsing()) {
            if (column instanceof SQLIdentifierExpr id) merged.add(sqlIdentifier(id.getName()));
        }
        boolean natural = join.isNatural() || switch (join.getJoinType()) {
            case NATURAL_JOIN, NATURAL_INNER_JOIN, NATURAL_LEFT_JOIN, NATURAL_RIGHT_JOIN -> true;
            default -> false;
        };
        boolean useLeft = switch (join.getJoinType()) {
            case RIGHT_OUTER_JOIN, FULL_OUTER_JOIN, NATURAL_RIGHT_JOIN -> false;
            default -> true;
        };
        right.forEach((name, rightColumn) -> left.merge(name, rightColumn, (leftColumn, other) -> {
            // ON keeps both names. USING with different types may coerce a key to a different value.
            if ((!natural && !merged.contains(name)) || leftColumn.type() == null
                    || !leftColumn.type().equals(other.type())) {
                return new JoinedColumn(null, false);
            }
            return new JoinedColumn(leftColumn.type(), useLeft && leftColumn.fromFirst());
        }));
        return left;
    }

    record Projections(Map<String, String> physicalByResult, List<ReplayBaseKeyOption> indexes) {
        Projections {
            indexes = indexes.stream().filter(ReplayDatabaseComparisonCustomSqlKeys::eligibleIndex)
                    .sorted(Comparator.comparing(key -> !"PRIMARY_KEY".equals(key.indexType()))).toList();
        }

        List<ReplayBaseKeyOption> resolveKeys(List<ReplayDbCompareSqlColumn> columns, List<String> preferred,
                                              String table) {
            var options = resultKeys(columns);
            if (!physicalByResult.isEmpty() && !matchesSourceKey(options, preferred)) {
                var legacy = legacyKeys(columns, preferred);
                if (matchesSourceKey(legacy, preferred)) return legacy;
            }
            if (options.isEmpty()) throw missingKey(columns, table);
            return options;
        }

        private List<ReplayBaseKeyOption> resultKeys(List<ReplayDbCompareSqlColumn> columns) {
            var seen = new HashSet<Set<String>>();
            return availableKeys(columns, indexes).stream()
                    .filter(key -> seen.add(Set.copyOf(key.columnNames()))).toList();
        }

        private IllegalArgumentException missingKey(List<ReplayDbCompareSqlColumn> columns, String table) {
            Set<String> labels = new HashSet<>();
            columns.forEach(column -> labels.add(column.columnName()));
            var seen = new HashSet<Set<String>>();
            var hints = new ArrayList<String>();
            for (var index : indexes) {
                List<String> group = canonicalGroup(index.columnNames());
                if (group.isEmpty() || !seen.add(Set.copyOf(group))) continue;
                var missing = index.columnNames().stream().filter(name -> !labels.contains(canonicalName(name))).toList();
                String type = "PRIMARY_KEY".equals(index.indexType()) ? "主键" : "唯一索引 " + index.indexName() + " ";
                hints.add(type + "缺少 " + String.join("、", missing));
                if (hints.size() == 3) break;
            }
            String hint = hints.isEmpty() ? "" : "。" + String.join("，", hints);
            return new IllegalArgumentException("查询字段未覆盖完整主键或唯一索引，请检查最终结果列名或 AS 别名是否覆盖外层 FROM 首表 "
                    + table + " 的一组完整键列" + hint);
        }

        private List<ReplayBaseKeyOption> legacyKeys(List<ReplayDbCompareSqlColumn> columns, List<String> preferred) {
            Map<String, String> labelByPhysical = new LinkedHashMap<>();
            for (var column : columns) {
                String label = column.columnName();
                String physical = physicalByResult.get(label);
                if (physical == null) continue;
                if (preferred.contains(label)) labelByPhysical.put(physical, label);
                else labelByPhysical.putIfAbsent(physical, label);
            }
            return indexes.stream().filter(key -> labelByPhysical.keySet().containsAll(key.columnNames()))
                    .map(key -> new ReplayBaseKeyOption(key.indexName(), key.indexType(),
                            key.columnNames().stream().map(labelByPhysical::get).toList())).toList();
        }

        List<ReplayBaseKeyOption> storedPairKeys(Projections other, List<ReplayDbCompareSqlColumn> common,
                                                 List<String> preferred, boolean sameTable) {
            if (sameTable) {
                var byLabel = resultKeys(common).stream()
                        .filter(key -> matchesSourceKey(other.indexes, key.columnNames())).toList();
                if (matchesSourceKey(byLabel, preferred)) return byLabel;
            }
            // Older pairs could project different physical keys under a shared alias.
            var labels = common.stream().map(ReplayDbCompareSqlColumn::columnName)
                    .filter(label -> physicalByResult.containsKey(label) && other.physicalByResult.containsKey(label))
                    .sorted(Comparator.comparing(label -> !preferred.contains(label))).toList();
            List<ReplayBaseKeyOption> keys = new ArrayList<>();
            for (var sourceKey : indexes) {
                ReplayBaseKeyOption choice = null;
                for (var targetKey : other.indexes) {
                    if (sourceKey.columnNames().size() != targetKey.columnNames().size()) continue;
                    var sourceNames = sourceKey.columnNames();
                    var targetNames = Set.copyOf(targetKey.columnNames());
                    Map<String, List<String>> compatible = new LinkedHashMap<>();
                    for (String label : labels) {
                        var physical = physicalByResult.get(label);
                        if (sourceNames.contains(physical) && targetNames.contains(other.physicalByResult.get(label))) {
                            compatible.computeIfAbsent(physical, unused -> new ArrayList<>()).add(label);
                        }
                    }
                    if (!compatible.keySet().containsAll(sourceNames)) continue;
                    // Select distinct target components without enumerating the cartesian product of duplicate projections.
                    Map<String, String> assigned = new HashMap<>();
                    boolean complete = sourceNames.stream().allMatch(physical -> assign(physical, compatible,
                            other.physicalByResult, assigned, new HashSet<>()));
                    if (complete) {
                        Map<String, String> bySource = new HashMap<>();
                        assigned.values().forEach(label -> bySource.put(physicalByResult.get(label), label));
                        var result = new ReplayBaseKeyOption(sourceKey.indexName(), sourceKey.indexType(),
                                sourceNames.stream().map(bySource::get).toList());
                        if (choice == null) choice = result;
                        if (preferred.isEmpty() || preferred.size() == result.columnNames().size()
                                && preferred.containsAll(result.columnNames())) {
                            choice = result;
                            break;
                        }
                    }
                }
                if (choice != null) keys.add(choice);
            }
            return List.copyOf(keys);
        }

        private boolean assign(String physical, Map<String, List<String>> compatible, Map<String, String> targets,
                               Map<String, String> assigned, Set<String> visited) {
            for (String label : compatible.get(physical)) {
                String target = targets.get(label);
                if (!visited.add(target)) continue;
                String previous = assigned.get(target);
                if (previous == null || assign(physicalByResult.get(previous), compatible, targets, assigned, visited)) {
                    assigned.put(target, label);
                    return true;
                }
            }
            return false;
        }
    }

    static String sqlIdentifier(String name) {
        if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
            return name.substring(1, name.length() - 1).replace("\"\"", "\"");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    static boolean matchesSourceKey(List<ReplayBaseKeyOption> availableKeys, List<String> selectedResultKeys) {
        List<String> selected = canonicalGroup(selectedResultKeys);
        if (selected.isEmpty()) return false;
        Set<String> selectedNames = new HashSet<>(selected);
        return availableKeys.stream().filter(ReplayDatabaseComparisonCustomSqlKeys::eligibleIndex)
                .map(key -> canonicalGroup(key.columnNames()))
                .anyMatch(names -> !names.isEmpty() && selectedNames.equals(new HashSet<>(names)));
    }

    private static List<String> canonicalGroup(List<String> columnNames) {
        List<String> names = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String value : columnNames) {
            String name = canonicalName(value);
            if (name == null || !seen.add(name)) return List.of();
            names.add(name);
        }
        return List.copyOf(names);
    }

    private static String canonicalName(String value) {
        try {
            return ReplayDatabaseComparisonCustomSqlAnalyzer.canonicalColumnName(value);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
