package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.ReplayIssueTestFixtures;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseColumnOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseMetadataSnapshot;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCondition;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionConnector;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionGroup;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionOperator;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionTree;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareVersionSummary;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareVersionGateError;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayDatabaseComparisonDao;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayDatabaseComparisonVersionDao;
import com.axonlink.ai.replay.dto.ReplayIssueOperator;
import com.axonlink.ai.user.persistence.SysUserDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

class ReplayDatabaseComparisonVersionServiceTest {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-09-14T03:07:01.318Z"), ZoneId.of("Asia/Shanghai"));

    private JdbcTemplate jdbc;
    private ReplayDatabaseComparisonDao registrationDao;
    private ReplayDatabaseComparisonVersionDao versionDao;
    private ReplayBaseMetadataService metadataService;
    private ReplayDatabaseComparisonService registrationService;
    private ReplayDatabaseComparisonVersionService service;

    @Test
    void ordinaryVersionGatePreservesConfigurationIdentityAfterRefreshingPhysicalMetadata() {
        insertRegistration("acct_master_1", "账户", List.of(field("id", "编号", 1, true, 1)));
        var input = registrationDao.findAllActiveWithFields().get(0).withConfigurationIdentity(
                new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity("acct_master", "活期配置"));
        when(metadataService.inspectTables(List.of("acct_master"))).thenReturn(Map.of("acct_master", metadataFor(input)));
        var gate = service.validateAll(List.of(input));
        assertTrue(gate.valid());
        assertEquals(input.configurationIdentity(), gate.registrations().get(0).configurationIdentity());
        assertEquals("acct_master", gate.registrations().get(0).sourceTableName());
        assertEquals("acct_master_1", gate.registrations().get(0).comparisonCode());
    }

    @BeforeEach
    void setUp() {
        jdbc = ReplayIssueTestFixtures.newJdbc();
        new ResourceDatabasePopulator(
                new ClassPathResource("db/daoindex/V62__dii_replay_database_comparison_fields.sql"),
                new ClassPathResource("db/daoindex/V82__replay_database_table_person.sql"),
                new ClassPathResource("db/daoindex/V63__dii_replay_database_comparison_versions.sql"),
                new ClassPathResource("db/daoindex/V66__replay_db_compare_person_username_snapshots.sql"),
                new ClassPathResource("db/daoindex/V70__replay_db_compare_scope.sql"),
                new ClassPathResource("db/daoindex/V71__replay_db_compare_ordering_primary_key_snapshot.sql"),
                new ClassPathResource("db/daoindex/V74__replay_db_compare_partition_num.sql"),
                new ClassPathResource("db/daoindex/V75__replay_db_compare_sample_limit.sql"),
                new ClassPathResource("db/daoindex/V81__replay_db_compare_comparison_key.sql"),
                new ClassPathResource("db/daoindex/V91__replay_db_compare_custom_sql.sql"),
                new ClassPathResource("db/daoindex/V96__replay_db_compare_max_partition_num.sql"))
                .execute(jdbc.getDataSource());
        com.axonlink.ai.replay.dbcompare.ReplayDbCompareMultiConfigurationFixture.install(jdbc);
        ReplayDatabaseComparisonServiceTest.createUsers(jdbc);
        SysUserDao userDao = new SysUserDao(jdbc);
        registrationDao = spy(new ReplayDatabaseComparisonDao(jdbc));
        versionDao = spy(new ReplayDatabaseComparisonVersionDao(jdbc));
        metadataService = mock(ReplayBaseMetadataService.class);
        registrationService = new ReplayDatabaseComparisonService(
                metadataService, registrationDao, versionDao, userDao,
                new ReplayDatabaseComparisonAuditDiff(), jdbc, CLOCK);
        service = new ReplayDatabaseComparisonVersionService(
                registrationService, metadataService, registrationDao, versionDao,
                new ReplayDatabaseComparisonConfigurationHasher(), userDao, jdbc, CLOCK);
    }

