package com.axonlink.ai.daoindex.sqlinspect.service;

import com.axonlink.ai.daoindex.sqlinspect.analyzer.SqlPredicateAnalyzer;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSlowSqlDao;
import com.axonlink.ai.daoindex.sqlinspect.slowsql.SlowSqlParser;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 管理整轮不可变输入和逐条 Agent 结果。所有查询使用 DAO 巡检结果库。 */
@Service
public class SlowSqlAiReportService {
    private final JdbcTemplate jdbc;
    private final DiiSlowSqlDao observations;
    private final SqlPredicateAnalyzer sqlAnalyzer = new SqlPredicateAnalyzer();
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;

    public record RunRequest(String round, String environment, LocalDate weekStart, String skillVersion,
                             Integer analysisRevision, Long sourceVersion) {}

    public record ResultRequest(String status, String summary, String evidence, String recommendation,
                                String acceptance, String weeklyNote) {}

    private static final String RUN_COLUMNS = """
            r.id AS "runId", r.round_name AS round, r.environment, r.week_start AS "weekStart",
            r.source_version AS "sourceVersion", r.skill_version AS "skillVersion",
            r.analysis_revision AS "analysisRevision", r.target_count AS total, r.created_at AS "createdAt",
            m.source_version AS "currentVersion"
            """;
    private static final String RUN_FROM = """
             FROM dii_slow_sql_ai_run r JOIN dii_slow_sql_ai_round m ON m.round_name=r.round_name
            """;
    private static final String TARGET_COLUMNS = """
            t.id AS "targetId", t.service_name AS "serviceName", t.abstract_hash AS "abstractHash",
            t.abstract_sql AS "abstractSql", t.domain, t.biz_type AS "bizType", t.max_time_ms AS "maxTimeMs",
            t.exec_count AS "execCount", t.source_location AS "sourceLocation", t.repeat_rounds AS "repeatRounds",
            t.observed_imported_at AS "importedAt", t.status, t.summary, t.evidence, t.recommendation,
            t.acceptance, t.weekly_note AS "weeklyNote", t.analyzed_at AS "analyzedAt"
            """;
    private static final String TARGET_FROM = RUN_FROM + " JOIN dii_slow_sql_ai_target t ON t.run_id=r.id ";

