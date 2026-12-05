package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditDetailDraft;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditOperation;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareChangeType;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareState;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Component
public class ReplayDatabaseComparisonAuditDiff {

    private final ReplayDatabaseComparisonAuditQueryConditionFormatter queryConditionFormatter =
            new ReplayDatabaseComparisonAuditQueryConditionFormatter(
                    new ReplayDatabaseComparisonConditionLabeler());

    public List<ReplayDbCompareAuditDetailDraft> compare(
            ReplayDbCompareState before,
            ReplayDbCompareState after,
            ReplayDbCompareAuditOperation operation) {
        if (operation == ReplayDbCompareAuditOperation.DELETE) {
            return deletionDetails(before);
        }
        if (before == null) {
            return creationDetails(after);
        }
        if (after == null) {
            throw new IllegalArgumentException("非删除操作必须提供修改后状态");
        }

        List<ReplayDbCompareAuditDetailDraft> details = new ArrayList<>();
        addModify(details, "tableComment", "表中文名",
                text(before.tableComment()), text(after.tableComment()));
        addModify(details, "domainName", "领域",
                text(before.domainName()), text(after.domainName()));
        addModify(details, "groupOwner", "科技负责人",
                owner(before), owner(after));
        addModify(details, "registeredDate", "登记日期",
                value(before.registeredDate()), value(after.registeredDate()));
        addModify(details, "deleted", "删除状态",
                Boolean.toString(before.deleted()), Boolean.toString(after.deleted()));
        addModify(details, "queryCondition", "查询条件",
                queryCondition(before), queryCondition(after));
        addModify(details, "comparisonKey", after.customSql() == null ? "比对键索引" : "结果比对键", keyLabel(before), keyLabel(after));
        addModify(details, "customSql", "自定义 SQL", sqlText(before), sqlText(after));
        addModify(details, "customSql.sourceTableName", "关联基础表", sourceTable(before), sourceTable(after));
        addModify(details, "customSql.resultColumns", "SQL 结果结构", resultSchema(before), resultSchema(after));
        compareTarget(details, before.customSql(), after.customSql());
        addFieldDifferences(details, before.fields(), after.fields());
        return List.copyOf(details);
    }

    private List<ReplayDbCompareAuditDetailDraft> creationDetails(ReplayDbCompareState after) {
        if (after == null) {
            throw new IllegalArgumentException("新增或重新登记必须提供修改后状态");
        }
        List<ReplayDbCompareAuditDetailDraft> details = new ArrayList<>();
        addAdded(details, "tableComment", "表中文名", text(after.tableComment()));
        addAdded(details, "domainName", "领域", text(after.domainName()));
        addAdded(details, "groupOwner", "科技负责人", owner(after));
        addAdded(details, "registeredDate", "登记日期", value(after.registeredDate()));
        addAdded(details, "deleted", "删除状态", Boolean.toString(after.deleted()));
        addAdded(details, "queryCondition", "查询条件", queryCondition(after));
        if (after.comparisonKey() != null) {
            addAdded(details, "comparisonKey", after.customSql() == null ? "比对键索引" : "结果比对键", keyLabel(after));
        }
        if (after.customSql() != null) {
            addAdded(details, "customSql", "自定义 SQL", sqlText(after));
            addAdded(details, "customSql.sourceTableName", "关联基础表", sourceTable(after));
            addAdded(details, "customSql.resultColumns", "SQL 结果结构", resultSchema(after));
        }
        compareTarget(details, null, after.customSql());
        fieldsByName(after.fields()).values().forEach(field ->
                details.add(fieldDetail(ReplayDbCompareChangeType.ADD, field, null, fieldValue(field))));
        return List.copyOf(details);
    }