    @Test
    void customSqlGatePreparesFreshResultMetadataAndDoesNotUseLogicalIdsForPhysicalInspection() {
        insertRegistration("sql_one", "金额汇总", List.of(field("id", "旧标识", 1, false, 1)));
        var definition = new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql("select id from acct", "acct", List.of());
        var registration = registrationDao.findAllActiveWithFields().get(0).withCustomSql(definition)
                .withConfigurationIdentity(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity("acct", ""))
                .withComparisonKey(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", List.of("id")));
        var analyzer = mock(ReplayDatabaseComparisonCustomSqlAnalyzer.class);
        var freshColumns = List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn("id", "ID", "VARCHAR", 2));
        var analysis = new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis(definition.sql(), "base_schema", "acct", "物理表名称", freshColumns, List.of("id"));
        when(analyzer.prepare(definition.sql(), List.of("id"), List.of("id"), null)).thenReturn(
                new ReplayDatabaseComparisonCustomSqlAnalyzer.PreparedSql(analysis,
                        List.of(field("id", "ID", 2, false, 1)), registration.comparisonKey()));
        service.setCustomSqlAnalyzer(analyzer);
        when(metadataService.inspectTables(List.of("acct"))).thenReturn(Map.of("acct",
                new ReplayBaseMetadataSnapshot(true, "acct", "物理表名称", List.of())));

        var gate = service.validateAll(List.of(registration));

        assertTrue(gate.valid());
        var snapshot = gate.registrations().get(0);
        assertEquals("金额汇总", snapshot.tableComment());
        assertEquals(freshColumns, snapshot.customSql().resultColumns());
        assertEquals("ID", snapshot.fields().get(0).columnComment());
        assertEquals("sql_one", snapshot.tableName());
        assertEquals(registration.configurationIdentity(), snapshot.configurationIdentity());
        verify(metadataService).inspectTables(List.of("acct"));
    }

    @Test
    void dualSqlGateRequiresFreshTargetMetadataAndFreezesItInTheGeneratedVersion() {
        insertRegistration("acct", "账户", List.of(field("id", "编号", 1, false, 1)));
        var keys = List.of("id");
        var key = new ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", keys);
        var oldColumns = List.of(new ReplayDbCompareSqlColumn("id", "id", "INTEGER", 1));
        var definition = new ReplayDbCompareCustomSql("select id from acct", "acct", oldColumns,
                "select ref as \"ID\" from old_acct", "old_acct", oldColumns);
        var input = registrationDao.findAllActiveWithFields().get(0).withComparisonKey(key).withCustomSql(definition);
        assertTrue(registrationDao.updateCustomSqlRegistration(input.id(), input.version(), input));
        when(metadataService.inspectTables(List.of("acct"))).thenReturn(Map.of("acct", metadataFor(input)));
        var analyzer = mock(ReplayDatabaseComparisonCustomSqlAnalyzer.class);
        service.setCustomSqlAnalyzer(analyzer);
        when(analyzer.prepare(definition.sql(), definition.targetSql(), keys, keys, null))
                .thenThrow(new IllegalArgumentException("目标库的结果比对键已失效"));
        var blocked = assertThrows(ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));
        assertTrue(blocked.data().toString().contains("目标库的结果比对键已失效"));
        assertNoVersionSnapshots();

        var refreshedColumns = List.of(new ReplayDbCompareSqlColumn("id", "ID", "BIGINT", 1));
        var refreshed = new ReplayDbCompareCustomSql(definition.sql(), "acct", oldColumns,
                definition.targetSql(), "old_acct", refreshedColumns);
        var prepared = new ReplayDatabaseComparisonCustomSqlAnalyzer.PreparedSql(
                new ReplayDbCompareSqlAnalysis(refreshed.sql(), "base_schema", "acct", "账户", oldColumns, keys),
                new ReplayDbCompareSqlAnalysis(refreshed.targetSql(), "base_schema", "old_acct", "旧账户", refreshedColumns, keys),
                input.fields(), key);
        doReturn(prepared).when(analyzer).prepare(definition.sql(), definition.targetSql(), keys, keys, null);

