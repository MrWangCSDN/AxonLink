package com.axonlink.ai.replay.dbissue.report;

import com.axonlink.ai.replay.dbissue.ReplayDatabaseIssueExcelParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static com.axonlink.ai.replay.dbissue.report.ReplayDatabaseIssueReport.Row;

/** Builds a read-only, full-batch report from imported facts and current classifications. */
@Service
public class ReplayDatabaseIssueReportService {
    private static final List<String> STANDARD_DOMAINS = List.of("公共组", "存款组", "结算组", "贷款组");
    private final ReplayDatabaseIssueReportDao dao;
    private final ObjectMapper json = new ObjectMapper();

    public ReplayDatabaseIssueReportService(ReplayDatabaseIssueReportDao dao) {
        this.dao = dao;
    }

    public List<String> batchNames() {
        return dao.readConsistently(() -> List.copyOf(dao.listBatchNames()));
    }

    public ReplayDatabaseIssueReport build(String batchNo) {
        String requested = normalized(batchNo);
        if (!requested.isEmpty()) ReplayDatabaseIssueExcelParser.batchDate(requested);
        return dao.readConsistently(() -> buildInside(requested));
    }

    private ReplayDatabaseIssueReport buildInside(String requested) {
        String batch = requested.isEmpty() ? dao.latestBatchName() : requested;
        if (!requested.isEmpty() && !dao.batchExists(requested)) throw new IllegalArgumentException("所选批次不存在，请刷新报表批次后重试");
        var version = batch == null ? null : dao.registrationVersion(batch);
        String previousBatch = batch == null ? null : dao.previousDateBatchName(batch);
        TreeSet<String> types = new TreeSet<>();
        dao.currentIssueTypes().stream().map(ReplayDatabaseIssueReportService::normalized).filter(value -> !value.isEmpty()).forEach(types::add);
        Map<String, DomainTotals> domains = new LinkedHashMap<>();
        STANDARD_DOMAINS.forEach(name -> domains.put(name, new DomainTotals(name)));
        Map<String, ConfigurationTotals> configurations = new LinkedHashMap<>();
        Map<Long, ConfigurationTotals> unrepairedCandidates = new HashMap<>();
        boolean[] legacy = {false};
        boolean[] excludedMember = {false};
        if (batch != null) {
            dao.forEachImportedIssue(batch, input -> {
                if ("不参与比对".equals(input.issueStatus())) {
                    excludedMember[0] = true;
                    return;
                }
                ConfigurationTotals config = configurations.computeIfAbsent(input.tableName(),
                        ignored -> new ConfigurationTotals(input.domain()));
                JsonNode snapshot = readSnapshot(input);
                long difference = number(snapshot, "differenceCount", input);
                String type = normalized(input.issueType());
                if (!type.isEmpty()) types.add(type);
                if (difference > 0 && normalized(input.defectRepairDate()).isEmpty()) {
                    config.issuesByType.merge(type, 1L, ReplayDatabaseIssueReportService::add);
                    if (previousBatch != null) unrepairedCandidates.put(input.id(), config);
                }
                if ("表级".equals(input.issueLevel())) {
                    config.hasTableInput = true;
                    config.total528 = Math.max(config.total528, number(snapshot, "total528", input));
                    config.totalCcbs = Math.max(config.totalCcbs, number(snapshot, "totalCcbs", input));
                    config.only528 = Math.max(config.only528, number(snapshot, "only528Count", input));
                    config.onlyCcbs = Math.max(config.onlyCcbs, number(snapshot, "onlyCcbsCount", input));
                    if (difference > 0 && !input.approvedNoAction()) config.hasBlockingTableDifference = true;
                    if (snapshot.hasNonNull("sameKeyDifferentRowCount")) {
                        config.sameKeyDifferentRows = Math.max(config.sameKeyDifferentRows,
                                number(snapshot, "sameKeyDifferentRowCount", input));
                    } else config.sameKeyDifferentRowsUnknown = true;
                } else if ("字段级".equals(input.issueLevel())) {
                    config.fieldDifference = add(config.fieldDifference, difference);
                    if (difference > 0) {
                        String field = fieldKey(snapshot, input);
                        // Raw differences still validate the registration even after approval.
                        config.differingFields.add(field);
                        if (!input.approvedNoAction()) config.blockingFields.add(field);
                    }
                } else {
                    legacy[0] = true;
                }
            });
        }
        // Consume the selected stream completely before opening another Connector/J streaming result set.
        if (previousBatch != null && !unrepairedCandidates.isEmpty()) {
            dao.forEachImportedIssue(previousBatch, input -> {
                ConfigurationTotals config = unrepairedCandidates.remove(input.id());
                if (config == null || "不参与比对".equals(input.issueStatus())) return;
                if (number(readSnapshot(input), "differenceCount", input) > 0) {
                    config.previousUnrepairedIssues = add(config.previousUnrepairedIssues, 1);
                }
            });
        }
        // An existing batch with no retained inputs may be an old all-consistent import, not proof of zero compared tables.
        boolean tableMetricsComplete = batch == null || (configurations.isEmpty() ? excludedMember[0]
                : configurations.values().stream().allMatch(config -> config.hasTableInput));
        if (configurations.isEmpty() && !tableMetricsComplete) {
            domains.values().forEach(domain -> domain.sameKeyDifferentRowsUnknown = true);
        }
        aggregateBySource(configurations, dao.configurations(version, configurations.keySet()), domains);
        List<String> orderedDomains = new ArrayList<>(STANDARD_DOMAINS);
        domains.keySet().stream().filter(name -> !STANDARD_DOMAINS.contains(name)).sorted().forEach(orderedDomains::add);
        List<Row> rows = new ArrayList<>();
        DomainTotals total = new DomainTotals("合计");
        for (String name : orderedDomains) {
            DomainTotals current = domains.get(name);
            rows.add(current.row(types, tableMetricsComplete));
            total.include(current);
        }
        List<String> notes = new ArrayList<>(List.of(
                "统计批次：" + (batch == null ? "暂无已导入批次" : batch) + "；空批次参数取业务日期最新的已导入批次。",
                "汇总所选批次问题，不受列表分页、排序及其他列筛选影响。当前问题状态为不参与比对的记录排除在全部指标之外，历史批次使用相同规则。",
                "指标使用该批次最后一次导入仍实际出现的原始快照；旧数据没有该批次导入历史时使用当前批次快照。",
                "问题总数为所选批次差异笔数大于零、且当前缺陷修复日期为空（NULL、空串或仅空白）的表级及字段级问题数量；已填写修复日期的不计入。问题类型使用数据库当前实际值，不因状态或类型名称额外排除日期为空的问题。",
                "问题总数、未处理及各问题类型使用同一未修复问题范围，问题总数=未处理+各实际问题类型数量之和。未处理表示当前问题类型为空；排查进度=(问题总数-未处理)/问题总数，合计按总问题数计算，空数据为0%。",
                "同一领域内，同一来源表的不同下标合并为一张表。问题总数、未处理、各类问题及上一批遗留均按各配置的问题分别累计。",
                "有差异的问题只有当前状态为“无需处理”且审核通过（已审核）才按一致处理。待审核、未审核或仅填写修复日期均不算通过。历史批次也取导出时的审核结果。",
                "比对一致表数量要求所有参与下标的表级和字段级差异都通过。表级通过不能覆盖待审字段，字段全部通过也不能覆盖待审的表级差异。原始差异记录缺少对应字段明细时不算一致表。",
                "528总量、ccbs总量、两侧独有数及主键相同、字段不同的记录数取所选批次表明细原始数量，每个参与配置累计一次。",
                "字段总数按同一来源表各参与配置的登记字段名去重，不同表的同名字段分别计数。比对一致字段数量等于字段总数减去仍有未通过差异的字段数。同一字段只要有一个下标的差异未通过，就扣一次。表级问题不扣字段数。",
                previousBatch == null
                        ? "上一批遗留问题总数：无更早日期批次，遗留数为0。"
                        : "上一日期批次：" + previousBatch + "；取最近一个更早业务日期最后导入的批次，导入时间相同时按批次号倒序选择。上一批遗留问题总数与问题总数采用相同未修复口径，仅统计两批都实际有正差异、且当前缺陷修复日期为空的相同问题；所选批次没有出现的ID直接忽略，归所选批次领域。",
                version == null
                        ? "字段总数取各参与配置的当前唯一有效登记。缺登记或有多份有效登记时，字段总数和比对一致字段数量显示为—。"
                        : "登记历史版本为 " + version.versionNo() + "。只合并本批次实际参与配置在该版本中登记的字段，零字段计为0。",
                version == null
                        ? "领域取当前表人员清单；无领域映射的表保留在未分配领域。"
                        : "领域取本批次关联的登记历史版本，与参与表字段总数使用相同快照。"));
        if (total.sameKeyDifferentRowsUnknown) {
            notes.add("部分参与表未保存主键相同、字段不同的原始数量，对应领域及合计显示为—。需从原始Excel补回该批次每个配置的数量后重新生成。历史批次使用自己的导入快照。普通重新导入仍会执行现有的问题状态更新规则。");
        }
        if (total.fieldsInconsistent) notes.add("部分参与表的差异字段数量超过登记字段总数，字段来源与导入数据不匹配；对应领域及合计的比对一致字段数量显示为—，请核对登记版本或当前字段配置。");
        if (!tableMetricsComplete) notes.add("此批次含旧格式或遗留问题，缺少完整表级原始明细；528/ccbs总量、两侧独有数、参与表数、字段总数、比对一致字段数量及一致表数无法可靠还原，在汇总表显示为—，不以0代替未知值。字段差异和问题分类仍按已保存输入统计。");
        else if (legacy[0]) notes.add("此批次含旧格式问题级别（仅528/仅ccbs等），未知级别未作为字段级差异累计；表级指标仅使用完整表级原始明细。");
        return new ReplayDatabaseIssueReport(batch, new ArrayList<>(types), rows, total.row(types, tableMetricsComplete), notes,
                tableMetricsComplete, version == null ? null : version.versionNo(), previousBatch);
    }