    public SlowSqlAiReportService(@Qualifier("diiResultJdbcTemplate") JdbcTemplate jdbc, DiiSlowSqlDao observations) {
        this.jdbc = jdbc;
        this.observations = observations;
        var manager = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        writes = new TransactionTemplate(manager);
        reads = new TransactionTemplate(manager);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Map<String, Object> rounds(int page, int size) {
        long offset = offset(page, size);
        return reads.execute(tx -> {
            Long total = jdbc.queryForObject("SELECT COUNT(DISTINCT round) FROM dii_slow_sql", Long.class);
            var items = jdbc.queryForList("""
                    SELECT s.round, COALESCE(m.source_version,0) AS "sourceVersion",
                           m.environment, m.week_start AS "weekStart", MAX(s.imported_at) AS "importedAt",
                           COUNT(*) AS total
                      FROM dii_slow_sql s LEFT JOIN dii_slow_sql_ai_round m ON m.round_name=s.round
                     GROUP BY s.round, m.source_version, m.environment, m.week_start
                     ORDER BY MAX(s.imported_at) DESC, MAX(s.id) DESC LIMIT ? OFFSET ?
                    """, size, offset);
            return Map.of("total", total, "items", items, "page", page, "size", size);
        });
    }

    public Map<String, Object> openRun(RunRequest request) {
        String round = required(request.round(), "轮次", 20);
        String env = DiiSlowSqlDao.normalizeEnvironment(required(request.environment(), "环境", 64));
        LocalDate monday = monday(request.weekStart());
        String skill = required(request.skillVersion(), "Skill 版本", 120);
        int revision = request.analysisRevision() == null ? 1 : request.analysisRevision();
        if (revision < 1) throw new IllegalArgumentException("分析修订号须为正整数");
        return writes.execute(tx -> {
            var binding = observations.lockRound(round);
            long version = ((Number) binding.get("source_version")).longValue();
            if (request.sourceVersion() != null && request.sourceVersion() != version) {
                throw conflict("轮次已重导，请重新读取轮次并核对环境");
            }
            if (binding.get("environment") != null && !env.equals(binding.get("environment"))) {
                throw conflict("请求环境与轮次来源环境不一致");
            }
            if (binding.get("week_start") != null && !monday.toString().equals(binding.get("week_start").toString())) {
                throw conflict("该轮次已绑定报告周 " + binding.get("week_start"));
            }
            var ids = jdbc.queryForList("SELECT id FROM dii_slow_sql_ai_run WHERE round_name=? "
                    + "AND source_version=? AND skill_version=? AND analysis_revision=?", Long.class,
                    round, version, skill, revision);
            if (!ids.isEmpty()) return run(ids.get(0));
            jdbc.update("UPDATE dii_slow_sql_ai_round SET environment=?, week_start=? WHERE round_name=?",
                    env, Date.valueOf(monday), round);
            jdbc.update("INSERT INTO dii_slow_sql_ai_run "
                    + "(round_name,environment,week_start,source_version,skill_version,analysis_revision) "
                    + "VALUES (?,?,?,?,?,?)", round, env, Date.valueOf(monday), version, skill, revision);
            long runId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            int count = jdbc.update("""
                    INSERT INTO dii_slow_sql_ai_target
                        (run_id, service_name, abstract_hash, abstract_sql, domain, biz_type, max_time_ms,
                         exec_count, exec_params, source_location, repeat_rounds, observed_imported_at)
                    SELECT ?, service_name, abstract_hash, abstract_sql, domain, biz_type, max_time_cost_ms,
                           exec_count, exec_params, source_location, repeat_rounds, imported_at
                      FROM dii_slow_sql WHERE round=? ORDER BY id
                    """, runId, round);
            if (count == 0) throw missing("当前轮次没有可分析的慢 SQL");
            jdbc.update("UPDATE dii_slow_sql_ai_run SET target_count=? WHERE id=?", count, runId);
            return run(runId);
        });
    }

    private Map<String, Object> run(long runId) {
        var rows = jdbc.queryForList("SELECT " + RUN_COLUMNS + RUN_FROM + " WHERE r.id=?", runId);
        if (rows.isEmpty()) throw missing("分析版本不存在");
        return labelVersion(rows.get(0));
    }

    public Map<String, Object> targets(long runId, int page, int size) {
        long offset = offset(page, size);
        return reads.execute(tx -> {
            var run = run(runId);
            var items = jdbc.queryForList("SELECT " + TARGET_COLUMNS + ", t.exec_params AS params "
                    + "FROM dii_slow_sql_ai_target t WHERE run_id=? ORDER BY t.id LIMIT ? OFFSET ?", runId, size, offset);
            var response = new LinkedHashMap<>(run);
            response.put("page", page);
            response.put("size", size);
            response.put("items", items);
            return response;
        });
    }

    public Map<String, Object> save(long runId, long targetId, ResultRequest input) {
        String status = required(input.status(), "结果状态", 20);
        if (!Set.of("ANALYZED", "NEEDS_EVIDENCE", "UNUSABLE").contains(status)) {
            throw new IllegalArgumentException("无效的分析结果状态");
        }
        boolean analyzed = "ANALYZED".equals(status);
        var result = new ResultRequest(status, required(input.summary(), "诊断摘要", 32000),
                resultText(input.evidence(), "证据", analyzed),
                resultText(input.recommendation(), "优化建议", analyzed),
                resultText(input.acceptance(), "验收条件", analyzed),
                required(input.weeklyNote(), "周报说明", 32000));
        return writes.execute(tx -> {
            var rows = jdbc.query("SELECT status,summary,evidence,recommendation,acceptance,weekly_note "
                            + "FROM dii_slow_sql_ai_target WHERE run_id=? AND id=? FOR UPDATE",
                    (rs, i) -> new ResultRequest(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6)), runId, targetId);
            if (rows.isEmpty()) throw missing("分析版本中没有该目标");
            var previous = rows.get(0);
            if ("PENDING".equals(previous.status())) {
                jdbc.update("UPDATE dii_slow_sql_ai_target SET status=?,summary=?,evidence=?,recommendation=?,"
                                + "acceptance=?,weekly_note=?,analyzed_at=CURRENT_TIMESTAMP WHERE run_id=? AND id=?",
                        result.status(), result.summary(), result.evidence(), result.recommendation(),
                        result.acceptance(), result.weeklyNote(), runId, targetId);
            } else if (!previous.equals(result)) {
                throw conflict("该版本已保存不同的诊断，请创建新的分析修订后回写");
            }
            return Map.of("runId", runId, "targetId", targetId, "status", status);
        });
    }

