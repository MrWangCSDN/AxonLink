package com.axonlink.ai.replay.dbissue.report;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Reads batch inputs without loading the complete issue snapshot table into application memory. */
@Repository
public class ReplayDatabaseIssueReportDao {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readTransaction;

    public ReplayDatabaseIssueReportDao(@Qualifier("diiResultJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        readTransaction = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        readTransaction.setReadOnly(true);
        readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public <T> T readConsistently(Supplier<T> work) {
        return readTransaction.execute(status -> work.get());
    }

    public List<String> listBatchNames() {
        return jdbc.queryForList("SELECT batch_no FROM dii_replay_database_issue_batch "
                + "ORDER BY batch_date DESC, imported_at DESC, batch_no DESC", String.class);
    }

    String latestBatchName() {
        var names = jdbc.queryForList("SELECT batch_no FROM dii_replay_database_issue_batch "
                + "ORDER BY batch_date DESC, imported_at DESC, batch_no DESC LIMIT 1", String.class);
        return names.isEmpty() ? null : names.get(0);
    }

    String previousDateBatchName(String batchNo) {
        var names = jdbc.queryForList("SELECT batch_no FROM dii_replay_database_issue_batch "
                + "WHERE batch_date < (SELECT batch_date FROM dii_replay_database_issue_batch WHERE batch_no=?) "
                + "ORDER BY batch_date DESC, imported_at DESC, batch_no DESC LIMIT 1", String.class, batchNo);
        return names.isEmpty() ? null : names.get(0);
    }

    boolean batchExists(String batchNo) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_database_issue_batch WHERE batch_no=?", Long.class, batchNo) > 0;
    }

    record RegistrationVersion(long id, String versionNo) {}

    RegistrationVersion registrationVersion(String batchNo) {
        List<Long> bindings = jdbc.query("SELECT registration_version_id FROM dii_replay_database_issue_batch WHERE batch_no=?",
                (rs, index) -> rs.getObject("registration_version_id", Long.class), batchNo);
        if (bindings.isEmpty() || bindings.get(0) == null) return null;
        long versionId = bindings.get(0);
        List<String> versions = jdbc.queryForList("SELECT version_no FROM dii_replay_db_compare_version WHERE id=?", String.class, versionId);
        if (versions.isEmpty()) throw new IllegalArgumentException("批次 " + batchNo + " 关联的登记版本不存在，请核对历史版本绑定");
        return new RegistrationVersion(versionId, versions.get(0));
    }

    List<String> currentIssueTypes() {
        return jdbc.queryForList("SELECT DISTINCT TRIM(issue_type) FROM dii_replay_database_issue "
                + "WHERE issue_status<>'不参与比对' AND issue_type IS NOT NULL AND TRIM(issue_type)<>'' ORDER BY TRIM(issue_type)", String.class);
    }

    record ImportedIssue(long id, String tableName, String fieldName, String issueLevel, String issueType, String issueStatus,
                         String reviewStatus, String domain, String rawSnapshot, String defectRepairDate) {
        boolean approvedNoAction() {
            return "无需处理".equals(issueStatus) && "已审核".equals(reviewStatus);
        }
    }

    void forEachImportedIssue(String batchNo, Consumer<ImportedIssue> consumer) {
        String sql = """
                WITH ranked_imports AS (
                    SELECT issue_id, incoming_snapshot,
                           ROW_NUMBER() OVER (PARTITION BY issue_id ORDER BY operation_at DESC, id DESC) AS rn
                    FROM dii_replay_database_issue_history
                    WHERE batch_no=? AND import_event=1
                )
                SELECT i.id, LOWER(i.table_name) AS table_name, i.field_name, i.issue_level, i.issue_type, i.issue_status,
                       i.review_status, p.domain_name, i.defect_repair_date,
                       CASE WHEN h.issue_id IS NULL THEN i.data_snapshot ELSE h.incoming_snapshot END AS raw_snapshot
                FROM dii_replay_database_issue i
                LEFT JOIN ranked_imports h ON h.issue_id=i.id AND h.rn=1
                LEFT JOIN dii_replay_database_table_person p ON p.table_name=LOWER(i.table_name)
                WHERE (h.issue_id IS NOT NULL AND h.incoming_snapshot IS NOT NULL)
                   OR (h.issue_id IS NULL AND i.batch_no=?)
                """;
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            statement.setString(1, batchNo);
            statement.setString(2, batchNo);
            // Connector/J requires this sentinel to stream a forward-only result rather than buffer all snapshots.
            boolean mysql = connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("mysql");
            statement.setFetchSize(mysql ? Integer.MIN_VALUE : 200);
            return statement;
        }, (RowCallbackHandler) rs -> consumer.accept(new ImportedIssue(
                rs.getLong("id"), rs.getString("table_name"), rs.getString("field_name"), rs.getString("issue_level"),
                rs.getString("issue_type"), rs.getString("issue_status"), rs.getString("review_status"),
                rs.getString("domain_name"), rs.getString("raw_snapshot"), rs.getString("defect_repair_date"))));
    }

    record Configuration(long id, String schemaName, String sourceTable, String domain, Set<String> fields) {}

    /** Resolve only participating codes. A real source table may itself end in a numeric suffix. */
    Map<String, Configuration> configurations(RegistrationVersion version, Collection<String> codes) {
        String query = version == null ? """
                SELECT r.id, LOWER(r.table_name) AS code, LOWER(TRIM(r.schema_name)) AS schema_name,
                       LOWER(COALESCE(NULLIF(TRIM(r.source_table_name), ''), r.table_name)) AS source_name,
                       p.domain_name, LOWER(TRIM(f.column_name)) AS field_name
                FROM dii_replay_db_compare_registration r
                LEFT JOIN dii_replay_db_compare_field f ON f.registration_id=r.id
                LEFT JOIN dii_replay_database_table_person p
                    ON p.table_name=LOWER(COALESCE(NULLIF(TRIM(r.source_table_name), ''), r.table_name))
                WHERE r.deleted=0 AND LOWER(r.table_name) IN (%s)
                """ : """
                SELECT t.id, LOWER(t.table_name) AS code, LOWER(TRIM(t.schema_name)) AS schema_name,
                       LOWER(COALESCE(NULLIF(TRIM(t.source_table_name), ''), t.table_name)) AS source_name,
                       t.domain_name, LOWER(TRIM(f.column_name)) AS field_name
                FROM dii_replay_db_compare_version_table t
                LEFT JOIN dii_replay_db_compare_version_field f ON f.version_table_id=t.id
                WHERE t.version_id=? AND LOWER(t.table_name) IN (%s)
                """;
        Map<String, Configuration> result = new HashMap<>();
        List<String> names = new ArrayList<>(codes);
        for (int start = 0; start < names.size(); start += 200) {
            var batch = names.subList(start, Math.min(names.size(), start + 200));
            List<Object> args = new ArrayList<>();
            if (version != null) args.add(version.id());
            args.addAll(batch);
            jdbc.query(query.formatted(String.join(",", Collections.nCopies(batch.size(), "?"))), (RowCallbackHandler) rs -> {
                String code = rs.getString("code");
                long id = rs.getLong("id");
                if (!result.containsKey(code)) {
                    result.put(code, new Configuration(id, rs.getString("schema_name"), rs.getString("source_name"),
                            rs.getString("domain_name"), new HashSet<>()));
                }
                Configuration config = result.get(code);
                if (config == null) return;
                if (config.id() != id) {
                    if (version != null) throw new IllegalArgumentException("登记版本 " + version.versionNo() + " 存在同名多份表配置 " + code);
                    // Ambiguous active registrations have an unknown field count, just like missing ones.
                    result.put(code, null);
                    return;
                }
                String field = rs.getString("field_name");
                if (field != null) config.fields().add(field);
            }, args.toArray());
        }
        if (version != null) {
            for (String code : codes) {
                if (!result.containsKey(code)) throw new IllegalArgumentException("登记版本 " + version.versionNo() + " 缺少表 " + code);
            }
        }
        return result;
    }
}