    private static void aggregateBySource(Map<String, ConfigurationTotals> configurations,
                                          Map<String, ReplayDatabaseIssueReportDao.Configuration> registrations,
                                          Map<String, DomainTotals> domains) {
        // Execution volumes and issue identities belong to a configuration. Only coverage is shared by source.
        Map<SourceKey, SourceTotals> sources = new HashMap<>();
        configurations.forEach((code, config) -> {
            var registered = registrations.get(code);
            String domainName = normalized(registered == null ? config.fallbackDomain : registered.domain());
            if (domainName.isEmpty()) domainName = "未分配领域";
            DomainTotals domain = domains.computeIfAbsent(domainName, DomainTotals::new);
            domain.include(config);
            if (!config.hasTableInput) return;
            SourceKey key = registered == null ? new SourceKey(domainName, "", code)
                    : new SourceKey(domainName, registered.schemaName(), registered.sourceTable());
            SourceTotals source = sources.computeIfAbsent(key, ignored -> new SourceTotals());
            source.identical &= config.isIdentical();
            if (registered == null) {
                domain.fieldsUnknown = true;
            } else {
                source.fields.addAll(registered.fields());
                source.differingFields.addAll(config.differingFields);
                source.blockingFields.addAll(config.blockingFields);
                if (config.differingFields.size() > registered.fields().size()) domain.fieldsInconsistent = true;
            }
        });
        sources.forEach((key, source) -> domains.get(key.domain()).include(source));
    }