        var version = service.generate("secret", "secret", operator());
        var current = registrationDao.findAllActiveWithFields().get(0);
        assertEquals(oldColumns, current.customSql().targetResultColumns());
        assertTrue(registrationDao.updateCustomSqlRegistration(current.id(), current.version(),
                current.withCustomSql(new ReplayDbCompareCustomSql(definition.sql(), "acct", oldColumns))));
        var stored = versionDao.findCompleteSnapshot(versionDao.findStoredVersion(version.versionNo()).id()).get(0);
        assertEquals(refreshed, stored.customSql());
        String script = new String(new ReplayDatabaseComparisonConfigScriptGenerator()
                .generateNew(version.versionNo(), List.of(stored)).sqlContent(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(script.contains("result_q.\"ID\" as \"id\""));
        assertTrue(script.contains("old_acct"));
        assertEquals(1, version.customSqlCount());
        assertEquals(1, version.fieldCount());
    }

    @Test
    void customSqlGateCollectsParseFailureAndSourceMismatchWithoutAcceptingPartialSnapshots() {
        insertRegistration("sql_one", "错误查询", List.of(field("id", "标识", 1, false, 1)));
        var registration = registrationDao.findAllActiveWithFields().get(0)
                .withCustomSql(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql("select id from acct", "acct", List.of()))
                .withConfigurationIdentity(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity("acct", ""))
                .withComparisonKey(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", List.of("id")));
        var analyzer = mock(ReplayDatabaseComparisonCustomSqlAnalyzer.class);
        service.setCustomSqlAnalyzer(analyzer);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct", new ReplayBaseMetadataSnapshot(true, "acct", "账户", List.of())));
        when(analyzer.prepare(any(), any(), any(), any())).thenThrow(new IllegalArgumentException("SQL 输出列失效"));
        var invalid = service.validateAll(List.of(registration));
        assertFalse(invalid.valid());
        assertEquals("CUSTOM_SQL_INVALID", invalid.errors().get(0).status().name());
        assertTrue(invalid.errors().get(0).reason().contains("SQL 输出列失效"));
        var wrongSource = new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis(
                "select id from other_acct", "base_schema", "other_acct", "另一表", List.of(), List.of("id"));
        doReturn(new ReplayDatabaseComparisonCustomSqlAnalyzer.PreparedSql(wrongSource, registration.fields(),
                registration.comparisonKey())).when(analyzer).prepare(any(), any(), any(), any());
        var mismatched = service.validateAll(List.of(registration));
        assertFalse(mismatched.valid());
        assertEquals("CUSTOM_SQL_INVALID", mismatched.errors().get(0).status().name());
        assertTrue(mismatched.errors().get(0).reason().contains("关联基础表"));
        var wrongSchema = new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis(
                "select id from acct", "other_schema", "acct", "另一Schema同名表", List.of(), List.of("id"));
        doReturn(new ReplayDatabaseComparisonCustomSqlAnalyzer.PreparedSql(wrongSchema, registration.fields(),
                registration.comparisonKey())).when(analyzer).prepare(any(), any(), any(), any());
        var changedSchema = service.validateAll(List.of(registration));
        assertFalse(changedSchema.valid());
        assertEquals("CUSTOM_SQL_INVALID", changedSchema.errors().get(0).status().name());
        assertTrue(changedSchema.errors().get(0).reason().contains("Schema"));
        assertNoVersionSnapshots();
    }

    @Test void legacyNullSelectionWithoutPhysicalPrimarySynchronizesUniqueAndFreezesItInNewVersion() {
        insertRegistration("acct_master", "账户", List.of(field("ref", "引用", 2, false, 1)));
        var key = new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("business_unique", "UNIQUE_INDEX", List.of("tenant", "ref"));
        List<ReplayBaseColumnOption> columns = List.of(new ReplayBaseColumnOption("tenant", "租户", 1, false, null), new ReplayBaseColumnOption("ref", "引用", 2, false, null));
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", "账户", columns, List.of(key))));
        var version = service.generate("secret", "secret", operator());
        var stored = versionDao.findCompleteSnapshot(versionDao.findStoredVersion(version.versionNo()).id()).get(0);
        assertEquals("business_unique", stored.comparisonKey().indexName());
        assertEquals(List.of("tenant", "ref"), stored.fields().stream().map(f -> f.columnName()).toList());
        assertTrue(stored.fields().stream().noneMatch(f -> f.primaryKey()));
        assertEquals(null, registrationDao.findAllActiveWithFields().get(0).comparisonKey());
        String sql = new String(new ReplayDatabaseComparisonConfigScriptGenerator().generateNew("v", List.of(stored)).sqlContent(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(sql.contains("(1,'tenant','1','租户','1','1','1','0')"));
        assertTrue(sql.contains("(1,'ref','1','引用','2','2','1','0')"));
    }

    @Test void generatedVersionFreezesCurrentPersonnelListValues() {
        insertRegistration("acct_master", "账户", List.of(field("acct_no", "账号", 1, true, 1)));
        var registration = registrationDao.findAllActiveWithFields().get(0);
        jdbc.update("INSERT INTO dii_replay_database_table_person(table_name,domain_name,table_comment,developer_display,developer_usernames,technology_owner_display,technology_owner_emp_nos,imported_at) VALUES ('acct_master','贷款组','账户','张三(dev1)','dev1','王五(owner1)、赵六(owner2)','101、102',CURRENT_TIMESTAMP)");
        service.setTablePersonDao(new com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao(jdbc));
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", metadataFor(registration)));
        var version=service.generate("secret", "secret", operator());
        var stored=versionDao.findCompleteSnapshot(versionDao.findStoredVersion(version.versionNo()).id()).get(0);
        assertEquals("贷款组",stored.domainName());
        assertEquals("张三",stored.reviserName());
        assertEquals("dev1",stored.reviserUsername());
        assertEquals("101、102",stored.groupOwnerEmpNo());
        assertEquals("王五(owner1)、赵六(owner2)",stored.groupOwnerName());
        jdbc.update("UPDATE dii_replay_database_table_person SET domain_name='公共组',developer_display='李四(dev2)' WHERE table_name='acct_master'");
        stored=versionDao.findCompleteSnapshot(versionDao.findStoredVersion(version.versionNo()).id()).get(0);
        assertEquals("贷款组",stored.domainName());
        assertEquals("张三",stored.reviserName());
    }

    @Test void blocksSelectedIndexDeletionAndColumnOrderDriftWithoutLimit() {
        insertRegistration("acct_master", "账户", List.of(field("tenant", "租户", 1, false, 1), field("ref", "引用", 2, false, 2)));
        var saved = new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection("business_unique", "UNIQUE_INDEX", List.of("ref", "tenant"));
        var registration = registrationDao.findAllActiveWithFields().get(0).withComparisonKey(saved);
        List<ReplayBaseColumnOption> columns = List.of(new ReplayBaseColumnOption("tenant", "租户", 1, false, null), new ReplayBaseColumnOption("ref", "引用", 2, false, null));
        for (var keys : List.of(List.<com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption>of(),
                List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("business_unique", "UNIQUE_INDEX", List.of("tenant", "ref"))))) {
            when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", "账户", columns, keys)));
            var gate = service.validateAll(List.of(registration));
            assertFalse(gate.valid());
            assertTrue(gate.errors().get(0).reason().contains("比对键索引"));
        }
        var validKey = new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption(saved.indexName(), saved.indexType(), saved.columnNames());
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", "账户", columns, List.of(validKey))));
        var gate = service.validateAll(List.of(registration));
        assertTrue(gate.valid());
        assertEquals(saved, gate.registrations().get(0).comparisonKey());
        var hasher = new ReplayDatabaseComparisonConfigurationHasher();
        assertFalse(hasher.hash(List.of(registration)).equals(hasher.hash(List.of(registration.withComparisonKey(
                new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection("other_unique", "UNIQUE_INDEX", saved.columnNames()))))));
    }

    @Test
    void rejectsWrongTokenBeforeReadingMetadata() {
        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("wrong", "secret", operator()));

        assertEquals("INVALID_TRIGGER_TOKEN", error.errorCode());
        verify(metadataService, never()).inspectTables(any());
    }

    @Test
    void versionQueryConditionOptionsUseReadableLabelsAndLabelKeywordSearch() {
        long versionId = versionDao.insertVersion(
                "20260914-121900", "h".repeat(64), 2, 2,
                "100", "张三", LocalDateTime.now(CLOCK));
        List<ReplayDbCompareField> fields = List.of(field("acct_no", "账号", 1, true, 1));
        ReplayDbCompareRegistration fullTable = new ReplayDbCompareRegistration(
                7L, "base_schema", "acct_full", "全表账户", "存款组",
                "100", "zhangsan", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 14), false, null, null, null, 1L,
                "100", "张三", LocalDateTime.now(CLOCK), "100", "张三", LocalDateTime.now(CLOCK),
                fields);
        ReplayDbCompareConditionTree condition = new ReplayDbCompareConditionTree(
                ReplayDbCompareConditionConnector.AND,
                List.of(new ReplayDbCompareConditionGroup(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareCondition(
                                "status_cd", ReplayDbCompareConditionOperator.EQ, List.of("1"))))));
        ReplayDbCompareRegistration scoped = new ReplayDbCompareRegistration(
                8L, "base_schema", "acct_scoped", "条件账户", "存款组",
                "101", "lisi", "李四", "101", "赵经理",
                LocalDate.of(2026, 9, 14), false, null, null, null, 1L,
                "100", "张三", LocalDateTime.now(CLOCK), "100", "张三", LocalDateTime.now(CLOCK),
                fields, condition, null, null);
        versionDao.insertVersionTable(versionId, fullTable);
        versionDao.insertVersionTable(versionId, scoped);

        var configured = service.versionHeaderFilterOptions(
                "20260914-121900",
                new ReplayDbCompareHeaderFilterRequest(
                        "whereCondition", "status_cd", 20, null, null,
                        List.of(), List.of(), List.of(), null, null));
        assertEquals(1, configured.options().size());
        assertEquals("(status_cd = '1')", configured.options().get(0).label());

        var allRows = service.versionHeaderFilterOptions(
                "20260914-121900",
                new ReplayDbCompareHeaderFilterRequest(
                        "whereCondition", "全表", 20, null, null,
                        List.of(), List.of(), List.of(), null, null));
        assertEquals(1, allRows.options().size());
        assertEquals("__FULL_TABLE__", allRows.options().get(0).value());
        assertEquals("全表", allRows.options().get(0).label());
    }

