package com.axonlink.ai.replay.dbcompare.service;

import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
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

    static List<ReplayBaseKeyOption> availableKeys(List<ReplayDbCompareSqlColumn> resultColumns,
            List<ReplayBaseKeyOption> sourceKeys) {
        Set<String> resultNames = new HashSet<>();
        for (ReplayDbCompareSqlColumn column : resultColumns) {
            String name = canonicalName(column.columnName());
            if (name != null) resultNames.add(name);
        }
        List<ReplayBaseKeyOption> available = new ArrayList<>();
        for (ReplayBaseKeyOption key : sourceKeys) {
            List<String> names = canonicalGroup(key.columnNames());
            if (!names.isEmpty() && resultNames.containsAll(names)) {
                available.add(new ReplayBaseKeyOption(key.indexName(), key.indexType(), names));
            }
        }
        return List.copyOf(available);
    }

    /** Maps result names onto the indexed columns of the first outer FROM occurrence. */
    static Map<String, String> directColumns(ParsedSql parsed, Map<String, ReplayBaseMetadataSnapshot> metadata) {
        var query = parsed.query();
        var first = parsed.outerTables().get(0);
        String qualifier = first.qualifier();
        var table = metadata.get(first.tableName());
        boolean joined = parsed.outerTables().size() > 1;
        Set<String> firstColumns = new HashSet<>();
        table.columns().forEach(column -> firstColumns.add(column.columnName()));
        Set<String> visible = new HashSet<>(firstColumns);
        if (joined) {
            var output = joinOutput(query.getFrom(), parsed.outerTables().iterator(), first, metadata);
            visible.removeIf(name -> !output.get(name).fromFirst());
        }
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
        return projected;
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
            var snapshot = metadata.get(table.tableName());
            if (snapshot == null || !snapshot.tableExists()) {
                throw new IllegalArgumentException("缺少外层关联表的结构：" + table.tableName());
            }
            var columns = new HashMap<String, JoinedColumn>();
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
            indexes = indexes.stream().filter(key -> !key.columnNames().isEmpty() &&
                    ("PRIMARY_KEY".equals(key.indexType()) || "UNIQUE_INDEX".equals(key.indexType())))
                    .sorted(Comparator.comparing(key -> !"PRIMARY_KEY".equals(key.indexType()))).toList();
        }

        List<ReplayBaseKeyOption> availableKeys(List<ReplayDbCompareSqlColumn> columns, List<String> preferred) {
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

        List<ReplayBaseKeyOption> pairedKeys(Projections other, List<ReplayDbCompareSqlColumn> common,
                                             List<String> preferred) {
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
        return availableKeys.stream().map(key -> canonicalGroup(key.columnNames()))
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