    private JsonNode readSnapshot(ReplayDatabaseIssueReportDao.ImportedIssue input) {
        try {
            JsonNode node = json.readTree(input.rawSnapshot());
            if (node == null || !node.isObject()) throw invalidSnapshot(input);
            return node;
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            throw invalidSnapshot(input);
        }
    }

    private long number(JsonNode snapshot, String field, ReplayDatabaseIssueReportDao.ImportedIssue input) {
        JsonNode value = snapshot.get(field);
        if (value == null || value.isNull()) return 0;
        try {
            if (!value.isNumber() && !value.isTextual()) throw new ArithmeticException();
            long result = new BigDecimal(value.asText()).longValueExact();
            if (result < 0) throw new ArithmeticException();
            return result;
        } catch (NumberFormatException | ArithmeticException exception) {
            throw invalidSnapshot(input);
        }
    }

    private IllegalArgumentException invalidSnapshot(ReplayDatabaseIssueReportDao.ImportedIssue input) {
        return new IllegalArgumentException("报表数据快照无效：问题 " + input.id() + "（表 " + input.tableName() + "）");
    }

    private static String normalized(String value) { return value == null ? "" : value.strip(); }
    private static long add(long left, long right) {
        try { return Math.addExact(left, right); }
        catch (ArithmeticException exception) { throw new IllegalArgumentException("报表汇总数值超出整数范围，请检查导入数据"); }
    }

    private static String fieldKey(JsonNode snapshot, ReplayDatabaseIssueReportDao.ImportedIssue input) {
        String name = normalized(snapshot.path("fieldName").asText(""));
        if (name.isEmpty()) name = normalized(input.fieldName());
        // Pre-projection records without a field name must not collapse into a single blank field.
        return name.isEmpty() ? "#" + input.id() : name.toLowerCase(Locale.ROOT);
    }

