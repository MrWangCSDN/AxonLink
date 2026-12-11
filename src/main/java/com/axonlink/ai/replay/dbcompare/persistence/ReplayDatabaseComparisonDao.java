package com.axonlink.ai.replay.dbcompare.persistence;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonCustomSqlCodec;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonKeys;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditDetail;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditEvent;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditGroup;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditOperation;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareChangeType;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.BdTssOverrides;
import com.axonlink.ai.replay.dbcompare.dto.BdTssProjection;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonVersionConflictException;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareGlobalCounts;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterResult;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListItem;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionTree;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareScopeFilterValue;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonConditionCodec;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Repository
public class ReplayDatabaseComparisonDao {

    private static final String FULL_TABLE_FILTER_VALUE = "__FULL_TABLE__";
    private static final String CUSTOM_SQL_FILTER_VALUE = "__CUSTOM_SQL__";

    public static final String EMPTY_FILTER_VALUE = "__EMPTY__";

    private static final int MAX_PAGE_SIZE = 200;
    private static final String REVISER_FILTER_EXPRESSION =
            "COALESCE(NULLIF(TRIM(p.developer_emp_nos),''),NULLIF(TRIM(p.developer_usernames),''),'" + EMPTY_FILTER_VALUE + "')";
    private static final String PERSON_JOIN = " LEFT JOIN dii_replay_database_table_person p ON p.table_name=LOWER(COALESCE(r.source_table_name,r.table_name)) ";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate configurationReadTemplate;
    private final ReplayDatabaseComparisonConditionCodec conditionCodec;
    private final ObjectMapper objectMapper;