    /** 按台账可见范围读取本轮采集记录，完整业务键定位时含低频行。 */
    public Map<String, Object> roundObservations(String round, String serviceName, String abstractHash,
                                                 int page, int size) {
        long offset = offset(page, size);
        String roundName = required(round, "轮次", 20);
        return reads.execute(tx -> {
            String scope = " FROM dii_slow_sql s WHERE s.round=? ";
            List<Object> args = new ArrayList<>();
            args.add(roundName);
            scope += targetFilters("s", serviceName, abstractHash, true, args);
            var summary = jdbc.queryForMap("""
                    SELECT COUNT(*) AS total, COALESCE(SUM(s.exec_count),0) AS "execCount",
                           COALESCE(MAX(s.max_time_cost_ms),0) AS "maxTimeMs"
                    """ + scope, args.toArray());
            args.add(size);
            args.add(offset);
            var items = jdbc.queryForList("""
                    SELECT s.id AS "observationId", s.round, s.service_name AS "serviceName",
                           s.abstract_hash AS "abstractHash", s.abstract_sql AS "abstractSql",
                           s.domain, s.biz_type AS "bizType", s.max_time_cost_ms AS "maxTimeMs",
                           s.exec_count AS "execCount", s.source_location AS "sourceLocation",
                           s.repeat_rounds AS "repeatRounds", s.imported_at AS "importedAt"
                    """ + scope + " ORDER BY s.max_time_cost_ms DESC,s.id LIMIT ? OFFSET ?", args.toArray());
            items.forEach(this::addCardMetadata);
            return Map.of("summary", summary, "total", summary.get("total"), "items", items,
                    "page", page, "size", size);
        });
    }

    /** 同一轮次选最新任务；指定 runId 时按该历史版本查看。汇总和分页取同一事务快照。 */
    public Map<String, Object> report(LocalDate weekStart, String round, Long runId, String serviceName,
                                      String abstractHash, int page, int size) {
        return report(weekStart, round, runId, serviceName, abstractHash, page, size, false);
    }