    @Test
    void blocksEmptyConfigurationWithoutCreatingVersion() {
        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void returnsEveryMissingFieldAndMissingTableInOneGateFailure() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1),
                field("legacy_id", "历史字段", 2, false, 2)));
        insertRegistration("removed_table", "已删除母库表", List.of(
                field("id", "主键", 1, true, 1)));
        Map<String, ReplayBaseMetadataSnapshot> metadata = new LinkedHashMap<>();
        metadata.put("acct_master", new ReplayBaseMetadataSnapshot(
                true, "acct_master", "账户主表",
                List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1))));
        metadata.put("removed_table", new ReplayBaseMetadataSnapshot(
                false, "removed_table", null, List.of()));
        when(metadataService.inspectTables(any())).thenReturn(metadata);

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        @SuppressWarnings("unchecked")
        List<ReplayDbCompareVersionGateError> errors =
                (List<ReplayDbCompareVersionGateError>)
                        ((Map<String, Object>) error.data()).get("errors");
        assertEquals(2, errors.size());
        assertEquals("MISSING_FIELDS", errors.get(0).status().name());
        assertEquals(List.of("legacy_id"), errors.get(0).missingFieldNames());
        assertEquals("TABLE_MISSING", errors.get(1).status().name());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void blocksLimitedComparisonWhenOrderedPrimaryKeySnapshotChanged() {
        LocalDateTime now = LocalDateTime.now(CLOCK);
        registrationDao.insertRegistration(new ReplayDbCompareRegistration(
                null, "base_schema", "limited_acct", "限量账户表", "存款组",
                "100", "zhangsan", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 14), false, null, null, null, 0,
                "100", "张三", now, "100", "张三", now,
                List.of(
                        field("acct_no", "账号", 1, true, 1),
                        field("tenant_id", "租户", 2, true, 2)),
                null, 1000L, List.of("acct_no", "tenant_id"), null));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "limited_acct", new ReplayBaseMetadataSnapshot(
                        true, "limited_acct", "限量账户表", List.of(
                                new ReplayBaseColumnOption("acct_no", "账号", 1, true, 2),
                                new ReplayBaseColumnOption("tenant_id", "租户", 2, true, 1)))));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        @SuppressWarnings("unchecked")
        List<ReplayDbCompareVersionGateError> errors =
                (List<ReplayDbCompareVersionGateError>)
                        ((Map<String, Object>) error.data()).get("errors");
        assertEquals(1, errors.size());
        assertEquals("ORDERING_PRIMARY_KEY_CHANGED", errors.get(0).status().name());
        assertTrue(errors.get(0).reason().contains("原顺序：acct_no、tenant_id"));
        assertTrue(errors.get(0).reason().contains("当前顺序：tenant_id、acct_no"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void generatesAShanghaiVersionAndImmutableSnapshot() {
        insertRegistration("acct_master", "旧中文名", List.of(
                field("acct_no", "旧账号", 1, true, 1),
                field("customer_no", "旧客户号", 2, false, 2)));
        Map<String, ReplayBaseMetadataSnapshot> metadata = Map.of(
                "acct_master", new ReplayBaseMetadataSnapshot(
                        true, "acct_master", "账户主表",
                        List.of(
                                new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1),
                                new ReplayBaseColumnOption("customer_no", "客户号", 2, false, null))));
        when(metadataService.inspectTables(any())).thenReturn(metadata);

        jdbc.update("UPDATE dii_replay_db_compare_registration SET max_partition_num=100,partition_num=16,sample_limit=37");
        ReplayDbCompareVersionSummary generated = service.generate("secret", "secret", operator());

        assertEquals("20260914-110701", generated.versionNo());
        assertEquals(1, generated.tableCount());
        assertEquals(2, generated.fieldCount());
        var snapshot = versionDao.searchVersion(
                generated.versionNo(), com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareVersionQuery.empty(0, 50));
        assertEquals("账户主表", snapshot.items().get(0).tableComment());
        assertEquals(16, snapshot.items().get(0).partitionNum());
        assertEquals(37, versionDao.findCompleteSnapshot(versionDao.findStoredVersion(generated.versionNo()).id()).get(0).sampleLimit());
        assertEquals(37, snapshot.items().get(0).sampleLimit());
        assertEquals(100, snapshot.items().get(0).maxPartitionNum());
        jdbc.update("UPDATE dii_replay_db_compare_registration SET max_partition_num=256,partition_num=32,sample_limit=99");
        assertEquals(16, versionDao.findCompleteSnapshot(versionDao.findStoredVersion(generated.versionNo()).id())
                .get(0).partitionNum());
        assertEquals(37, versionDao.findCompleteSnapshot(versionDao.findStoredVersion(generated.versionNo()).id()).get(0).sampleLimit());
        assertEquals(100, versionDao.findCompleteSnapshot(versionDao.findStoredVersion(generated.versionNo()).id()).get(0).maxPartitionNum());
        assertEquals("leader-a", snapshot.items().get(0).groupOwnerUsername());
        assertEquals("账号", snapshot.items().get(0).fields().get(0).columnComment());
        assertTrue(snapshot.items().get(0).fields().get(0).primaryKey());
        assertEquals(1, snapshot.items().get(0).fields().get(0).primaryKeyOrder());
    }

    @Test
    void returnsAllScopeAndPrimaryKeyGateErrorsWithoutCreatingAPartialVersion() {
        LocalDateTime now = LocalDateTime.now(CLOCK);
        ReplayDbCompareConditionTree condition = new ReplayDbCompareConditionTree(
                ReplayDbCompareConditionConnector.AND,
                List.of(new ReplayDbCompareConditionGroup(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(
                                new ReplayDbCompareCondition(
                                        "missing_status", ReplayDbCompareConditionOperator.EQ,
                                        List.of("1")),
                                new ReplayDbCompareCondition(
                                        "amount", ReplayDbCompareConditionOperator.BETWEEN,
                                        List.of("bad"))))));
        registrationDao.insertRegistration(new ReplayDbCompareRegistration(
                null, "base_schema", "acct_master", "账户主表", "存款组",
                "100", "zhangsan", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 14), false, null, null, null, 0,
                "100", "张三", now, "100", "张三", now,
                List.of(field("acct_no", "账号", 1, false, 1)),
                condition, 1000L, null));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "acct_master", new ReplayBaseMetadataSnapshot(
                        true, "acct_master", "账户主表",
                        List.of(
                                new ReplayBaseColumnOption(
                                        "acct_no", "账号", "character varying", 1, false, null),
                                new ReplayBaseColumnOption(
                                        "amount", "金额", "numeric", 2, false, null)))));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        @SuppressWarnings("unchecked")
        List<ReplayDbCompareVersionGateError> errors =
                (List<ReplayDbCompareVersionGateError>)
                        ((Map<String, Object>) error.data()).get("errors");
        assertEquals(4, errors.size());
        assertTrue(errors.stream().anyMatch(item -> item.reason().contains("missing_status")));
        assertTrue(errors.stream().anyMatch(item -> item.reason().contains("BETWEEN")));
        assertTrue(errors.stream().anyMatch(item -> item.reason().contains("没有主键或可用唯一索引")));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void rejectsAnUnchangedLatestConfigurationWithoutAddingAnotherVersion() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "acct_master", new ReplayBaseMetadataSnapshot(
                        true, "acct_master", "账户主表",
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1)))));
        service.generate("secret", "secret", operator());

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("CONFIGURATION_UNCHANGED", error.errorCode());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void returnsEveryRegistrationWhenBaseMetadataIsGloballyUnavailable() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        insertRegistration("loan_master", "贷款主表", List.of(
                field("loan_no", "贷款账号", 1, true, 1)));
        when(metadataService.inspectTables(any()))
                .thenThrow(new ReplayBaseDatabaseUnavailableException("BASE unavailable"));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        @SuppressWarnings("unchecked")
        List<ReplayDbCompareVersionGateError> errors =
                (List<ReplayDbCompareVersionGateError>)
                        ((Map<String, Object>) error.data()).get("errors");
        assertEquals(2, errors.size());
        assertTrue(errors.stream().allMatch(item -> "UNAVAILABLE".equals(item.status().name())));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void rejectsGenerationWhenARegistrationChangesAfterValidation() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        List<ReplayDbCompareRegistration> validated = registrationDao.findAllActiveWithFields();
        ReplayDbCompareRegistration original = validated.get(0);
        ReplayDbCompareRegistration changed = withVersion(original, original.version() + 1);
        doReturn(validated, List.of(changed)).when(registrationDao).findAllActiveWithFields();
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "acct_master", metadataFor(original)));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("REGISTRATION_CHANGED", error.errorCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void reportsVersionNumberConflictWhenConfigurationChangesWithinTheSameSecond() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        when(metadataService.inspectTables(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<String> tableNames = invocation.getArgument(0);
            Map<String, ReplayBaseMetadataSnapshot> result = new LinkedHashMap<>();
            for (String tableName : tableNames) {
                List<ReplayDbCompareRegistration> registrations = registrationDao.findAllActiveWithFields();
                registrations.stream()
                        .filter(item -> item.tableName().equals(tableName))
                        .findFirst()
                        .ifPresent(item -> result.put(tableName, metadataFor(item)));
            }
            return result;
        });
        service.generate("secret", "secret", operator());
        insertRegistration("loan_master", "贷款主表", List.of(
                field("loan_no", "贷款账号", 1, true, 1)));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_NUMBER_CONFLICT", error.errorCode());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }

    @Test
    void rollsBackTheWholeSnapshotWhenFieldPersistenceFails() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        ReplayDbCompareRegistration registration = registrationDao.findAllActiveWithFields().get(0);
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "acct_master", metadataFor(registration)));
        doThrow(new IllegalStateException("field snapshot failed"))
                .when(versionDao).insertVersionFields(any(Long.class), any());

        assertThrows(IllegalStateException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version_table", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version_field", Integer.class));
    }

    @Test
    void allowsReturningToAnOlderConfigurationWhenItDiffersFromTheLatestVersion() {
        insertRegistration("acct_master", "账户主表", List.of(
                field("acct_no", "账号", 1, true, 1)));
        ReplayDbCompareRegistration registration = registrationDao.findAllActiveWithFields().get(0);
        ReplayDatabaseComparisonConfigurationHasher configurationHasher =
                new ReplayDatabaseComparisonConfigurationHasher();
        String restoredHash = configurationHasher.hash(List.of(registration));
        LocalDateTime now = LocalDateTime.now(CLOCK);
        versionDao.insertVersion("20260912-110701", restoredHash, 1, 1,
                "100", "张三", now.minusDays(2));
        versionDao.insertVersion("20260913-110701", "f".repeat(64), 1, 1,
                "100", "张三", now.minusDays(1));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                "acct_master", metadataFor(registration)));

        ReplayDbCompareVersionSummary generated = service.generate(
                "secret", "secret", operator());

        assertEquals("20260914-110701", generated.versionNo());
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_replay_db_compare_version", Integer.class));
    }


    @Test
    void missingPersonnelMappingBlocksGenerationBeforeAnyVersionSnapshotIsWritten() {
        insertRegistration("kdpb_cb_corp_cptl_ermtbk", "对公账户开户登记簿",
                List.of(field("acct_no", "账号", 1, true, 1)));
        ReplayDbCompareRegistration registration = registrationDao.findAllActiveWithFields().get(0);
        service.setTablePersonDao(new com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao(jdbc));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                registration.tableName(), metadataFor(registration)));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        assertEquals(422, error.status().value());
        List<ReplayDbCompareVersionGateError> errors = gateErrors(error);
        assertEquals(1, errors.size());
        assertEquals(registration.tableName(), errors.get(0).tableName());
        assertEquals("DOMAIN_MAPPING_MISSING", errors.get(0).status().name());
        assertTrue(errors.get(0).reason().contains("领域为空"));
        assertTrue(errors.get(0).reason().contains("人员清单"));
        assertNoVersionSnapshots();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "未知组"})
    void invalidPersonnelDomainBlocksVersionAndAllSnapshots(String domain) {
        insertRegistration("acct_master", "账户主表", List.of(field("acct_no", "账号", 1, true, 1)));
        ReplayDbCompareRegistration registration = registrationDao.findAllActiveWithFields().get(0);
        jdbc.update("INSERT INTO dii_replay_database_table_person"
                + " (table_name, domain_name, imported_at) VALUES (?, ?, CURRENT_TIMESTAMP)",
                registration.tableName(), domain);
        service.setTablePersonDao(new com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao(jdbc));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                registration.tableName(), metadataFor(registration)));

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals("VERSION_GATE_BLOCKED", error.errorCode());
        assertEquals("DOMAIN_MAPPING_MISSING", gateErrors(error).get(0).status().name());
        assertTrue(gateErrors(error).get(0).reason().contains("领域"));
        assertNoVersionSnapshots();
    }

    @Test
    void aggregatesAllUnmappedTablesWithoutPersistingTheValidSubset() {
        List<ReplayDbCompareField> fields = List.of(field("id", "标识", 1, true, 1));
        insertRegistration("missing_a", "缺少映射甲", fields);
        insertRegistration("missing_b", "缺少映射乙", fields);
        insertRegistration("valid_table", "有效表", fields);
        jdbc.update("INSERT INTO dii_replay_database_table_person"
                + " (table_name, domain_name, imported_at) VALUES ('valid_table', '存款组', CURRENT_TIMESTAMP)");
        service.setTablePersonDao(new com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao(jdbc));
        Map<String, ReplayBaseMetadataSnapshot> metadata = new LinkedHashMap<>();
        registrationDao.findAllActiveWithFields().forEach(item -> metadata.put(item.tableName(), metadataFor(item)));
        when(metadataService.inspectTables(any())).thenReturn(metadata);

        ReplayDatabaseComparisonGenerationException error = assertThrows(
                ReplayDatabaseComparisonGenerationException.class,
                () -> service.generate("secret", "secret", operator()));

        assertEquals(List.of("missing_a", "missing_b"), gateErrors(error).stream()
                .map(ReplayDbCompareVersionGateError::tableName).toList());
        assertTrue(gateErrors(error).stream().allMatch(item ->
                "DOMAIN_MAPPING_MISSING".equals(item.status().name())));
        assertNoVersionSnapshots();
    }

    @ParameterizedTest
    @CsvSource({"存款组,dept", "贷款组,loan", "公共组,comm", "结算组,sett", "平台组,platform"})
    void supportedDomainPassesVersionGateAndBothSqlTargets(String domain, String module) {
        insertRegistration("acct_master", "账户主表", List.of(field("acct_no", "账号", 1, true, 1)));
        ReplayDbCompareRegistration registration = registrationDao.findAllActiveWithFields().get(0);
        jdbc.update("INSERT INTO dii_replay_database_table_person"
                + " (table_name, domain_name, imported_at) VALUES (?, ?, CURRENT_TIMESTAMP)",
                registration.tableName(), domain);
        service.setTablePersonDao(new com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao(jdbc));
        when(metadataService.inspectTables(any())).thenReturn(Map.of(
                registration.tableName(), metadataFor(registration)));

        ReplayDbCompareVersionSummary generated = service.generate("secret", "secret", operator());
        var snapshot = versionDao.findCompleteSnapshot(versionDao.findStoredVersion(generated.versionNo()).id());
        assertEquals(domain, snapshot.get(0).domainName());
        ReplayDatabaseComparisonConfigScriptGenerator generator = new ReplayDatabaseComparisonConfigScriptGenerator();
        for (var script : List.of(generator.generate(generated.versionNo(), snapshot),
                generator.generateNew(generated.versionNo(), snapshot))) {
            assertTrue(new String(script.sqlContent(), java.nio.charset.StandardCharsets.UTF_8)
                    .contains("'" + module + "'"));
        }
    }

    @SuppressWarnings("unchecked")
    private List<ReplayDbCompareVersionGateError> gateErrors(ReplayDatabaseComparisonGenerationException error) {
        return (List<ReplayDbCompareVersionGateError>) ((Map<?, ?>) error.data()).get("errors");
    }

    private void assertNoVersionSnapshots() {
        for (String table : List.of("dii_replay_db_compare_version", "dii_replay_db_compare_version_table",
                "dii_replay_db_compare_version_field")) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
        }
    }

    private void insertRegistration(String tableName, String tableComment, List<ReplayDbCompareField> fields) {
        LocalDateTime now = LocalDateTime.now(CLOCK);
        registrationDao.insertRegistration(new ReplayDbCompareRegistration(
                null, "base_schema", tableName, tableComment, "存款组",
                "100", "zhangsan", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 14), false, null, null, null, 0,
                "100", "张三", now, "100", "张三", now, fields));
    }

    private ReplayDbCompareField field(
            String name,
            String comment,
            int ordinal,
            boolean primaryKey,
            int order) {
        return new ReplayDbCompareField(name, comment, ordinal, primaryKey, order);
    }

    private ReplayBaseMetadataSnapshot metadataFor(ReplayDbCompareRegistration registration) {
        return new ReplayBaseMetadataSnapshot(
                true, registration.tableName(), registration.tableComment(),
                registration.fields().stream()
                        .map(item -> new ReplayBaseColumnOption(
                                item.columnName(), item.columnComment(), item.ordinalPosition(),
                                item.primaryKey(), item.primaryKey() ? item.comparisonOrder() : null))
                        .toList());
    }

    private ReplayDbCompareRegistration withVersion(
            ReplayDbCompareRegistration registration,
            long version) {
        return new ReplayDbCompareRegistration(
                registration.id(), registration.schemaName(), registration.tableName(),
                registration.tableComment(), registration.domainName(), registration.reviserEmpNo(),
                registration.reviserUsername(), registration.reviserName(),
                registration.groupOwnerEmpNo(), registration.groupOwnerName(),
                registration.registeredDate(), registration.deleted(), registration.deletedReason(),
                registration.deletedBy(), registration.deletedAt(), version,
                registration.createdBy(), registration.createdName(), registration.createdAt(),
                registration.updatedBy(), registration.updatedName(), registration.updatedAt(),
                registration.fields());
    }

    private ReplayIssueOperator operator() {
        return new ReplayIssueOperator("100", "张三");
    }
}