    public ReplayDatabaseComparisonDao(JdbcTemplate diiResultJdbcTemplate) {
        this.jdbc = diiResultJdbcTemplate;
        this.conditionCodec = new ReplayDatabaseComparisonConditionCodec();
        this.objectMapper = new ObjectMapper().findAndRegisterModules();
        this.transactionTemplate = new TransactionTemplate(
                new DataSourceTransactionManager(diiResultJdbcTemplate.getDataSource()));
        this.configurationReadTemplate = new TransactionTemplate(
                new DataSourceTransactionManager(diiResultJdbcTemplate.getDataSource()));
        this.configurationReadTemplate.setReadOnly(true);
        this.configurationReadTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.configurationReadTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public boolean updatePartitioning(long id, long version, int partitionNum,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt) {
        return jdbc.update("UPDATE dii_replay_db_compare_registration SET partition_num=?,version=version+1,"
                        + "updated_by=?,updated_name=?,updated_at=? WHERE id=? AND version=? AND deleted=0",
                partitionNum, updatedBy, updatedName, updatedAt, id, version) == 1;
    }

    public long insertRegistration(ReplayDbCompareRegistration registration) {
        Long result = transactionTemplate.execute(status -> {
            long id = insertRegistrationRow(registration);
            insertFields(id, registration.fields(), registration.createdAt());
            return id;
        });
        if (result == null) {
            throw new IllegalStateException("创建数据库比对字段登记失败");
        }
        return result;
    }

    public ReplayDbCompareListPage search(ReplayDbCompareQuery query) {
        ReplayDbCompareQuery effective = query == null ? ReplayDbCompareQuery.empty(0, 50) : query;
        int page = Math.max(0, effective.page());
        int size = Math.min(Math.max(1, effective.size()), MAX_PAGE_SIZE);
        SqlFilter filter = buildRegistrationFilter(effective);
        long total = count(filter);
        List<Object> arguments = new ArrayList<>(filter.arguments());
        arguments.add(size);
        arguments.add(page * size);
        List<ReplayDbCompareListItem> items = jdbc.query("""
                        SELECT r.id,r.schema_name,r.table_name,r.table_comment,p.domain_name,
                               p.developer_emp_nos AS reviser_emp_no,p.developer_usernames AS reviser_username,
                               COALESCE(p.developer_display,'') AS reviser_name,
                               p.technology_owner_emp_nos AS group_owner_emp_no,
                               COALESCE(p.technology_owner_display,'') AS group_owner_name,
                               r.registered_date,r.version,r.where_condition_json,r.compare_limit,
                               r.order_by_primary_keys_json,r.partition_num,r.sample_limit,r.max_partition_num,r.comparison_key_json,
                               r.registration_type,r.source_table_name,r.custom_sql,r.result_columns_json,r.configuration_name
                          FROM dii_replay_db_compare_registration r
                          LEFT JOIN dii_replay_database_table_person p ON p.table_name=LOWER(COALESCE(r.source_table_name,r.table_name))
                        """ + filter.sql() + " ORDER BY r.table_name,r.id LIMIT ? OFFSET ?",
                (row, rowNumber) -> new ReplayDbCompareListItem(
                        row.getLong("id"), row.getString("schema_name"), row.getString("table_name"),
                        row.getString("table_comment"), row.getString("domain_name"),
                        row.getString("reviser_emp_no"), row.getString("reviser_username"),
                        row.getString("reviser_name"),
                        row.getString("group_owner_emp_no"), row.getString("group_owner_name"),
                        row.getDate("registered_date").toLocalDate(), row.getLong("version"), 0, List.of(),
                        conditionCodec.decode(row.getString("where_condition_json")),
                        row.getString("where_condition_json") != null,
                        nullableLong(row, "compare_limit"), null, List.of(),
                        decodeOrderingPrimaryKeys(row.getString("order_by_primary_keys_json")))
                                .withPartitionNum(row.getInt("partition_num")).withSampleLimit(java.util.Objects.requireNonNullElse(row.getObject("sample_limit", Integer.class), 100)).withMaxPartitionNum(row.getInt("max_partition_num")).withComparisonKey(ReplayDatabaseComparisonKeys.decode(row.getString("comparison_key_json")))
                                .withCustomSql(readCustomSql(row)).withConfigurationIdentity(readConfigurationIdentity(row)),
                arguments.toArray());
        ReplayDbCompareGlobalCounts globalCounts = findGlobalCounts();
        return new ReplayDbCompareListPage(
                withFieldPreviews(items), page, size, total,
                globalCounts.tableCount(), globalCounts.fieldCount(), globalCounts.customSqlCount());
    }

    public ReplayDbCompareGlobalCounts findGlobalCounts() {
        return jdbc.queryForObject("""
                        SELECT COUNT(DISTINCT r.id) AS table_count,
                               COUNT(f.id) AS field_count,
                               COUNT(DISTINCT CASE WHEN r.registration_type='CUSTOM_SQL' THEN r.id END) AS custom_sql_count
                          FROM dii_replay_db_compare_registration r
                          LEFT JOIN dii_replay_db_compare_field f ON f.registration_id = r.id
                         WHERE r.deleted = 0
                        """,
                (row, rowNumber) -> new ReplayDbCompareGlobalCounts(
                        row.getLong("table_count"), row.getLong("field_count"), row.getLong("custom_sql_count")));
    }

    public List<ReplayDbCompareListItem> findMetadataCandidates(ReplayDbCompareQuery query) {
        ReplayDbCompareQuery effective = query == null ? ReplayDbCompareQuery.empty(0, MAX_PAGE_SIZE) : query;
        SqlFilter filter = buildRegistrationFilter(effective);
        List<ReplayDbCompareListItem> items = jdbc.query("""
                        SELECT r.id,r.schema_name,r.table_name,r.table_comment,p.domain_name,
                               p.developer_emp_nos AS reviser_emp_no,p.developer_usernames AS reviser_username,
                               COALESCE(p.developer_display,'') AS reviser_name,
                               p.technology_owner_emp_nos AS group_owner_emp_no,
                               COALESCE(p.technology_owner_display,'') AS group_owner_name,
                               r.registered_date,r.version,r.where_condition_json,r.compare_limit,
                               r.order_by_primary_keys_json,r.partition_num,r.sample_limit,r.max_partition_num,r.comparison_key_json,
                               r.registration_type,r.source_table_name,r.custom_sql,r.result_columns_json,r.configuration_name
                          FROM dii_replay_db_compare_registration r
                          LEFT JOIN dii_replay_database_table_person p ON p.table_name=LOWER(COALESCE(r.source_table_name,r.table_name))
                        """ + filter.sql() + " ORDER BY r.table_name,r.id",
                (row, rowNumber) -> new ReplayDbCompareListItem(
                        row.getLong("id"), row.getString("schema_name"), row.getString("table_name"),
                        row.getString("table_comment"), row.getString("domain_name"),
                        row.getString("reviser_emp_no"), row.getString("reviser_username"),
                        row.getString("reviser_name"), row.getString("group_owner_emp_no"),
                        row.getString("group_owner_name"), row.getDate("registered_date").toLocalDate(),
                        row.getLong("version"), 0, List.of(),
                        conditionCodec.decode(row.getString("where_condition_json")),
                        row.getString("where_condition_json") != null,
                        nullableLong(row, "compare_limit"), null, List.of(),
                        decodeOrderingPrimaryKeys(row.getString("order_by_primary_keys_json")))
                                .withPartitionNum(row.getInt("partition_num")).withSampleLimit(java.util.Objects.requireNonNullElse(row.getObject("sample_limit", Integer.class), 100)).withMaxPartitionNum(row.getInt("max_partition_num")).withComparisonKey(ReplayDatabaseComparisonKeys.decode(row.getString("comparison_key_json")))
                                .withCustomSql(readCustomSql(row)).withConfigurationIdentity(readConfigurationIdentity(row)),
                filter.arguments().toArray());
        return withFieldPreviews(items);
    }

    public long count(ReplayDbCompareQuery query) {
        return count(buildRegistrationFilter(query == null ? ReplayDbCompareQuery.empty(0, 50) : query));
    }

    public List<ReplayDbCompareRegistration> findAllActiveWithFields() {
        List<ReplayDbCompareRegistration> registrations = jdbc.query(
                "SELECT * FROM dii_replay_db_compare_registration "
                        + "WHERE deleted=0 ORDER BY schema_name,table_name,id",
                (row, rowNumber) -> mapRegistration(row, List.of()));
        return withRegistrationFields(registrations);
    }

    public List<ReplayDbCompareRegistration> findActiveForBackfill(String schemaName, List<String> comparisonCodes) {
        var rows = new LinkedHashMap<Long, ReplayDbCompareRegistration>();
        for (int offset = 0; offset < comparisonCodes.size(); offset += 200) {
            var codes = comparisonCodes.subList(offset, Math.min(offset + 200, comparisonCodes.size()));
            var placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
            var parameters = new ArrayList<String>();
            parameters.add(schemaName);
            parameters.addAll(codes);
            var matches = jdbc.query("SELECT * FROM dii_replay_db_compare_registration "
                            + "WHERE deleted=0 AND schema_name=? AND table_name IN (" + placeholders + ")",
                    (row, number) -> mapRegistration(row, List.of()), parameters.toArray()).stream()
                    .filter(registration -> schemaName.equals(registration.schemaName())).toList();
            for (var row : withRegistrationFields(matches)) rows.put(row.id(), row);
        }
        return List.copyOf(rows.values());
    }

    private List<ReplayDbCompareRegistration> withRegistrationFields(List<ReplayDbCompareRegistration> registrations) {
        Map<Long, List<ReplayDbCompareField>> fields = findFieldsByRegistrationIds(
                registrations.stream().map(ReplayDbCompareRegistration::id).toList());
        return registrations.stream()
                .map(registration -> withFields(
                        registration, fields.getOrDefault(registration.id(), List.of())))
                .toList();
    }

    public ReplayDbCompareRegistration findByIdIncludingDeleted(long id) {
        List<ReplayDbCompareRegistration> rows = jdbc.query(
                "SELECT * FROM dii_replay_db_compare_registration WHERE id=?",
                (row, rowNumber) -> mapRegistration(row, List.of()), id);
        return rows.isEmpty() ? null : withFields(rows.get(0), findFields(id));
    }

    public ReplayDbCompareRegistration findBySchemaAndTable(String schemaName, String tableName) {
        List<Long> ids = jdbc.query("""
                        SELECT id FROM dii_replay_db_compare_registration
                         WHERE schema_name=? AND table_name=? LIMIT 1
                        """, (row, rowNumber) -> row.getLong(1),
                normalizeIdentifier(schemaName), normalizeIdentifier(tableName));
        return ids.isEmpty() ? null : findByIdIncludingDeleted(ids.get(0));
    }

    /** Metadata searches identify a physical source; a comparison code can belong to another source. */
    public ReplayDbCompareRegistration findFirstBySchemaAndSource(String schemaName, String sourceTableName) {
        List<Long> ids = jdbc.query("""
                SELECT id FROM dii_replay_db_compare_registration
                 WHERE schema_name=? AND LOWER(COALESCE(NULLIF(source_table_name,''),table_name))=?
                 ORDER BY deleted ASC, CASE WHEN table_name=? THEN 0 ELSE 1 END, id ASC LIMIT 1
                """, (row, rowNumber) -> row.getLong(1), normalizeIdentifier(schemaName),
                normalizeIdentifier(sourceTableName), normalizeIdentifier(sourceTableName));
        return ids.isEmpty() ? null : findByIdIncludingDeleted(ids.get(0));
    }

    /** All active configurations for one physical source, independent of list filters and pagination. */
    public List<ReplayDbCompareRegistration> findActiveBySchemaAndSourceWithFields(
            String schemaName, String sourceTableName) {
        String canonicalSource = normalizeIdentifier(sourceTableName);
        return configurationReadTemplate.execute(status -> {
            List<ReplayDbCompareRegistration> registrations = jdbc.query("""
                    SELECT * FROM dii_replay_db_compare_registration
                     WHERE schema_name=? AND COALESCE(NULLIF(source_table_name,''),table_name)=?
                       AND deleted=0
                     ORDER BY CASE WHEN table_name=? THEN 0 ELSE 1 END, id ASC
                    """, (row, rowNumber) -> mapRegistration(row, List.of()), normalizeIdentifier(schemaName),
                    canonicalSource, canonicalSource).stream()
                    // Result databases may use a case-insensitive collation; physical sources must still match exactly.
                    .filter(registration -> canonicalSource.equals(registration.sourceTableName()))
                    .toList();
            Map<Long, List<ReplayDbCompareField>> fields = findFieldsByRegistrationIds(
                    registrations.stream().map(ReplayDbCompareRegistration::id).toList());
            return registrations.stream()
                    .map(registration -> withFields(registration,
                            fields.getOrDefault(registration.id(), List.of())))
                    .toList();
        });
    }

    public List<ReplayDbCompareField> findFields(long registrationId) {
        return jdbc.query("""
                        SELECT column_name,column_comment,ordinal_position,primary_key,comparison_order
                          FROM dii_replay_db_compare_field
                         WHERE registration_id=?
                         ORDER BY comparison_order,id
                        """, (row, rowNumber) -> new ReplayDbCompareField(
                        row.getString("column_name"), row.getString("column_comment"),
                        row.getInt("ordinal_position"), row.getBoolean("primary_key"),
                        row.getInt("comparison_order")),
                registrationId);
    }

    public Map<Long, List<ReplayDbCompareField>> findFieldsByRegistrationIds(
            Collection<Long> registrationIds) {
        List<Long> ids = registrationIds == null ? List.of() : registrationIds.stream()
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new))
                .stream()
                .sorted()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<Long, List<ReplayDbCompareField>> result = new LinkedHashMap<>();
        ids.forEach(id -> result.put(id, new ArrayList<>()));
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        jdbc.query("""
                        SELECT registration_id,column_name,column_comment,ordinal_position,primary_key,comparison_order
                          FROM dii_replay_db_compare_field
                         WHERE registration_id IN (%s)
                         ORDER BY registration_id,comparison_order,id
                        """.formatted(placeholders),
                (org.springframework.jdbc.core.RowCallbackHandler) row -> result
                        .get(row.getLong("registration_id"))
                        .add(new ReplayDbCompareField(
                                row.getString("column_name"), row.getString("column_comment"),
                                row.getInt("ordinal_position"), row.getBoolean("primary_key"),
                                row.getInt("comparison_order"))),
                ids.toArray());
        return Collections.unmodifiableMap(result);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserName, LocalDateTime updatedAt) {
        return updateRegistration(id, expectedVersion, tableComment, domainName,
                groupOwnerEmpNo, groupOwnerName, registeredDate,
                reviserEmpNo, null, reviserName, updatedAt);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      LocalDateTime updatedAt) {
        return updateRegistration(id, expectedVersion, tableComment, domainName,
                groupOwnerEmpNo, groupOwnerName, registeredDate,
                reviserEmpNo, reviserUsername, reviserName,
                reviserEmpNo, reviserName, updatedAt);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET table_comment=?,domain_name=?,group_owner_emp_no=?,group_owner_name=?,
                               registered_date=?,reviser_emp_no=?,reviser_username=?,reviser_name=?,
                               updated_by=?,updated_name=?,updated_at=?,version=version+1
                         WHERE id=? AND version=? AND deleted=0
                        """, tableComment, domainName, groupOwnerEmpNo, groupOwnerName,
                Date.valueOf(registeredDate), reviserEmpNo, reviserUsername, reviserName,
                updatedBy, updatedName, Timestamp.valueOf(updatedAt),
                id, expectedVersion) == 1;
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit) {
        return updateRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo,
                groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName,
                updatedBy, updatedName, updatedAt, whereCondition, compareLimit, List.of());
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                      List<String> orderingPrimaryKeyNames) {
        return updateRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedBy, updatedName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, null);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                      List<String> orderingPrimaryKeyNames, Integer partitionNum) {
        return updateRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedBy, updatedName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, null);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                      List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit) {
        return updateRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedBy, updatedName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, sampleLimit, null);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                      List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit, ReplayDbCompareKeySelection comparisonKey) {
        return updateRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedBy, updatedName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, sampleLimit, comparisonKey, null);
    }

    public boolean updateRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                      String groupOwnerEmpNo, String groupOwnerName, java.time.LocalDate registeredDate,
                                      String reviserEmpNo, String reviserUsername, String reviserName,
                                      String updatedBy, String updatedName, LocalDateTime updatedAt,
                                      ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                      List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit, ReplayDbCompareKeySelection comparisonKey, Integer maxPartitionNum) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET table_comment=?,domain_name=?,group_owner_emp_no=?,group_owner_name=?,
                               registered_date=?,reviser_emp_no=?,reviser_username=?,reviser_name=?,
                               updated_by=?,updated_name=?,updated_at=?,where_condition_json=?,compare_limit=?,
                               order_by_primary_keys_json=?,partition_num=COALESCE(?,partition_num),sample_limit=COALESCE(?,sample_limit),max_partition_num=COALESCE(?,max_partition_num),comparison_key_json=COALESCE(?,comparison_key_json),
                               version=version+1
                         WHERE id=? AND version=? AND deleted=0
                        """, tableComment, domainName, groupOwnerEmpNo, groupOwnerName,
                Date.valueOf(registeredDate), reviserEmpNo, reviserUsername, reviserName,
                updatedBy, updatedName, Timestamp.valueOf(updatedAt),
                conditionCodec.encode(whereCondition), compareLimit,
                encodeOrderingPrimaryKeys(orderingPrimaryKeyNames), partitionNum, sampleLimit, maxPartitionNum, ReplayDatabaseComparisonKeys.encode(comparisonKey), id, expectedVersion) == 1;
    }

    public boolean updateBdBackfill(long id, long expectedVersion, String name, int partition, int sample,
                                    int maximum, ReplayDbCompareKeySelection key, ReplayDbCompareCustomSql changedSql,
                                    Long compareLimit, List<String> orderingKeys, String actor, String actorName,
                                    LocalDateTime now) {
        String sql = """
                UPDATE dii_replay_db_compare_registration
                   SET configuration_name=?, partition_num=?, sample_limit=?, max_partition_num=?,
                       comparison_key_json=?, compare_limit=?, order_by_primary_keys_json=?,
                       updated_by=?, updated_name=?, updated_at=?, version=version+1
                """;
        var values = new ArrayList<Object>(java.util.Arrays.asList(name, partition, sample, maximum,
                ReplayDatabaseComparisonKeys.encode(key), compareLimit, encodeOrderingPrimaryKeys(orderingKeys),
                actor, actorName, Timestamp.valueOf(now)));
        if (changedSql != null) {
            sql += ", registration_type='CUSTOM_SQL', source_table_name=?, custom_sql=?, result_columns_json=?, where_condition_json=NULL";
            values.add(changedSql.sourceTableName());
            values.add(changedSql.sql());
            values.add(ReplayDatabaseComparisonCustomSqlCodec.encodeColumns(changedSql));
        }
        values.add(id);
        values.add(expectedVersion);
        return jdbc.update(sql + " WHERE id=? AND version=? AND deleted=0", values.toArray()) == 1;
    }

    public boolean touchSystemUpdate(long id, long expectedVersion, LocalDateTime updatedAt) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET updated_by='SYSTEM',updated_name='系统',updated_at=?,version=version+1
                         WHERE id=? AND version=? AND deleted=0
                        """, Timestamp.valueOf(updatedAt), id, expectedVersion) == 1;
    }

    public boolean markDeleted(long id, long expectedVersion, String reason, String deletedBy,
                               String deletedName, LocalDateTime deletedAt) {
        return markDeleted(id, expectedVersion, reason, deletedBy, null, deletedName, deletedAt);
    }

    public boolean markDeleted(long id, long expectedVersion, String reason, String deletedBy,
                               String deletedUsername, String deletedName, LocalDateTime deletedAt) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET deleted=1,deleted_reason=?,deleted_by=?,deleted_at=?,
                               reviser_emp_no=?,reviser_username=?,reviser_name=?,updated_by=?,updated_name=?,updated_at=?,
                               version=version+1
                         WHERE id=? AND version=? AND deleted=0
                        """, reason, deletedBy, Timestamp.valueOf(deletedAt), deletedBy, deletedUsername, deletedName,
                deletedBy, deletedName, Timestamp.valueOf(deletedAt), id, expectedVersion) == 1;
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserName, LocalDateTime updatedAt) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName,
                groupOwnerEmpNo, groupOwnerName, registeredDate,
                reviserEmpNo, null, reviserName, updatedAt);
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET table_comment=?,domain_name=?,group_owner_emp_no=?,group_owner_name=?,
                               registered_date=?,deleted=0,deleted_reason=NULL,deleted_by=NULL,deleted_at=NULL,
                               reviser_emp_no=?,reviser_username=?,reviser_name=?,updated_by=?,updated_name=?,updated_at=?,
                               version=version+1
                         WHERE id=? AND version=? AND deleted=1
                        """, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, Date.valueOf(registeredDate),
                reviserEmpNo, reviserUsername, reviserName, reviserEmpNo, reviserName, Timestamp.valueOf(updatedAt),
                id, expectedVersion) == 1;
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo,
                groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName,
                updatedAt, whereCondition, compareLimit, List.of());
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                          List<String> orderingPrimaryKeyNames) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, null);
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                          List<String> orderingPrimaryKeyNames, Integer partitionNum) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, null);
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                          List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, sampleLimit, null);
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                          List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit, ReplayDbCompareKeySelection comparisonKey) {
        return reregisterRegistration(id, expectedVersion, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, registeredDate, reviserEmpNo, reviserUsername, reviserName, updatedAt, whereCondition, compareLimit, orderingPrimaryKeyNames, partitionNum, sampleLimit, comparisonKey, null);
    }

    public boolean reregisterRegistration(long id, long expectedVersion, String tableComment, String domainName,
                                          String groupOwnerEmpNo, String groupOwnerName,
                                          java.time.LocalDate registeredDate, String reviserEmpNo,
                                          String reviserUsername, String reviserName, LocalDateTime updatedAt,
                                          ReplayDbCompareConditionTree whereCondition, Long compareLimit,
                                          List<String> orderingPrimaryKeyNames, Integer partitionNum, Integer sampleLimit, ReplayDbCompareKeySelection comparisonKey, Integer maxPartitionNum) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET table_comment=?,domain_name=?,group_owner_emp_no=?,group_owner_name=?,
                               registered_date=?,deleted=0,deleted_reason=NULL,deleted_by=NULL,deleted_at=NULL,
                               reviser_emp_no=?,reviser_username=?,reviser_name=?,updated_by=?,updated_name=?,updated_at=?,
                               where_condition_json=?,compare_limit=?,order_by_primary_keys_json=?,partition_num=COALESCE(?,partition_num),sample_limit=COALESCE(?,sample_limit),max_partition_num=COALESCE(?,max_partition_num),comparison_key_json=COALESCE(?,comparison_key_json),version=version+1
                         WHERE id=? AND version=? AND deleted=1
                        """, tableComment, domainName, groupOwnerEmpNo, groupOwnerName, Date.valueOf(registeredDate),
                reviserEmpNo, reviserUsername, reviserName, reviserEmpNo, reviserName, Timestamp.valueOf(updatedAt),
                conditionCodec.encode(whereCondition), compareLimit,
                encodeOrderingPrimaryKeys(orderingPrimaryKeyNames), partitionNum, sampleLimit, maxPartitionNum, ReplayDatabaseComparisonKeys.encode(comparisonKey), id, expectedVersion) == 1;
    }

    public void replaceFields(long registrationId, List<ReplayDbCompareField> fields, LocalDateTime createdAt) {
        transactionTemplate.executeWithoutResult(status -> {
            clearFields(registrationId);
            insertFields(registrationId, fields, createdAt);
        });
    }

    public void clearFields(long registrationId) {
        jdbc.update("DELETE FROM dii_replay_db_compare_field WHERE registration_id=?", registrationId);
    }

    public long insertAuditEvent(ReplayDbCompareAuditEvent event) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO dii_replay_db_compare_audit_event
                    (registration_id,schema_name,table_name,operation,registration_version,change_count,reason,
                     operator_emp_no,operator_username,operator_name,operated_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, event.registrationId());
            statement.setString(2, normalizeIdentifier(event.schemaName()));
            statement.setString(3, normalizeIdentifier(event.tableName()));
            statement.setString(4, event.operation().name());
            statement.setLong(5, event.registrationVersion());
            statement.setInt(6, event.changeCount());
            statement.setString(7, event.reason());
            statement.setString(8, event.operatorEmpNo());
            statement.setString(9, event.operatorUsername());
            statement.setString(10, event.operatorName());
            statement.setTimestamp(11, Timestamp.valueOf(event.operatedAt()));
            return statement;
        }, holder);
        Number key = holder.getKey();
        if (key == null) {
            throw new IllegalStateException("创建数据库比对字段审计事件失败");
        }
        return key.longValue();
    }

    public void insertAuditDetails(long auditEventId, List<ReplayDbCompareAuditDetail> details,
                                   LocalDateTime createdAt) {
        if (details == null || details.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                        INSERT INTO dii_replay_db_compare_audit_detail
                        (audit_event_id,detail_order,change_type,field_code,field_label,
                         before_value,after_value,created_at)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, details, 500, (statement, detail) -> {
                    statement.setLong(1, auditEventId);
                    statement.setInt(2, detail.detailOrder());
                    statement.setString(3, detail.changeType().name());
                    statement.setString(4, detail.fieldCode());
                    statement.setString(5, detail.fieldLabel());
                    statement.setString(6, detail.beforeValue());
                    statement.setString(7, detail.afterValue());
                    statement.setTimestamp(8, Timestamp.valueOf(createdAt));
                });
    }

    public ReplayDbCompareAuditPage searchAuditEvents(ReplayDbCompareAuditQuery query) {
        ReplayDbCompareAuditQuery effective = query == null ? ReplayDbCompareAuditQuery.empty(0, 50) : query;
        int page = Math.max(0, effective.page());
        int size = Math.min(Math.max(1, effective.size()), MAX_PAGE_SIZE);
        SqlFilter filter = buildAuditFilter(effective);
        Long totalValue = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_audit_event e" + filter.sql(),
                Long.class, filter.arguments().toArray());
        long total = totalValue == null ? 0 : totalValue;
        List<Object> arguments = new ArrayList<>(filter.arguments());
        arguments.add(size);
        arguments.add(page * size);
        List<ReplayDbCompareAuditEvent> items = jdbc.query("""
                        SELECT * FROM dii_replay_db_compare_audit_event e
                        """ + filter.sql() + " ORDER BY e.operated_at DESC,e.id DESC LIMIT ? OFFSET ?",
                (row, rowNumber) -> new ReplayDbCompareAuditEvent(
                        row.getLong("id"), row.getLong("registration_id"), row.getString("schema_name"),
                        row.getString("table_name"), ReplayDbCompareAuditOperation.valueOf(row.getString("operation")),
                        row.getLong("registration_version"), row.getInt("change_count"), row.getString("reason"),
                        row.getString("operator_emp_no"), row.getString("operator_username"),
                        row.getString("operator_name"),
                        row.getTimestamp("operated_at").toLocalDateTime()),
                arguments.toArray());
        return new ReplayDbCompareAuditPage(items, page, size, total);
    }

    public long countAuditGroups(ReplayDbCompareAuditQuery query) {
        ReplayDbCompareAuditQuery effective = query == null ? ReplayDbCompareAuditQuery.empty(0, 20) : query;
        SqlFilter filter = buildGroupedAuditFilter(effective);
        Long value = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM (
                            SELECT e.schema_name,e.table_name
                              FROM dii_replay_db_compare_audit_event e
                              LEFT JOIN dii_replay_db_compare_registration r ON r.id=e.registration_id
                        """ + filter.sql() + " GROUP BY e.schema_name,e.table_name) grouped_audits",
                Long.class, filter.arguments().toArray());
        return value == null ? 0 : value;
    }

    public List<ReplayDbCompareAuditGroup> findAuditGroupPage(ReplayDbCompareAuditQuery query) {
        ReplayDbCompareAuditQuery effective = query == null ? ReplayDbCompareAuditQuery.empty(0, 20) : query;
        int page = Math.max(0, effective.page());
        int size = Math.min(Math.max(1, effective.size()), MAX_PAGE_SIZE);
        SqlFilter filter = buildGroupedAuditFilter(effective);
        List<Object> arguments = new ArrayList<>(filter.arguments());
        arguments.add(size);
        arguments.add(page * size);
        return jdbc.query("""
                        SELECT e.schema_name,e.table_name,
                               MAX(COALESCE(r.table_comment,'')) AS table_comment,
                               COUNT(*) AS matched_event_count,
                               MAX(e.operated_at) AS latest_operated_at,
                               MAX(e.id) AS latest_event_id
                          FROM dii_replay_db_compare_audit_event e
                          LEFT JOIN dii_replay_db_compare_registration r ON r.id=e.registration_id
                        """ + filter.sql() + """
                         GROUP BY e.schema_name,e.table_name
                         ORDER BY latest_operated_at DESC,latest_event_id DESC
                         LIMIT ? OFFSET ?
                        """, (row, rowNumber) -> new ReplayDbCompareAuditGroup(
                        row.getString("schema_name"), row.getString("table_name"), row.getString("table_comment"),
                        row.getLong("matched_event_count"), null, null, null,
                        row.getTimestamp("latest_operated_at").toLocalDateTime(), List.of()),
                arguments.toArray());
    }

    public List<ReplayDbCompareAuditEvent> findAuditEventsForGroups(
            ReplayDbCompareAuditQuery query,
            List<ReplayDbCompareAuditGroup> groups) {
        if (groups == null || groups.isEmpty()) {
            return List.of();
        }
        ReplayDbCompareAuditQuery effective = query == null ? ReplayDbCompareAuditQuery.empty(0, 20) : query;
        SqlFilter filter = buildGroupedAuditFilter(effective);
        StringBuilder sql = new StringBuilder("""
                SELECT e.* FROM dii_replay_db_compare_audit_event e
                LEFT JOIN dii_replay_db_compare_registration r ON r.id=e.registration_id
                """).append(filter.sql()).append(" AND (");
        List<Object> arguments = new ArrayList<>(filter.arguments());
        for (int index = 0; index < groups.size(); index++) {
            if (index > 0) {
                sql.append(" OR ");
            }
            sql.append("(e.schema_name=? AND e.table_name=?)");
            arguments.add(groups.get(index).schemaName());
            arguments.add(groups.get(index).tableName());
        }
        sql.append(") ORDER BY e.operated_at DESC,e.id DESC");
        return jdbc.query(sql.toString(), (row, rowNumber) -> new ReplayDbCompareAuditEvent(
                        row.getLong("id"), row.getLong("registration_id"), row.getString("schema_name"),
                        row.getString("table_name"), ReplayDbCompareAuditOperation.valueOf(row.getString("operation")),
                        row.getLong("registration_version"), row.getInt("change_count"), row.getString("reason"),
                        row.getString("operator_emp_no"), row.getString("operator_username"),
                        row.getString("operator_name"),
                        row.getTimestamp("operated_at").toLocalDateTime()),
                arguments.toArray());
    }

    public long countAuditEvents(ReplayDbCompareAuditQuery query) {
        SqlFilter filter = buildAuditFilter(query == null ? ReplayDbCompareAuditQuery.empty(0, 50) : query);
        Long value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_audit_event e" + filter.sql(),
                Long.class, filter.arguments().toArray());
        return value == null ? 0 : value;
    }

    public ReplayDbCompareHeaderFilterResult headerFilterOptions(ReplayDbCompareHeaderFilterRequest request) {
        HeaderColumn column = HeaderColumn.from(request.targetColumn());
        SqlFilter filter = buildRegistrationFilter(request.query(), column.queryKey());
        if ("whereCondition".equals(column.queryKey())) {
            return scopeHeaderFilterOptions(request, filter);
        }
        StringBuilder sql = new StringBuilder("SELECT ")
                .append(column.valueExpression()).append(" AS option_value,")
                .append(column.labelExpression()).append(" AS option_label,")
                .append("COUNT(DISTINCT r.id) AS option_count FROM dii_replay_db_compare_registration r ").append(PERSON_JOIN);
        if (column.fieldColumn()) {
            sql.append("JOIN dii_replay_db_compare_field hf ON hf.registration_id=r.id ");
        }
        sql.append(filter.sql());
        List<Object> arguments = new ArrayList<>(filter.arguments());
        if (hasText(request.keyword()) && !"whereCondition".equals(column.queryKey())) {
            sql.append(" AND LOWER(").append(column.searchExpression()).append(") LIKE ?");
            arguments.add(pattern(request.keyword()));
        }
        sql.append(" GROUP BY ").append(column.valueExpression()).append(',').append(column.labelExpression())
                .append(" ORDER BY option_count DESC,option_value");
        List<ReplayDbCompareHeaderFilterOption> all = jdbc.query(sql.toString(),
                (row, rowNumber) -> new ReplayDbCompareHeaderFilterOption(
                        row.getString("option_value"), row.getString("option_label"), row.getLong("option_count")),
                arguments.toArray());
        int limit = request.effectiveLimit();
        List<ReplayDbCompareHeaderFilterOption> options = all.stream().limit(limit).toList();
        return new ReplayDbCompareHeaderFilterResult(
                options, all.size(), count(filter), all.size() > options.size());
    }

    private ReplayDbCompareHeaderFilterResult scopeHeaderFilterOptions(
            ReplayDbCompareHeaderFilterRequest request,
            SqlFilter filter) {
        List<ScopeFilterRow> rows = jdbc.query("""
                        SELECT r.id,r.table_name,r.where_condition_json,r.compare_limit,r.registration_type
                          FROM dii_replay_db_compare_registration r
                          LEFT JOIN dii_replay_database_table_person p ON p.table_name=LOWER(COALESCE(r.source_table_name,r.table_name))
                        """ + filter.sql() + " ORDER BY r.table_name,r.id",
                (row, rowNumber) -> new ScopeFilterRow(
                        row.getLong("id"), row.getString("table_name"),
                        row.getString("where_condition_json"), nullableLong(row, "compare_limit"), row.getString("registration_type")),
                filter.arguments().toArray());
        Map<Long, List<ReplayDbCompareField>> fieldsByRegistration = findFieldsByRegistrationIds(
                rows.stream().map(ScopeFilterRow::id).toList());
        Map<String, Long> counts = new LinkedHashMap<>();
        for (ScopeFilterRow row : rows) {
            String value;
            if ("CUSTOM_SQL".equals(row.registrationType())) {
                value = CUSTOM_SQL_FILTER_VALUE;
            } else if (row.compareLimit() == null) {
                value = row.conditionJson() == null ? FULL_TABLE_FILTER_VALUE : row.conditionJson();
            } else {
                List<String> primaryKeys = fieldsByRegistration.getOrDefault(row.id(), List.of()).stream()
                        .filter(ReplayDbCompareField::primaryKey)
                        .sorted(java.util.Comparator.comparingInt(ReplayDbCompareField::comparisonOrder))
                        .map(ReplayDbCompareField::columnName)
                        .toList();
                value = new ReplayDbCompareScopeFilterValue(
                        row.tableName(), row.conditionJson(), row.compareLimit(), primaryKeys).encode();
            }
            counts.merge(value, 1L, Long::sum);
        }
        List<ReplayDbCompareHeaderFilterOption> all = counts.entrySet().stream()
                .map(entry -> new ReplayDbCompareHeaderFilterOption(
                        entry.getKey(), entry.getKey(), entry.getValue()))
                .toList();
        List<ReplayDbCompareHeaderFilterOption> options = all.stream()
                .limit(request.effectiveLimit())
                .toList();
        return new ReplayDbCompareHeaderFilterResult(
                options, all.size(), count(filter), all.size() > options.size());
    }

    public List<ReplayDbCompareAuditDetail> findAuditDetails(long auditEventId) {
        return jdbc.query("""
                        SELECT * FROM dii_replay_db_compare_audit_detail
                         WHERE audit_event_id=?
                         ORDER BY detail_order,id
                        """, (row, rowNumber) -> new ReplayDbCompareAuditDetail(
                        row.getLong("id"), row.getLong("audit_event_id"), row.getInt("detail_order"),
                        ReplayDbCompareChangeType.valueOf(row.getString("change_type")),
                        row.getString("field_code"), row.getString("field_label"),
                        row.getString("before_value"), row.getString("after_value"),
                        row.getTimestamp("created_at").toLocalDateTime()),
                auditEventId);
    }

    private long insertRegistrationRow(ReplayDbCompareRegistration registration) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO dii_replay_db_compare_registration
                    (schema_name,table_name,table_comment,domain_name,reviser_emp_no,reviser_username,reviser_name,
                     group_owner_emp_no,group_owner_name,registered_date,deleted,deleted_reason,deleted_by,deleted_at,
                     version,created_by,created_name,created_at,updated_by,updated_name,updated_at,
                     where_condition_json,compare_limit,order_by_primary_keys_json,partition_num,sample_limit,comparison_key_json,
                     registration_type,source_table_name,custom_sql,result_columns_json,max_partition_num,configuration_name)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, normalizeIdentifier(registration.schemaName()));
            statement.setString(2, normalizeIdentifier(registration.tableName()));
            statement.setString(3, registration.tableComment());
            statement.setString(4, registration.domainName());
            statement.setString(5, registration.reviserEmpNo());
            statement.setString(6, registration.reviserUsername());
            statement.setString(7, registration.reviserName());
            statement.setString(8, registration.groupOwnerEmpNo());
            statement.setString(9, registration.groupOwnerName());
            statement.setDate(10, Date.valueOf(registration.registeredDate()));
            statement.setBoolean(11, registration.deleted());
            statement.setString(12, registration.deletedReason());
            statement.setString(13, registration.deletedBy());
            statement.setTimestamp(14, timestamp(registration.deletedAt()));
            statement.setLong(15, registration.version());
            statement.setString(16, registration.createdBy());
            statement.setString(17, registration.createdName());
            statement.setTimestamp(18, Timestamp.valueOf(registration.createdAt()));
            statement.setString(19, registration.updatedBy());
            statement.setString(20, registration.updatedName());
            statement.setTimestamp(21, Timestamp.valueOf(registration.updatedAt()));
            statement.setString(22, conditionCodec.encode(registration.whereCondition()));
            if (registration.compareLimit() == null) {
                statement.setNull(23, Types.BIGINT);
            } else {
                statement.setLong(23, registration.compareLimit());
            }
            statement.setString(24, encodeOrderingPrimaryKeys(registration.orderingPrimaryKeyNames()));
            statement.setInt(25, registration.partitionNum());
            statement.setInt(26, registration.sampleLimit());
            statement.setString(27, ReplayDatabaseComparisonKeys.encode(registration.comparisonKey()));
            statement.setString(28, registration.registrationType());
            statement.setString(29, registration.sourceTableName());
            statement.setString(30, registration.customSql() == null ? null : registration.customSql().sql());
            statement.setString(31, ReplayDatabaseComparisonCustomSqlCodec.encodeColumns(registration.customSql()));
            statement.setInt(32, registration.maxPartitionNum());
            statement.setString(33, registration.configurationIdentity() == null ? "" : registration.configurationIdentity().configurationName());
            return statement;
        }, holder);
        Number key = holder.getKey();
        if (key == null) {
            throw new IllegalStateException("创建数据库比对字段登记失败");
        }
        return key.longValue();
    }

    private SqlFilter buildRegistrationFilter(ReplayDbCompareQuery query) {
        return buildRegistrationFilter(query, null);
    }

    private SqlFilter buildRegistrationFilter(ReplayDbCompareQuery query, String excludedKey) {
        StringBuilder sql = new StringBuilder(" WHERE r.deleted=0");
        List<Object> arguments = new ArrayList<>();
        if (!"tableName".equals(excludedKey) && hasText(query.tableKeyword())) {
            sql.append(" AND (LOWER(r.table_name) LIKE ? OR LOWER(COALESCE(r.table_comment,'')) LIKE ? OR LOWER(COALESCE(r.source_table_name,'')) LIKE ?)");
            String pattern = pattern(query.tableKeyword());
            arguments.add(pattern);
            arguments.add(pattern);
            arguments.add(pattern);
        }
        if (!"tableName".equals(excludedKey)) {
            appendValues(sql, arguments, "r.table_name", query.tableNames());
        }
        if (!"fieldName".equals(excludedKey) && hasText(query.fieldKeyword())) {
            sql.append(" AND EXISTS (SELECT 1 FROM dii_replay_db_compare_field f WHERE f.registration_id=r.id")
                    .append(" AND (LOWER(f.column_name) LIKE ? OR LOWER(COALESCE(f.column_comment,'')) LIKE ?))");
            String pattern = pattern(query.fieldKeyword());
            arguments.add(pattern);
            arguments.add(pattern);
        }
        if (!"fieldName".equals(excludedKey) && !query.fieldNames().isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM dii_replay_db_compare_field ef WHERE ef.registration_id=r.id");
            appendValues(sql, arguments, "ef.column_name", query.fieldNames());
            sql.append(')');
        }
        if (!"whereCondition".equals(excludedKey) && !query.whereConditionValues().isEmpty()) {
            appendWhereConditionValues(sql, arguments, query.whereConditionValues());
        }
        if (!"maxPartitionNum".equals(excludedKey) && !query.maxPartitionNums().isEmpty()) {
            sql.append(" AND r.max_partition_num IN (")
                    .append(String.join(",", Collections.nCopies(query.maxPartitionNums().size(), "?"))).append(')');
            arguments.addAll(query.maxPartitionNums());
        }
        if (!"sampleLimit".equals(excludedKey) && !query.sampleLimits().isEmpty()) {
            sql.append(" AND COALESCE(r.sample_limit,100) IN (")
                    .append(String.join(",", Collections.nCopies(query.sampleLimits().size(), "?"))).append(')');
            arguments.addAll(query.sampleLimits());
        }
        if (!"domainName".equals(excludedKey)) appendNullableValues(sql, arguments, "p.domain_name", query.domains());
        if (!"reviser".equals(excludedKey)) appendValues(sql, arguments, REVISER_FILTER_EXPRESSION, query.reviserEmpNos());
        if (!"groupOwner".equals(excludedKey)) appendNullableValues(sql, arguments, "p.technology_owner_emp_nos", query.groupOwnerEmpNos());
        if (!"registeredDate".equals(excludedKey) && !query.registeredDates().isEmpty()) {
            sql.append(" AND r.registered_date IN (")
                    .append(String.join(",", Collections.nCopies(query.registeredDates().size(), "?")))
                    .append(')');
            query.registeredDates().forEach(date -> arguments.add(Date.valueOf(date)));
        }
        if (!"registeredDate".equals(excludedKey) && query.registeredDateFrom() != null) {
            sql.append(" AND r.registered_date>=?");
            arguments.add(Date.valueOf(query.registeredDateFrom()));
        }
        if (!"registeredDate".equals(excludedKey) && query.registeredDateTo() != null) {
            sql.append(" AND r.registered_date<=?");
            arguments.add(Date.valueOf(query.registeredDateTo()));
        }
        return new SqlFilter(sql.toString(), arguments);
    }

    private SqlFilter buildAuditFilter(ReplayDbCompareAuditQuery query) {
        StringBuilder sql = new StringBuilder(" WHERE 1=1");
        List<Object> arguments = new ArrayList<>();
        if (query.registrationId() != null) {
            sql.append(" AND e.registration_id=?");
            arguments.add(query.registrationId());
        }
        if (hasText(query.tableKeyword())) {
            sql.append(" AND LOWER(e.table_name) LIKE ?");
            arguments.add(pattern(query.tableKeyword()));
        }
        if (hasText(query.operatorKeyword())) {
            sql.append(" AND (LOWER(e.operator_emp_no) LIKE ? OR LOWER(COALESCE(e.operator_username,'')) LIKE ? "
                    + "OR LOWER(COALESCE(e.operator_name,'')) LIKE ?)");
            String operatorPattern = pattern(query.operatorKeyword());
            arguments.add(operatorPattern);
            arguments.add(operatorPattern);
            arguments.add(operatorPattern);
        }
        appendValues(sql, arguments, "e.operator_emp_no", query.operatorEmpNos());
        List<String> operations = query.operations().stream().map(Enum::name).toList();
        appendValues(sql, arguments, "e.operation", operations);
        if (query.operatedFrom() != null) {
            sql.append(" AND e.operated_at>=?");
            arguments.add(Timestamp.valueOf(query.operatedFrom()));
        }
        if (query.operatedTo() != null) {
            sql.append(" AND e.operated_at<=?");
            arguments.add(Timestamp.valueOf(query.operatedTo()));
        }
        return new SqlFilter(sql.toString(), arguments);
    }

    private SqlFilter buildGroupedAuditFilter(ReplayDbCompareAuditQuery query) {
        StringBuilder sql = new StringBuilder(" WHERE 1=1");
        List<Object> arguments = new ArrayList<>();
        if (query.registrationId() != null) {
            sql.append(" AND e.registration_id=?");
            arguments.add(query.registrationId());
        }
        if (hasText(query.tableKeyword())) {
            sql.append(" AND (LOWER(e.table_name) LIKE ? OR LOWER(COALESCE(r.table_comment,'')) LIKE ?)");
            String tablePattern = pattern(query.tableKeyword());
            arguments.add(tablePattern);
            arguments.add(tablePattern);
        }
        if (hasText(query.operatorKeyword())) {
            sql.append(" AND (LOWER(e.operator_emp_no) LIKE ? OR LOWER(COALESCE(e.operator_username,'')) LIKE ? "
                    + "OR LOWER(COALESCE(e.operator_name,'')) LIKE ?)");
            String operatorPattern = pattern(query.operatorKeyword());
            arguments.add(operatorPattern);
            arguments.add(operatorPattern);
            arguments.add(operatorPattern);
        }
        appendValues(sql, arguments, "e.operator_emp_no", query.operatorEmpNos());
        appendValues(sql, arguments, "e.operation", query.operations().stream().map(Enum::name).toList());
        if (query.operatedFrom() != null) {
            sql.append(" AND e.operated_at>=?");
            arguments.add(Timestamp.valueOf(query.operatedFrom()));
        }
        if (query.operatedTo() != null) {
            sql.append(" AND e.operated_at<=?");
            arguments.add(Timestamp.valueOf(query.operatedTo()));
        }
        return new SqlFilter(sql.toString(), arguments);
    }

    private long count(SqlFilter filter) {
        Long value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_registration r" + PERSON_JOIN + filter.sql(),
                Long.class, filter.arguments().toArray());
        return value == null ? 0 : value;
    }

    private void appendValues(StringBuilder sql, List<Object> arguments, String column, List<String> values) {
        List<String> normalized = values.stream().filter(this::hasText).map(String::trim).distinct().toList();
        if (normalized.isEmpty()) {
            return;
        }
        sql.append(" AND ").append(column).append(" IN (")
                .append(String.join(",", Collections.nCopies(normalized.size(), "?"))).append(")");
        arguments.addAll(normalized);
    }

    private void appendNullableValues(
            StringBuilder sql, List<Object> arguments, String column, List<String> values) {
        List<String> normalized = values.stream().filter(this::hasText).map(String::trim).distinct().toList();
        if (normalized.isEmpty()) {
            return;
        }
        boolean includesEmpty = normalized.contains(EMPTY_FILTER_VALUE);
        List<String> actual = normalized.stream().filter(value -> !EMPTY_FILTER_VALUE.equals(value)).toList();
        sql.append(" AND (");
        if (!actual.isEmpty()) {
            sql.append(column).append(" IN (")
                    .append(String.join(",", Collections.nCopies(actual.size(), "?"))).append(')');
            arguments.addAll(actual);
        }
        if (includesEmpty) {
            if (!actual.isEmpty()) sql.append(" OR ");
            sql.append("TRIM(COALESCE(").append(column).append(",''))=''");
        }
        sql.append(')');
    }

    private List<ReplayDbCompareListItem> withFieldPreviews(List<ReplayDbCompareListItem> items) {
        if (items.isEmpty()) {
            return items;
        }
        Map<Long, List<ReplayDbCompareField>> fieldsByRegistration = findFieldsByRegistrationIds(
                items.stream().map(ReplayDbCompareListItem::id).toList());
        return items.stream().map(item -> {
            List<ReplayDbCompareField> fields = fieldsByRegistration.get(item.id());
            return new ReplayDbCompareListItem(
                    item.id(), item.schemaName(), item.tableName(), item.tableComment(), item.domainName(),
                    item.reviserEmpNo(), item.reviserUsername(), item.reviserName(),
                    item.groupOwnerEmpNo(), item.groupOwnerName(),
                    item.registeredDate(), item.version(), fields.size(),
                    fields.stream().map(ReplayDbCompareField::displayName).toList(),
                    item.whereCondition(), item.whereConditionConfigured(), item.compareLimit(),
                    item.metadataValidation(), fields.stream()
                            .filter(ReplayDbCompareField::primaryKey)
                            .sorted(java.util.Comparator.comparingInt(ReplayDbCompareField::comparisonOrder))
                            .map(ReplayDbCompareField::columnName)
                            .toList(), item.orderingPrimaryKeyNames()).withPartitionNum(item.partitionNum()).withSampleLimit(item.sampleLimit()).withMaxPartitionNum(item.maxPartitionNum()).withComparisonKey(item.comparisonKey()).withCustomSql(item.customSql()).withConfigurationIdentity(item.configurationIdentity());
        }).toList();
    }

    private void insertFields(long registrationId, List<ReplayDbCompareField> fields, LocalDateTime createdAt) {
        if (fields == null || fields.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                        INSERT INTO dii_replay_db_compare_field
                        (registration_id,column_name,column_comment,ordinal_position,primary_key,comparison_order,created_at)
                        VALUES (?,?,?,?,?,?,?)
                        """, fields, 500, (statement, field) -> {
                    statement.setLong(1, registrationId);
                    statement.setString(2, normalizeIdentifier(field.columnName()));
                    statement.setString(3, field.columnComment());
                    statement.setInt(4, field.ordinalPosition());
                    statement.setBoolean(5, field.primaryKey());
                    statement.setInt(6, field.comparisonOrder());
                    statement.setTimestamp(7, Timestamp.valueOf(createdAt));
                });
    }

    private ReplayDbCompareCustomSql readCustomSql(java.sql.ResultSet row) throws java.sql.SQLException {
        return ReplayDatabaseComparisonCustomSqlCodec.decode(row.getString("registration_type"),
                row.getString("source_table_name"), row.getString("custom_sql"), row.getString("result_columns_json"));
    }

    private ReplayDbCompareRegistration mapRegistration(java.sql.ResultSet row,
                                                         List<ReplayDbCompareField> fields) throws java.sql.SQLException {
        return new ReplayDbCompareRegistration(
                row.getLong("id"), row.getString("schema_name"), row.getString("table_name"),
                row.getString("table_comment"), row.getString("domain_name"),
                row.getString("reviser_emp_no"), row.getString("reviser_username"),
                row.getString("reviser_name"),
                row.getString("group_owner_emp_no"), row.getString("group_owner_name"),
                row.getDate("registered_date").toLocalDate(), row.getBoolean("deleted"),
                row.getString("deleted_reason"), row.getString("deleted_by"),
                localDateTime(row.getTimestamp("deleted_at")), row.getLong("version"),
                row.getString("created_by"), row.getString("created_name"),
                row.getTimestamp("created_at").toLocalDateTime(), row.getString("updated_by"),
                row.getString("updated_name"), row.getTimestamp("updated_at").toLocalDateTime(), fields,
                conditionCodec.decode(row.getString("where_condition_json")),
                nullableLong(row, "compare_limit"),
                decodeOrderingPrimaryKeys(row.getString("order_by_primary_keys_json")), null)
                .withPartitionNum(row.getInt("partition_num")).withSampleLimit(java.util.Objects.requireNonNullElse(row.getObject("sample_limit", Integer.class), 100)).withMaxPartitionNum(row.getInt("max_partition_num")).withComparisonKey(ReplayDatabaseComparisonKeys.decode(row.getString("comparison_key_json")))
                                .withCustomSql(readCustomSql(row)).withConfigurationIdentity(readConfigurationIdentity(row))
                .withBdTssOverrides(BdTssOverrides.decode(row.getString("bd_tss_overrides")));
    }

    private ReplayDbCompareRegistration withFields(ReplayDbCompareRegistration row,
                                                   List<ReplayDbCompareField> fields) {
        return new ReplayDbCompareRegistration(
                row.id(), row.schemaName(), row.tableName(), row.tableComment(), row.domainName(),
                row.reviserEmpNo(), row.reviserUsername(), row.reviserName(),
                row.groupOwnerEmpNo(), row.groupOwnerName(),
                row.registeredDate(), row.deleted(), row.deletedReason(), row.deletedBy(), row.deletedAt(),
                row.version(), row.createdBy(), row.createdName(), row.createdAt(), row.updatedBy(),
                row.updatedName(), row.updatedAt(), fields, row.whereCondition(), row.compareLimit(),
                row.orderingPrimaryKeyNames(), row.metadataValidation()).withPartitionNum(row.partitionNum()).withSampleLimit(row.sampleLimit()).withMaxPartitionNum(row.maxPartitionNum()).withComparisonKey(row.comparisonKey()).withCustomSql(row.customSql()).withConfigurationIdentity(row.configurationIdentity()).withBdTssOverrides(row.bdTssOverrides());
    }

    public boolean updateCustomSqlRegistration(
            long id, long expectedVersion, ReplayDbCompareRegistration target) {
        return updateCustomSqlRegistration(id, expectedVersion, target, false);
    }

    public boolean updateCustomSqlRegistration(
            long id, long expectedVersion, ReplayDbCompareRegistration target, boolean expectedDeleted) {
        if (target.customSql() == null) {
            throw new IllegalArgumentException("自定义SQL定义不能为空");
        }
        if (!normalizeIdentifier(target.sourceTableName()).equals(normalizeIdentifier(target.customSql().sourceTableName()))) return false;
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET table_name=?,table_comment=?,domain_name=?,group_owner_emp_no=?,group_owner_name=?,
                               registered_date=?,reviser_emp_no=?,reviser_username=?,reviser_name=?,
                               updated_by=?,updated_name=?,updated_at=?,where_condition_json=NULL,compare_limit=?,
                               order_by_primary_keys_json=?,partition_num=?,sample_limit=?,max_partition_num=?,comparison_key_json=?,
                               registration_type='CUSTOM_SQL',source_table_name=?,custom_sql=?,result_columns_json=?,configuration_name=?,
                               deleted=0,deleted_reason=NULL,deleted_by=NULL,deleted_at=NULL,version=version+1
                         WHERE id=? AND version=? AND deleted=?
                           AND LOWER(TRIM(COALESCE(NULLIF(source_table_name,''),table_name)))=?
                        """, target.tableName(), target.tableComment(), target.domainName(), target.groupOwnerEmpNo(), target.groupOwnerName(),
                Date.valueOf(target.registeredDate()), target.reviserEmpNo(), target.reviserUsername(), target.reviserName(),
                target.updatedBy(), target.updatedName(), Timestamp.valueOf(target.updatedAt()), target.compareLimit(),
                encodeOrderingPrimaryKeys(target.orderingPrimaryKeyNames()), target.partitionNum(), target.sampleLimit(), target.maxPartitionNum(),
                ReplayDatabaseComparisonKeys.encode(target.comparisonKey()), target.sourceTableName(), target.customSql().sql(),
                ReplayDatabaseComparisonCustomSqlCodec.encodeColumns(target.customSql()), target.configurationIdentity() == null ? "" : target.configurationIdentity().configurationName(), id, expectedVersion, expectedDeleted,
                target.sourceTableName()) == 1;
    }

    public boolean initializeOrderingPrimaryKeys(long id, List<String> orderingPrimaryKeyNames) {
        return jdbc.update("""
                        UPDATE dii_replay_db_compare_registration
                           SET order_by_primary_keys_json=?
                         WHERE id=? AND order_by_primary_keys_json IS NULL
                        """, encodeOrderingPrimaryKeys(orderingPrimaryKeyNames), id) == 1;
    }

    private String encodeOrderingPrimaryKeys(List<String> orderingPrimaryKeyNames) {
        if (orderingPrimaryKeyNames == null || orderingPrimaryKeyNames.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(orderingPrimaryKeyNames);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("排序主键快照无法序列化", exception);
        }
    }

    private List<String> decodeOrderingPrimaryKeys(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.copyOf(objectMapper.readValue(json, new TypeReference<List<String>>() { }));
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("排序主键快照无法解析", exception);
        }
    }

    private String normalizeIdentifier(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String pattern(String value) {
        return "%" + value.trim().toLowerCase(Locale.ROOT) + "%";
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private Timestamp timestamp(LocalDateTime value) {
        return value == null ? null : Timestamp.valueOf(value);
    }

    private LocalDateTime localDateTime(Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }

    private Long nullableLong(java.sql.ResultSet row, String column) throws java.sql.SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private record SqlFilter(String sql, List<Object> arguments) {
    }

    private record ScopeFilterRow(long id, String tableName, String conditionJson, Long compareLimit, String registrationType) {
    }

    private record HeaderColumn(
            String queryKey,
            String valueExpression,
            String labelExpression,
            String searchExpression,
            boolean fieldColumn) {

        private static HeaderColumn from(String key) {
            return switch (key == null ? "" : key) {
                case "domainName" -> new HeaderColumn(key,
                        "CASE WHEN TRIM(COALESCE(p.domain_name,''))='' THEN '" + EMPTY_FILTER_VALUE + "' ELSE p.domain_name END",
                        "CASE WHEN TRIM(COALESCE(p.domain_name,''))='' THEN '空' ELSE p.domain_name END",
                        "COALESCE(p.domain_name,'')", false);
                case "tableName" -> new HeaderColumn(key, "r.table_name", "CASE WHEN COALESCE(r.table_comment,'')='' THEN r.table_name ELSE CONCAT(r.table_name,'(',r.table_comment,')') END", "CONCAT(r.table_name,' ',COALESCE(r.table_comment,''),' ',COALESCE(r.source_table_name,''))", false);
                case "fieldName" -> new HeaderColumn(key, "hf.column_name", "CASE WHEN COALESCE(hf.column_comment,'')='' THEN hf.column_name ELSE CONCAT(hf.column_name,'(',hf.column_comment,')') END", "CONCAT(hf.column_name,' ',COALESCE(hf.column_comment,''))", true);
                case "whereCondition" -> new HeaderColumn(key,
                        "CASE WHEN r.registration_type='CUSTOM_SQL' THEN '" + CUSTOM_SQL_FILTER_VALUE + "' ELSE COALESCE(r.where_condition_json,'" + FULL_TABLE_FILTER_VALUE + "') END",
                        "CASE WHEN r.registration_type='CUSTOM_SQL' THEN '" + CUSTOM_SQL_FILTER_VALUE + "' ELSE COALESCE(r.where_condition_json,'" + FULL_TABLE_FILTER_VALUE + "') END",
                        "COALESCE(r.where_condition_json,'')", false);
                case "reviser" -> new HeaderColumn(key,
                        REVISER_FILTER_EXPRESSION,
                        "CASE WHEN COALESCE(p.developer_display,'')='' THEN '空' ELSE p.developer_display END",
                        "CONCAT(COALESCE(p.developer_usernames,''),' ',COALESCE(p.developer_usernames,''),' ',COALESCE(p.developer_display,''))", false);
                case "groupOwner" -> new HeaderColumn(key,
                        "CASE WHEN TRIM(COALESCE(p.technology_owner_emp_nos,''))='' THEN '" + EMPTY_FILTER_VALUE + "' ELSE p.technology_owner_emp_nos END",
                        "CASE WHEN COALESCE(p.technology_owner_display,'')='' THEN '空' ELSE p.technology_owner_display END",
                        "CONCAT(COALESCE(p.technology_owner_emp_nos,''),' ',COALESCE(p.technology_owner_display,''))", false);
                case "maxPartitionNum" -> new HeaderColumn(key,
                        "CONCAT('',r.max_partition_num)", "CONCAT('',r.max_partition_num)",
                        "CONCAT('',r.max_partition_num)", false);
                case "sampleLimit" -> new HeaderColumn(key,
                        "CONCAT('',COALESCE(r.sample_limit,100))",
                        "CASE WHEN r.sample_limit=-1 THEN '全量' ELSE CONCAT('',COALESCE(r.sample_limit,100)) END",
                        "CONCAT(COALESCE(r.sample_limit,100),' ',CASE WHEN r.sample_limit=-1 THEN '全量' ELSE '' END)", false);
                case "registeredDate" -> new HeaderColumn(key,
                        "CASE WHEN r.registered_date IS NULL THEN '" + EMPTY_FILTER_VALUE + "' ELSE CAST(r.registered_date AS CHAR) END",
                        "CASE WHEN r.registered_date IS NULL THEN '空' ELSE CAST(r.registered_date AS CHAR) END",
                        "COALESCE(CAST(r.registered_date AS CHAR),'')", false);
                default -> throw new IllegalArgumentException("不支持的筛选列");
            };
        }
    }

    private void appendWhereConditionValues(
            StringBuilder sql,
            List<Object> arguments,
            List<String> values) {
        boolean includesFullTable = values.contains(FULL_TABLE_FILTER_VALUE);
        boolean includesCustomSql = values.contains(CUSTOM_SQL_FILTER_VALUE);
        List<ReplayDbCompareScopeFilterValue> scopes = values.stream()
                .map(ReplayDbCompareScopeFilterValue::decode)
                .filter(java.util.Objects::nonNull)
                .toList();
        List<String> configured = values.stream()
                .filter(value -> !FULL_TABLE_FILTER_VALUE.equals(value) && !CUSTOM_SQL_FILTER_VALUE.equals(value))
                .filter(value -> ReplayDbCompareScopeFilterValue.decode(value) == null)
                .toList();
        sql.append(" AND (");
        boolean appended = false;
        if (includesFullTable) {
            sql.append("(r.registration_type='TABLE' AND r.where_condition_json IS NULL AND r.compare_limit IS NULL)");
            appended = true;
        }
        if (includesCustomSql) {
            if (appended) {
                sql.append(" OR ");
            }
            sql.append("r.registration_type='CUSTOM_SQL'");
            appended = true;
        }
        if (!configured.isEmpty()) {
            if (appended) {
                sql.append(" OR ");
            }
            sql.append("(r.registration_type='TABLE' AND r.where_condition_json IN (")
                    .append(String.join(",", Collections.nCopies(configured.size(), "?")))
                    .append(") AND r.compare_limit IS NULL)");
            arguments.addAll(configured);
            appended = true;
        }
        for (ReplayDbCompareScopeFilterValue scope : scopes) {
            if (appended) {
                sql.append(" OR ");
            }
            sql.append("(r.registration_type='TABLE' AND r.table_name=? AND ");
            arguments.add(scope.tableName());
            if (scope.conditionJson() == null) {
                sql.append("r.where_condition_json IS NULL");
            } else {
                sql.append("r.where_condition_json=?");
                arguments.add(scope.conditionJson());
            }
            sql.append(" AND r.compare_limit=?)");
            arguments.add(scope.compareLimit());
            appended = true;
        }
        sql.append(')');
    }

    private com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity readConfigurationIdentity(java.sql.ResultSet row) throws java.sql.SQLException {
        String source = row.getString("source_table_name");
        if (source == null || source.isBlank()) source = row.getString("table_name");
        return new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity(source, row.getString("configuration_name"));
    }

    /** Called inside the receiver transaction after its compare-and-set registration update. */
    public void saveBdTssProjection(long id, long version, BdTssProjection nativeProjection,
                                    BdTssProjection requested, Integer partitions) {
        BdTssOverrides overrides = BdTssOverrides.between(nativeProjection, requested, partitions);
        if (jdbc.update("UPDATE dii_replay_db_compare_registration SET bd_tss_overrides=? WHERE id=? AND version=? AND deleted=0",
                BdTssOverrides.encode(overrides), id, version) != 1) {
            throw new ReplayDatabaseComparisonVersionConflictException();
        }
    }

    public void updateConfigurationIdentity(long id, com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity identity) {
        jdbc.update("UPDATE dii_replay_db_compare_registration SET source_table_name=?,configuration_name=? WHERE id=?", identity.sourceTableName(), identity.configurationName(), id);
    }
}