    private static final class ConfigurationTotals {
        final String fallbackDomain;
        boolean hasTableInput;
        boolean hasBlockingTableDifference;
        long total528, totalCcbs, only528, onlyCcbs, fieldDifference;
        long sameKeyDifferentRows, previousUnrepairedIssues;
        boolean sameKeyDifferentRowsUnknown;
        final Set<String> differingFields = new HashSet<>();
        final Set<String> blockingFields = new HashSet<>();
        final Map<String, Long> issuesByType = new HashMap<>();
        ConfigurationTotals(String fallbackDomain) { this.fallbackDomain = fallbackDomain; }

        boolean isIdentical() {
            // As in the importer, each differing row must contribute to at least one field count.
            // Once the field differences are approved, the raw row count is not a separate issue.
            return !hasBlockingTableDifference && blockingFields.isEmpty() && fieldDifference >= sameKeyDifferentRows;
        }
    }

    private record SourceKey(String domain, String schema, String table) {}

    private static final class SourceTotals {
        boolean identical = true;
        final Set<String> fields = new HashSet<>();
        final Set<String> differingFields = new HashSet<>();
        final Set<String> blockingFields = new HashSet<>();
    }

    private static final class DomainTotals {
        final String name;
        long total528, totalCcbs, only528, onlyCcbs, fieldDifference, tables, fields, identical, issues, unprocessed;
        boolean fieldsUnknown;
        boolean fieldsInconsistent;
        long identicalFields, previousUnrepairedIssues;
        long sameKeyDifferentRows;
        boolean sameKeyDifferentRowsUnknown;
        final Map<String, Long> types = new HashMap<>();
        DomainTotals(String name) { this.name = name; }
        void include(ConfigurationTotals config) {
            config.issuesByType.forEach((type, count) -> {
                issues = add(issues, count);
                if (type.isEmpty()) unprocessed = add(unprocessed, count);
                else types.merge(type, count, ReplayDatabaseIssueReportService::add);
            });
            previousUnrepairedIssues = add(previousUnrepairedIssues, config.previousUnrepairedIssues);
            fieldDifference = add(fieldDifference, config.fieldDifference);
            total528 = add(total528, config.total528);
            totalCcbs = add(totalCcbs, config.totalCcbs);
            only528 = add(only528, config.only528);
            onlyCcbs = add(onlyCcbs, config.onlyCcbs);
            sameKeyDifferentRows = add(sameKeyDifferentRows, config.sameKeyDifferentRows);
            sameKeyDifferentRowsUnknown |= !config.hasTableInput || config.sameKeyDifferentRowsUnknown;
        }
        void include(SourceTotals source) {
            tables = add(tables, 1);
            if (source.identical) identical = add(identical, 1);
            fields = add(fields, source.fields.size());
            if (source.differingFields.size() > source.fields.size()) fieldsInconsistent = true;
            else identicalFields = add(identicalFields, source.fields.size() - source.blockingFields.size());
        }
        void include(DomainTotals other) {
            total528 = add(total528, other.total528); totalCcbs = add(totalCcbs, other.totalCcbs);
            only528 = add(only528, other.only528); onlyCcbs = add(onlyCcbs, other.onlyCcbs);
            fieldDifference = add(fieldDifference, other.fieldDifference); tables = add(tables, other.tables);
            fields = add(fields, other.fields); identical = add(identical, other.identical);
            identicalFields = add(identicalFields, other.identicalFields);
            previousUnrepairedIssues = add(previousUnrepairedIssues, other.previousUnrepairedIssues);
            issues = add(issues, other.issues); unprocessed = add(unprocessed, other.unprocessed);
            fieldsUnknown |= other.fieldsUnknown;
            fieldsInconsistent |= other.fieldsInconsistent;
            sameKeyDifferentRows = add(sameKeyDifferentRows, other.sameKeyDifferentRows);
            sameKeyDifferentRowsUnknown |= other.sameKeyDifferentRowsUnknown;
            other.types.forEach((key, value) -> types.merge(key, value, ReplayDatabaseIssueReportService::add));
        }
        Row row(Iterable<String> catalog, boolean tableMetricsComplete) {
            Map<String, Long> counts = new LinkedHashMap<>();
            catalog.forEach(type -> counts.put(type, types.getOrDefault(type, 0L)));
            return new Row(name, total528, totalCcbs, only528, onlyCcbs, fieldDifference, tables,
                    fieldsUnknown ? null : fields, identical, issues, unprocessed, counts,
                    sameKeyDifferentRowsUnknown ? null : sameKeyDifferentRows,
                    !tableMetricsComplete || fieldsUnknown || fieldsInconsistent ? null : identicalFields,
                    previousUnrepairedIssues);
        }
    }
}