    private List<ReplayDbCompareAuditDetailDraft> deletionDetails(ReplayDbCompareState before) {
        if (before == null) {
            throw new IllegalArgumentException("删除必须提供修改前状态");
        }
        List<ReplayDbCompareAuditDetailDraft> details = new ArrayList<>();
        details.add(new ReplayDbCompareAuditDetailDraft(
                ReplayDbCompareChangeType.MODIFY, "deleted", "删除状态", "false", "true"));
        if (before.customSql() != null) {
            details.add(new ReplayDbCompareAuditDetailDraft(
                    ReplayDbCompareChangeType.DELETE, "customSql", "自定义 SQL", sqlText(before), null));
            details.add(new ReplayDbCompareAuditDetailDraft(
                    ReplayDbCompareChangeType.DELETE, "customSql.sourceTableName", "关联基础表", sourceTable(before), null));
            details.add(new ReplayDbCompareAuditDetailDraft(
                    ReplayDbCompareChangeType.DELETE, "customSql.resultColumns", "SQL 结果结构", resultSchema(before), null));
            details.add(new ReplayDbCompareAuditDetailDraft(
                    ReplayDbCompareChangeType.DELETE, "comparisonKey", "结果比对键", keyLabel(before), null));
        }
        compareTarget(details, before.customSql(), null);
        fieldsByName(before.fields()).values().forEach(field ->
                details.add(fieldDetail(ReplayDbCompareChangeType.DELETE, field, fieldValue(field), null)));
        return List.copyOf(details);
    }

    private void compareTarget(List<ReplayDbCompareAuditDetailDraft> details,
                               ReplayDbCompareCustomSql before, ReplayDbCompareCustomSql after) {
        boolean hadTarget = before != null && before.targetSql() != null;
        boolean hasTarget = after != null && after.targetSql() != null;
        if (!hadTarget && !hasTarget) {
            return;
        }
        addTargetChange(details, "customSql.targetSql", "目标库 SQL",
                hadTarget ? before.targetSql() : null, hasTarget ? after.targetSql() : null);
        addTargetChange(details, "customSql.targetTableName", "目标库关联表",
                hadTarget ? before.targetTableName() : null, hasTarget ? after.targetTableName() : null);
        addTargetChange(details, "customSql.targetResultColumns", "目标库 SQL 结果结构",
                hadTarget ? formatColumns(before.targetResultColumns()) : null,
                hasTarget ? formatColumns(after.targetResultColumns()) : null);
    }

    private void addTargetChange(List<ReplayDbCompareAuditDetailDraft> details, String code, String label,
                                 String before, String after) {
        if (Objects.equals(before, after)) {
            return;
        }
        ReplayDbCompareChangeType type = ReplayDbCompareChangeType.MODIFY;
        if (before == null) {
            type = ReplayDbCompareChangeType.ADD;
        } else if (after == null) {
            type = ReplayDbCompareChangeType.DELETE;
        }
        details.add(new ReplayDbCompareAuditDetailDraft(type, code, label, before, after));
    }

    private void addFieldDifferences(List<ReplayDbCompareAuditDetailDraft> details,
                                     List<ReplayDbCompareField> beforeFields,
                                     List<ReplayDbCompareField> afterFields) {
        Map<String, ReplayDbCompareField> before = fieldsByName(beforeFields);
        Map<String, ReplayDbCompareField> after = fieldsByName(afterFields);
        List<String> names = new ArrayList<>();
        names.addAll(before.keySet());
        after.keySet().stream().filter(name -> !before.containsKey(name)).forEach(names::add);
        names.sort(Comparator.naturalOrder());

        for (String name : names) {
            ReplayDbCompareField oldField = before.get(name);
            ReplayDbCompareField newField = after.get(name);
            if (oldField == null) {
                details.add(addedFieldDetail(newField));
                continue;
            }
            if (newField == null) {
                details.add(fieldDetail(ReplayDbCompareChangeType.DELETE, oldField, fieldValue(oldField), null));
                continue;
            }
            if (!Objects.equals(text(oldField.columnComment()), text(newField.columnComment()))) {
                details.add(fieldDetail(ReplayDbCompareChangeType.MODIFY, newField,
                        text(oldField.columnComment()), text(newField.columnComment())));
            }
            if (oldField.primaryKey() != newField.primaryKey()) {
                details.add(new ReplayDbCompareAuditDetailDraft(
                        ReplayDbCompareChangeType.MODIFY,
                        "comparisonFields." + name + ".primaryKey",
                        "比对字段 " + name + " 主键属性",
                        Boolean.toString(oldField.primaryKey()),
                        Boolean.toString(newField.primaryKey())));
            }
            if (oldField.comparisonOrder() != newField.comparisonOrder()) {
                details.add(fieldDetail(ReplayDbCompareChangeType.REORDER, newField,
                        Integer.toString(oldField.comparisonOrder()),
                        Integer.toString(newField.comparisonOrder())));
            }
        }
    }