    public Map<String, Object> report(LocalDate weekStart, String round, Long runId, String serviceName,
                                      String abstractHash, int page, int size, boolean ledgerView) {
        long offset = offset(page, size);
        if (weekStart != null) monday(weekStart);
        return reads.execute(tx -> {
            LocalDate week = weekStart;
            if (runId != null && week == null) week = LocalDate.parse(run(runId).get("weekStart").toString());
            if (week == null && (round == null || round.isBlank())) {
                Date latest = jdbc.queryForObject("SELECT MAX(week_start) FROM dii_slow_sql_ai_run", Date.class);
                if (latest != null) week = latest.toLocalDate();
            }
            List<Object> args = new ArrayList<>();
            String scope = " WHERE 1=1 ";
            if (week != null) {
                scope += " AND r.week_start=? ";
                args.add(Date.valueOf(week));
            }
            var rounds = jdbc.queryForList("SELECT DISTINCT r.round_name FROM dii_slow_sql_ai_run r "
                    + scope + " ORDER BY r.round_name DESC", String.class, args.toArray());
            if (round != null && !round.isBlank()) {
                scope += " AND r.round_name=? ";
                args.add(round.trim());
            }
            var versions = jdbc.queryForList("SELECT " + RUN_COLUMNS + RUN_FROM + scope
                    + " ORDER BY r.id DESC", args.toArray());
            versions.forEach(SlowSqlAiReportService::labelVersion);
            if (runId == null) {
                scope += " AND NOT EXISTS (SELECT 1 FROM dii_slow_sql_ai_run newer "
                        + "WHERE newer.round_name=r.round_name AND newer.id>r.id) ";
            } else {
                if (versions.stream().noneMatch(v -> ((Number) v.get("runId")).longValue() == runId)) {
                    throw missing("筛选范围内没有该分析版本");
                }
                scope += " AND r.id=? ";
                args.add(runId);
            }
            boolean currentRoundList = ledgerView && round != null && !round.isBlank() && weekStart == null && runId == null;
            scope += targetFilters("t", serviceName, abstractHash, currentRoundList, args);
            var summary = jdbc.queryForMap("""
                    SELECT COUNT(*) AS total, COUNT(CASE WHEN t.status='PENDING' THEN 1 END) AS pending,
                           COUNT(CASE WHEN t.status='ANALYZED' THEN 1 END) AS analyzed,
                           COUNT(CASE WHEN t.status='NEEDS_EVIDENCE' THEN 1 END) AS "needsEvidence",
                           COUNT(CASE WHEN t.status='UNUSABLE' THEN 1 END) AS unusable,
                           COALESCE(SUM(t.exec_count),0) AS "execCount", COALESCE(MAX(t.max_time_ms),0) AS "maxTimeMs"
                    """ + TARGET_FROM + scope, args.toArray());
            args.add(size);
            args.add(offset);
            var items = jdbc.queryForList("SELECT " + RUN_COLUMNS + "," + TARGET_COLUMNS + TARGET_FROM + scope
                    + " ORDER BY r.round_name DESC,t.max_time_ms DESC,t.id LIMIT ? OFFSET ?", args.toArray());
            items.forEach(SlowSqlAiReportService::labelVersion);
            if (weekStart == null && round != null && !round.isBlank()) {
                items.forEach(this::addCardMetadata);
            }
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("weekStart", week);
            report.put("rounds", rounds);
            report.put("versions", versions);
            report.put("summary", summary);
            report.put("items", items);
            report.put("total", summary.get("total"));
            report.put("page", page);
            report.put("size", size);
            return report;
        });
    }

    private String targetFilters(String alias, String serviceName, String abstractHash,
                                 boolean ledgerView, List<Object> args) {
        String filters = "";
        if (serviceName != null) {
            filters += " AND " + alias + ".service_name=? ";
            args.add(serviceName.trim());
        }
        boolean hasHash = abstractHash != null && !abstractHash.isBlank();
        if (hasHash) {
            filters += " AND " + alias + ".abstract_hash=? ";
            args.add(abstractHash.trim());
        }
        if (ledgerView && (serviceName == null || !hasHash)) {
            filters += observations.listFrequencyFilter(alias, args);
        }
        return filters;
    }

    private void addCardMetadata(Map<String, Object> row) {
        var sql = sqlAnalyzer.analyze((String) row.get("abstractSql"));
        row.put("sqlKind", switch (sql.kind) {
            case INSERT_VALUES, INSERT_SELECT -> "INSERT";
            default -> sql.kind.name();
        });
        row.put("tableNames", List.copyOf(sql.predicatesByTable.keySet()));
        String location = SlowSqlParser.normalizeLocation((String) row.get("sourceLocation"));
        row.put("sourceKind", location.isEmpty() ? null : SlowSqlParser.locationKindOf(location).name());
    }

    private static Map<String, Object> labelVersion(Map<String, Object> row) {
        long current = ((Number) row.remove("currentVersion")).longValue();
        row.put("currentSource", current == ((Number) row.get("sourceVersion")).longValue());
        return row;
    }

    private static LocalDate monday(LocalDate value) {
        if (value == null || value.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw new IllegalArgumentException("weekStart 须为报告周的周一，格式 YYYY-MM-DD");
        }
        return value;
    }

    private static String required(String value, String label, int max) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + "不能为空");
        value = value.trim();
        if (value.length() > max) throw new IllegalArgumentException(label + "不能超过 " + max + " 字符");
        return value;
    }

    private static String resultText(String value, String label, boolean mandatory) {
        if (!mandatory && (value == null || value.isBlank())) return null;
        return required(value, label, 32000);
    }

    private static long offset(int page, int size) {
        if (page < 1 || size < 1 || size > 200) throw new IllegalArgumentException("page 须大于 0，size 范围为 1 至 200");
        return ((long) page - 1) * size;
    }

    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