    private Map<String, ReplayDbCompareField> fieldsByName(List<ReplayDbCompareField> fields) {
        Map<String, ReplayDbCompareField> result = new LinkedHashMap<>();
        fields.stream()
                .sorted(Comparator.comparing(field -> identifier(field.columnName())))
                .forEach(field -> result.put(identifier(field.columnName()), field));
        return result;
    }

    private ReplayDbCompareAuditDetailDraft fieldDetail(
            ReplayDbCompareChangeType type,
            ReplayDbCompareField field,
            String beforeValue,
            String afterValue) {
        String name = identifier(field.columnName());
        return new ReplayDbCompareAuditDetailDraft(
                type, "comparisonFields." + name, "比对字段 " + name, beforeValue, afterValue);
    }

    private ReplayDbCompareAuditDetailDraft addedFieldDetail(ReplayDbCompareField field) {
        String name = identifier(field.columnName());
        String label = "比对字段 " + name + (field.primaryKey() ? "（母库新增主键）" : "");
        return new ReplayDbCompareAuditDetailDraft(
                ReplayDbCompareChangeType.ADD,
                "comparisonFields." + name,
                label,
                null,
                fieldValue(field));
    }

    private String fieldValue(ReplayDbCompareField field) {
        return text(field.columnComment());
    }

    private void addModify(List<ReplayDbCompareAuditDetailDraft> details, String code, String label,
                           String before, String after) {
        if (!Objects.equals(before, after)) {
            details.add(new ReplayDbCompareAuditDetailDraft(
                    ReplayDbCompareChangeType.MODIFY, code, label, before, after));
        }
    }

    private void addAdded(List<ReplayDbCompareAuditDetailDraft> details, String code, String label, String after) {
        details.add(new ReplayDbCompareAuditDetailDraft(
                ReplayDbCompareChangeType.ADD, code, label, null, after));
    }

    private String keyLabel(ReplayDbCompareState state) {
        var key = state.comparisonKey();
        if (key != null && "RESULT_KEY".equals(key.indexType())) {
            return String.join("、", key.columnNames());
        }
        return key == null ? null : key.indexName() + " (" + key.indexType() + "): " + String.join(",", key.columnNames());
    }

    private String sqlText(ReplayDbCompareState state) {
        return state.customSql() == null ? null : state.customSql().sql();
    }

    private String sourceTable(ReplayDbCompareState state) {
        return state.customSql() == null ? null : state.customSql().sourceTableName();
    }

    private String resultSchema(ReplayDbCompareState state) {
        if (state.customSql() == null) {
            return null;
        }
        return formatColumns(state.customSql().resultColumns());
    }

    private String formatColumns(List<ReplayDbCompareSqlColumn> columns) {
        return columns.stream()
                .map(column -> column.columnName() + " [" + column.columnLabel() + "] "
                        + column.dataType() + " 第" + column.ordinalPosition() + "列")
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private String owner(ReplayDbCompareState state) {
        return text(state.groupOwnerEmpNo()) + "/" + text(state.groupOwnerName());
    }

    private String value(Object value) {
        return value == null ? null : value.toString();
    }

    private String queryCondition(ReplayDbCompareState state) {
        String formatted = queryConditionFormatter.format(
                state.whereCondition(), state.orderingPrimaryKeyNames(), state.compareLimit());
        return state.customSql() != null && "全表".equals(formatted) ? "全部结果" : formatted;
    }

    private String text(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String identifier(String value) {
        return text(value) == null ? "" : text(value).toLowerCase(Locale.ROOT);
    }
}
