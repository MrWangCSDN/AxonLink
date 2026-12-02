package com.axonlink.ai.replay.dbcompare.persistence;

import com.axonlink.ai.replay.ReplayIssueTestFixtures;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditDetail;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditEvent;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditGroup;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditOperation;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareChangeType;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCondition;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionConnector;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionGroup;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionOperator;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionTree;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterResult;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListItem;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareMetadataStatus;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection;
import com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonConditionCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayDatabaseComparisonDaoTest {

    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 9, 12, 9, 0);

    private JdbcTemplate jdbc;
    private ReplayDatabaseComparisonDao dao;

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
        dao = new ReplayDatabaseComparisonDao(jdbc);
    }

    @Test
    void sampleFiltersUseExactIntegersForPaginationCountsAndLinkedHeaderCandidates() throws Exception {
        com.axonlink.ai.replay.dbcompare.ReplayDbCompareSampleLimitMigrationFixture.apply(jdbc);
        String[] names = {"a_all", "b_zero", "c_default", "d_legacy", "e_max", "f_other", "g_deleted"};
        int[] samples = {-1, 0, 100, 1000, 10000, 17, 0};
        for (int i = 0; i < names.length; i++) {
            long id = insert(names[i], "表", i == 5 ? "贷款组" : "存款组", "001", "张三", "101", "赵经理",
                    LocalDate.of(2026, 9, 10), i == 6, field("id", "编号", 1, 1));
            jdbc.update("UPDATE dii_replay_db_compare_registration SET sample_limit=? WHERE id=?", samples[i], id);
        }
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var query = json.readValue("{\"sampleLimits\":[-1,0,10000],\"page\":1,\"size\":1}", ReplayDbCompareQuery.class);
        var page = dao.search(query);
        assertEquals(3, page.total());
        assertEquals(List.of("b_zero"), page.items().stream().map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(0, page.items().get(0).sampleLimit());
        assertEquals(3, dao.count(query));
        assertEquals(3, dao.findMetadataCandidates(query).size());
        assertEquals(6, dao.search(ReplayDbCompareQuery.empty(0, 20)).total());
        assertEquals(0, dao.search(json.readValue("{\"sampleLimits\":[10],\"size\":20}", ReplayDbCompareQuery.class)).total());

        var candidates = dao.headerFilterOptions(json.readValue(
                "{\"targetColumn\":\"sampleLimit\",\"domains\":[\"存款组\"],\"sampleLimits\":[-1],\"maxPartitionNums\":[64]}",
                ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(5, candidates.matchedRegistrationCount());
        assertEquals(Map.of("-1", "全量", "0", "0", "100", "100", "1000", "1000", "10000", "10000"),
                candidates.options().stream().collect(java.util.stream.Collectors.toMap(option -> option.value(), option -> option.label())));
        assertTrue(candidates.options().stream().allMatch(option -> option.count() == 1));
        for (String keyword : List.of("全量", "-1")) {
            var matching = dao.headerFilterOptions(json.readValue(
                    "{\"targetColumn\":\"sampleLimit\",\"keyword\":\"" + keyword + "\"}", ReplayDbCompareHeaderFilterRequest.class));
            assertEquals(List.of("-1"), matching.options().stream().map(option -> option.value()).toList());
        }
        var numeric = dao.headerFilterOptions(json.readValue(
                "{\"targetColumn\":\"sampleLimit\",\"keyword\":\"100\"}", ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(java.util.Set.of("100", "1000", "10000"), numeric.options().stream().map(option -> option.value()).collect(java.util.stream.Collectors.toSet()));
        var limited = dao.headerFilterOptions(json.readValue(
                "{\"targetColumn\":\"sampleLimit\",\"domains\":[\"存款组\"],\"limit\":2}", ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(5, limited.candidateCount());
        assertEquals(2, limited.options().size());
        assertTrue(limited.truncated());
        var tables = dao.headerFilterOptions(json.readValue(
                "{\"targetColumn\":\"tableName\",\"sampleLimits\":[-1,0]}", ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(2, tables.matchedRegistrationCount());
        assertEquals(java.util.Set.of("a_all", "b_zero"), tables.options().stream().map(option -> option.value()).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void nullableLegacySamplesDisplayAndFilterAs100WithoutChangingZeroOrStored1000() throws Exception {
        long legacy = insert("a_null", "表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("id", "编号", 1, 1));
        for (int sample : List.of(0, 100, 1000)) {
            long id = insert("sample_" + sample, "表", "存款组", "001", "张三", "101", "赵经理",
                    LocalDate.of(2026, 9, 10), false, field("id", "编号", 1, 1));
            jdbc.update("UPDATE dii_replay_db_compare_registration SET sample_limit=? WHERE id=?", sample, id);
        }
        jdbc.execute("ALTER TABLE dii_replay_db_compare_registration ALTER COLUMN sample_limit DROP NOT NULL");
        jdbc.update("UPDATE dii_replay_db_compare_registration SET sample_limit=NULL WHERE id=?", legacy);
        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var query = json.readValue("{\"sampleLimits\":[100],\"size\":20}", ReplayDbCompareQuery.class);
        assertEquals(2, dao.search(query).total());
        assertTrue(dao.search(query).items().stream().allMatch(item -> item.sampleLimit() == 100));
        assertTrue(dao.findMetadataCandidates(query).stream().allMatch(item -> item.sampleLimit() == 100));
        assertEquals(100, dao.findByIdIncludingDeleted(legacy).sampleLimit());
        var candidates = dao.headerFilterOptions(json.readValue("{\"targetColumn\":\"sampleLimit\"}", ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(Map.of("0", 1L, "100", 2L, "1000", 1L), candidates.options().stream()
                .collect(java.util.stream.Collectors.toMap(option -> option.value(), option -> option.count())));
    }

    @Test
    void filtersMaximumsExactlyAndSelfExcludesOnlyTheMaximumHeaderCondition() {
        long account = insert("acct_master", "账户", "存款组", "001", "张三", "101", "赵经理", LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        insert("customer_master", "客户", "存款组", "001", "张三", "101", "赵经理", LocalDate.of(2026, 9, 10), false, field("id", "编号", 1, 1));
        long loan = insert("loan_master", "贷款", "贷款组", "002", "李四", "102", "钱经理", LocalDate.of(2026, 9, 10), false, field("id", "编号", 1, 1));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET max_partition_num=100 WHERE id=?", account);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET max_partition_num=256 WHERE id=?", loan);
        var query = new ReplayDbCompareQuery(null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(100, 256));
        var matched = dao.search(query);
        assertEquals(2, matched.total());
        assertEquals(List.of(100, 256), matched.items().stream().map(ReplayDbCompareListItem::maxPartitionNum).toList());
        assertEquals(0, dao.search(new ReplayDbCompareQuery(null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(10))).total());
        var candidates = dao.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest("maxPartitionNum", null, 20,
                null, null, List.of("存款组"), List.of(), List.of(), null, null, List.of(), List.of(), List.of(), List.of(), List.of(100)));
        assertEquals(2, candidates.matchedRegistrationCount());
        assertEquals(java.util.Set.of("64", "100"), candidates.options().stream().map(option -> option.value()).collect(java.util.stream.Collectors.toSet()));
        var tableCandidates = dao.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest("tableName", null, 20,
                null, null, List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of(), List.of(), List.of(100)));
        assertEquals(List.of("acct_master"), tableCandidates.options().stream().map(option -> option.value()).toList());
    }

    @Test
    void sourceConfigurationsExcludeHistoricalCaseDistinctPhysicalSources() {
        long lowerId = insert("acct_master", "普通小写表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long mixedCaseId = insert("historical_account", "历史大小写表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET source_table_name='Acct_Master' WHERE id=?", mixedCaseId);

        var configurations = dao.findActiveBySchemaAndSourceWithFields("base", "acct_master");

        assertEquals(List.of(lowerId), configurations.stream().map(ReplayDbCompareRegistration::id).toList());
    }

    @Test
    void sourceConfigurationReadUsesItsOwnReadOnlyRepeatableReadTransaction() {
        insert("acct_master", "账户", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "旧字段", 1, 1));
        var isolatedDao = new ReplayDatabaseComparisonDao(jdbc) {
            @Override
            public Map<Long, List<ReplayDbCompareField>> findFieldsByRegistrationIds(java.util.Collection<Long> ids) {
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                assertEquals(java.sql.Connection.TRANSACTION_REPEATABLE_READ,
                        org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
                return super.findFieldsByRegistrationIds(ids);
            }
        };
        var outerWrite = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        outerWrite.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        outerWrite.executeWithoutResult(status -> {
            var snapshot = isolatedDao.findActiveBySchemaAndSourceWithFields("base", "acct_master").get(0);
            assertEquals(List.of("acct_no"), snapshot.fields().stream().map(ReplayDbCompareField::columnName).toList());
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED,
                    org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
        });
    }

    @Test
    void sourceConfigurationsIncludeEveryActiveExactSourceWithOrderedFields() {
        long originalId = insert("acct_master", "账户", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false,
                field("status", "状态", 3, 2), field("acct_no", "账号", 1, 1));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET source_table_name=NULL WHERE id=?", originalId);
        for (int index = 1; index <= 55; index++) {
            dao.insertRegistration(sqlRegistration("acct_master_" + index,
                    customSql("SELECT acct_no, amount AS total_amt FROM acct_master")));
        }
        long removedId = dao.insertRegistration(sqlRegistration("removed_account", customSql("SELECT acct_no FROM acct_master")));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET deleted=1 WHERE id=?", removedId);
        long otherSchemaId = dao.insertRegistration(sqlRegistration("other_schema", customSql("SELECT acct_no FROM acct_master")));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET schema_name='other_base' WHERE id=?", otherSchemaId);
        insert("acct_master_archive", "相似名称", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        dao.insertRegistration(sqlRegistration("unrelated_code", customSql("SELECT acct_no FROM acct_master"))
                .withConfigurationIdentity(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConfigurationIdentity(
                        "acct_master_1", "另一个来源表")));

        var configurations = dao.findActiveBySchemaAndSourceWithFields("BASE", "ACCT_MASTER");

        assertEquals(56, configurations.size());
        assertEquals(originalId, configurations.get(0).id());
        assertEquals(List.of("acct_no", "status"), configurations.get(0).fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals("acct_master_55", configurations.get(55).comparisonCode());
        assertEquals("SELECT acct_no, amount AS total_amt FROM acct_master", configurations.get(55).customSql().sql());
        assertEquals(List.of("acct_no", "total_amt"), configurations.get(55).fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertTrue(configurations.stream().allMatch(item -> item.sourceTableName().equals("acct_master")));
        assertTrue(dao.findActiveBySchemaAndSourceWithFields("base", "missing_table").isEmpty());
    }

    @Test
    void persistsMultipleSqlItemsForOneSourceAndKeepsLegacyTableIdentity() {
        long sourceId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        ReplayDbCompareCustomSql definition = customSql("SELECT acct_no, SUM(amount) AS total_amt FROM acct_master GROUP BY acct_no");
        long firstId = dao.insertRegistration(sqlRegistration("sql_first", definition));
        long secondId = dao.insertRegistration(sqlRegistration("sql_second", definition));

        ReplayDbCompareRegistration legacy = dao.findByIdIncludingDeleted(sourceId);
        ReplayDbCompareRegistration saved = dao.findByIdIncludingDeleted(firstId);
        assertEquals("TABLE", legacy.registrationType());
        assertEquals("acct_master", legacy.comparisonCode());
        assertEquals("acct_master", legacy.sourceTableName());
        assertNull(legacy.customSql());
        assertEquals("CUSTOM_SQL", saved.registrationType());
        assertEquals("sql_first", saved.comparisonCode());
        assertEquals("acct_master", saved.sourceTableName());
        assertEquals(definition, saved.customSql());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(saved);
        assertEquals("CUSTOM_SQL", json.get("registrationType").asText());
        assertEquals("sql_first", json.get("comparisonCode").asText());
        assertEquals("acct_master", json.get("sourceTableName").asText());
        assertEquals(definition, saved.withPartitionNum(16).withSampleLimit(25)
                .withComparisonKey(saved.comparisonKey()).customSql());
        assertEquals(definition, dao.findAllActiveWithFields().stream()
                .filter(item -> item.id() == secondId).findFirst().orElseThrow().customSql());

        ReplayDbCompareListPage page = dao.search(ReplayDbCompareQuery.empty(0, 20));
        assertEquals(3, page.globalTableCount());
        assertEquals(2, page.globalCustomSqlCount());
        assertEquals(5, page.globalFieldCount());
        var sqlItem = page.items().stream().filter(item -> item.id() == firstId).findFirst().orElseThrow();
        assertEquals("存款组", sqlItem.domainName());
        assertEquals("张三(001)", sqlItem.reviserName());
        assertEquals(definition, sqlItem.withPartitionNum(8).withSampleLimit(30)
                .withComparisonKey(saved.comparisonKey()).customSql());
        assertEquals(1, dao.search(scopeQuery("__FULL_TABLE__")).total());
        assertEquals(2, dao.search(scopeQuery("__CUSTOM_SQL__")).total());
        assertEquals(2, dao.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "whereCondition", null, 20, null, null, List.of(), List.of(), List.of(), null, null))
                .options().stream().filter(option -> "__CUSTOM_SQL__".equals(option.value()))
                .findFirst().orElseThrow().count());
    }

    @Test
    void customSqlUpdateUsesOptimisticVersionAndCannotChangeSourceAssociation() {
        long id = dao.insertRegistration(sqlRegistration("sql_first", customSql("SELECT acct_no, amount AS total_amt FROM acct_master")));
        ReplayDbCompareRegistration saved = dao.findByIdIncludingDeleted(id);
        ReplayDbCompareCustomSql replacement = customSql("SELECT acct_no, SUM(amount) AS total_amt FROM acct_master GROUP BY acct_no");
        ReplayDbCompareRegistration updated = saved.withCustomSql(replacement).withSampleLimit(50);

        assertTrue(dao.updateCustomSqlRegistration(id, saved.version(), updated));
        assertFalse(dao.updateCustomSqlRegistration(id, saved.version(), saved));
        ReplayDbCompareRegistration current = dao.findByIdIncludingDeleted(id);
        assertEquals(saved.version() + 1, current.version());
        assertEquals(replacement, current.customSql());
        assertEquals(50, current.sampleLimit());
        assertEquals("sql_first", current.comparisonCode());
        var differentSource = current.withCustomSql(new ReplayDbCompareCustomSql(
                replacement.sql(), "other_table", replacement.resultColumns()));
        assertFalse(dao.updateCustomSqlRegistration(id, current.version(), differentSource));
        assertEquals(replacement, dao.findByIdIncludingDeleted(id).customSql());
    }

    private ReplayDbCompareCustomSql customSql(String sql) {
        return new ReplayDbCompareCustomSql(sql, "acct_master", List.of(
                new ReplayDbCompareSqlColumn("acct_no", "acct_no", "varchar", 1),
                new ReplayDbCompareSqlColumn("total_amt", "total_amt", "numeric", 2)));
    }

    private ReplayDbCompareRegistration sqlRegistration(String code, ReplayDbCompareCustomSql definition) {
        return new ReplayDbCompareRegistration(null, "base", code, "账户汇总", "旧领域",
                "001", "张三", "101", "赵经理", LocalDate.of(2026, 9, 10), false,
                null, null, null, 0, "001", "张三", CREATED_AT, "001", "张三", CREATED_AT,
                List.of(field("acct_no", "账号", 1, 1), field("total_amt", "总金额", 2, 2)))
                .withComparisonKey(new ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", List.of("acct_no")))
                .withCustomSql(definition);
    }

    private ReplayDbCompareQuery scopeQuery(String value) {
        return new ReplayDbCompareQuery(null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(), List.of(), List.of(), List.of(), List.of(value));
    }

    @Test
    void searchesActiveRowsWithReviserAndGroupOwnerFiltersAndOrderedFieldPreview() {
        long accountId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false,
                field("acct_no", "账号", 1, 2), field("customer_no", "客户号", 2, 1),
                field("status", "状态", 3, 3), field("balance", "余额", 4, 4));
        insert("loan_contract", "贷款合同", "贷款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("contract_no", "合同号", 1, 1));
        insert("acct_history", "账户历史", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 8, 31), true, field("acct_no", "账号", 1, 1));

        ReplayDbCompareQuery query = new ReplayDbCompareQuery(
                "账户", "客户", List.of("存款组"), List.of("001"), List.of("101"),
                LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 12), 0, 20);

        ReplayDbCompareListPage page = dao.search(query);

        assertEquals(1, page.total());
        assertEquals(2, page.globalTableCount());
        assertEquals(5, page.globalFieldCount());
        assertEquals(accountId, page.items().get(0).id());
        assertEquals("张三(001)", page.items().get(0).reviserName());
        assertEquals("赵经理(101)", page.items().get(0).groupOwnerName());
        assertEquals(4, page.items().get(0).fieldCount());
        assertEquals(List.of("customer_no(客户号)", "acct_no(账号)", "status(状态)", "balance(余额)"),
                page.items().get(0).fieldPreview());
    }

    @Test
    void roundTripsNullableActorsAndReviserUsernameSnapshot() {
        ReplayDbCompareRegistration blankActors = new ReplayDbCompareRegistration(
                null, "base", "blank_actor_table", "空人员登记", "存款组",
                null, null, null, null, null, LocalDate.of(2026, 9, 12), false,
                null, null, null, 0, "SYSTEM", "系统", CREATED_AT,
                "SYSTEM", "系统", CREATED_AT, List.of(field("id", "主键", 1, 1)));
        long blankId = dao.insertRegistration(blankActors);

        ReplayDbCompareRegistration imported = new ReplayDbCompareRegistration(
                null, "base", "named_actor_table", "有修订人登记", "贷款组",
                "10001", "c-zhangs", "张三", null, null, LocalDate.of(2026, 9, 12), false,
                null, null, null, 0, "SYSTEM", "系统", CREATED_AT,
                "SYSTEM", "系统", CREATED_AT, List.of(field("id", "主键", 1, 1)));
        long importedId = dao.insertRegistration(imported);

        ReplayDbCompareRegistration blankResult = dao.findByIdIncludingDeleted(blankId);
        assertNull(blankResult.reviserEmpNo());
        assertNull(blankResult.reviserUsername());
        assertNull(blankResult.reviserName());
        assertNull(blankResult.groupOwnerEmpNo());
        assertNull(blankResult.groupOwnerName());

        ReplayDbCompareRegistration importedResult = dao.findByIdIncludingDeleted(importedId);
        assertEquals("10001", importedResult.reviserEmpNo());
        assertEquals("c-zhangs", importedResult.reviserUsername());
        assertEquals("张三", importedResult.reviserName());
    }

    @Test
    void roundTripsComparisonConditionAndLimit() {
        ReplayDbCompareConditionTree condition = new ReplayDbCompareConditionTree(
                ReplayDbCompareConditionConnector.AND,
                List.of(new ReplayDbCompareConditionGroup(
                        ReplayDbCompareConditionConnector.OR,
                        List.of(new ReplayDbCompareCondition(
                                "status", ReplayDbCompareConditionOperator.EQ, List.of("1"))))));
        ReplayDbCompareRegistration registration = new ReplayDbCompareRegistration(
                null, "base", "scoped_table", "范围表", "存款组",
                "001", "creator", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 12), false, null, null, null, 0,
                "001", "张三", CREATED_AT, "001", "张三", CREATED_AT,
                List.of(field("id", "主键", 1, 1)), condition, 1000L,
                List.of("id", "tenant_id"), null);

        long id = dao.insertRegistration(registration);
        ReplayDbCompareRegistration saved = dao.findByIdIncludingDeleted(id);

        assertEquals(ReplayDbCompareConditionOperator.EQ,
                saved.whereCondition().groups().get(0).conditions().get(0).operator());
        assertEquals(1000L, saved.compareLimit());
        assertEquals(List.of("id", "tenant_id"), saved.orderingPrimaryKeyNames());
    }

    @Test
    void preservesPermanentBusinessKeyAfterDeleteAndUsesOptimisticLock() {
        long id = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));

        assertTrue(dao.markDeleted(id, 0, "停止比对", "002", "李四", CREATED_AT.plusHours(1)));
        dao.clearFields(id);
        assertFalse(dao.markDeleted(id, 0, "重复删除", "003", "王五", CREATED_AT.plusHours(2)));
        assertNull(dao.findByIdIncludingDeleted(9999));

        ReplayDbCompareRegistration deleted = dao.findBySchemaAndTable("BASE", "ACCT_MASTER");
        assertNotNull(deleted);
        assertTrue(deleted.deleted());
        assertEquals(1, deleted.version());
        assertEquals("李四", deleted.reviserName());
        assertTrue(deleted.fields().isEmpty());

        assertThrows(DuplicateKeyException.class, () -> insert(
                "acct_master", null, "公共组", "003", "王五", "103", "孙经理",
                LocalDate.of(2026, 9, 12), false, field("id", null, 1, 1)));
    }

    @Test
    void replacesFieldsInComparisonOrderAndRejectsDuplicateOrder() {
        long id = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));

        dao.replaceFields(id, List.of(
                field("customer_no", "客户号", 2, 2),
                field("acct_no", "账号", 1, 1)), CREATED_AT.plusHours(1));

        assertEquals(List.of("acct_no", "customer_no"), dao.findFields(id).stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertThrows(DuplicateKeyException.class, () -> dao.replaceFields(id, List.of(
                field("acct_no", "账号", 1, 1), field("customer_no", "客户号", 2, 1)),
                CREATED_AT.plusHours(2)));
    }

    @Test
    void roundTripsRegistrationTimePrimaryKeySnapshot() {
        long id = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false,
                new ReplayDbCompareField("acct_no", "账号", 1, true, 1, null),
                new ReplayDbCompareField("status", "状态", 2, false, 2, null));

        List<ReplayDbCompareField> fields = dao.findFields(id);

        assertTrue(fields.get(0).primaryKey());
        assertFalse(fields.get(1).primaryKey());
    }

    @Test
    void findsOrderedFieldsForMultipleRegistrationsInOneSnapshot() {
        long accountId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false,
                field("status", "状态", 2, 2), field("acct_no", "账号", 1, 1));
        long loanId = insert("loan_contract", "贷款合同", "贷款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("contract_no", "合同号", 1, 1));

        Map<Long, List<ReplayDbCompareField>> result =
                dao.findFieldsByRegistrationIds(List.of(loanId, accountId, accountId));

        assertEquals(List.of(accountId, loanId), result.keySet().stream().toList());
        assertEquals(List.of("acct_no", "status"), result.get(accountId).stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals(List.of("contract_no"), result.get(loanId).stream()
                .map(ReplayDbCompareField::columnName).toList());
    }

    @Test
    void keepsAuditEventsAfterDeleteAndSearchesGloballyNewestFirst() {
        long id = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long createEventId = dao.insertAuditEvent(event(id, ReplayDbCompareAuditOperation.CREATE,
                0, 1, "001", "张三", CREATED_AT));
        long deleteEventId = dao.insertAuditEvent(event(id, ReplayDbCompareAuditOperation.DELETE,
                1, 2, "002", "李四", CREATED_AT));
        dao.insertAuditDetails(deleteEventId, List.of(
                detail(1, ReplayDbCompareChangeType.MODIFY, "deleted", "删除状态", "false", "true"),
                detail(2, ReplayDbCompareChangeType.DELETE, "comparisonFields.acct_no",
                        "比对字段 acct_no", "账号", null)), CREATED_AT);
        assertTrue(dao.markDeleted(id, 0, "停止比对", "002", "李四", CREATED_AT));
        dao.clearFields(id);

        ReplayDbCompareAuditPage page = dao.searchAuditEvents(new ReplayDbCompareAuditQuery(
                "acct", List.of("002"), List.of(ReplayDbCompareAuditOperation.DELETE),
                CREATED_AT.minusMinutes(1), CREATED_AT.plusMinutes(1), 0, 50));

        assertEquals(1, page.total());
        assertEquals(deleteEventId, page.items().get(0).id());
        assertEquals(List.of(deleteEventId, createEventId), dao.searchAuditEvents(
                        ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .map(ReplayDbCompareAuditEvent::id).toList());
        assertEquals(List.of("deleted", "comparisonFields.acct_no"), dao.findAuditDetails(deleteEventId).stream()
                .map(ReplayDbCompareAuditDetail::fieldCode).toList());
    }

    @Test
    void searchesAuditEventsByRegistrationAndOperatorKeyword() {
        long accountId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long loanId = insert("loan_contract", "贷款合同", "贷款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("contract_no", "合同号", 1, 1));
        dao.insertAuditEvent(event(accountId, ReplayDbCompareAuditOperation.UPDATE,
                1, 1, "001", "张三", CREATED_AT));
        dao.insertAuditEvent(new ReplayDbCompareAuditEvent(null, loanId, "base", "loan_contract",
                ReplayDbCompareAuditOperation.UPDATE, 1, 1, null,
                "002", "user-002", "李四", CREATED_AT.plusSeconds(1)));

        ReplayDbCompareAuditPage page = dao.searchAuditEvents(new ReplayDbCompareAuditQuery(
                accountId, null, "张", List.of(), List.of(), null, null, 0, 50));

        assertEquals(1, page.total());
        assertEquals(accountId, page.items().get(0).registrationId());
        assertEquals("user-001", page.items().get(0).operatorUsername());
        assertEquals("张三", page.items().get(0).operatorName());
    }

    @Test
    void groupsFilteredAuditEventsByBusinessTableBeforePaging() {
        long accountId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long loanId = insert("loan_contract", "贷款合同", "贷款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("contract_no", "合同号", 1, 1));
        dao.insertAuditEvent(event(accountId, ReplayDbCompareAuditOperation.CREATE,
                0, 1, "001", "张三", CREATED_AT));
        dao.insertAuditEvent(event(accountId, ReplayDbCompareAuditOperation.UPDATE,
                1, 1, "002", "李四", CREATED_AT.plusSeconds(2)));
        dao.insertAuditEvent(event(loanId, ReplayDbCompareAuditOperation.UPDATE,
                1, 1, "001", "张三", CREATED_AT.plusSeconds(1)));

        ReplayDbCompareAuditQuery query = new ReplayDbCompareAuditQuery(
                null, "账户", null, List.of(), List.of(ReplayDbCompareAuditOperation.UPDATE),
                null, null, 0, 20);

        assertEquals(1, dao.countAuditGroups(query));
        List<ReplayDbCompareAuditGroup> groups = dao.findAuditGroupPage(query);
        assertEquals(List.of("acct_master"), groups.stream().map(ReplayDbCompareAuditGroup::tableName).toList());
        assertEquals(1, groups.get(0).matchedEventCount());
        assertEquals(List.of(ReplayDbCompareAuditOperation.UPDATE),
                dao.findAuditEventsForGroups(query, groups).stream()
                        .map(ReplayDbCompareAuditEvent::operation).toList());
    }

    @Test
    void returnsAllowListedHeaderOptionsUsingOtherActiveFilters() {
        insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        insert("acct_detail", "账户明细", "存款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("acct_no", "账号", 1, 1));
        insert("loan_contract", "贷款合同", "贷款组", "003", "王五", "103", "孙经理",
                LocalDate.of(2026, 9, 12), false, field("contract_no", "合同号", 1, 1));

        ReplayDbCompareHeaderFilterResult result = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "reviser", "张", 20, "acct", null, List.of(), List.of(), List.of(), null, null));

        assertEquals(1, result.candidateCount());
        assertEquals(2, result.matchedRegistrationCount());
        assertEquals("001", result.options().get(0).value());
        assertEquals("张三(001)", result.options().get(0).label());
        assertThrows(IllegalArgumentException.class, () -> dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "deleted", null, 20, null, null, List.of(), List.of(), List.of(), null, null)));
    }

    @Test
    void returnsCombinedTableFieldAndReviserLabelsAndSearchesEveryDisplayedPart() {
        long registrationId = insert("acct_master", "账户主表", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET reviser_username=? WHERE id=?",
                "c-zhangs", registrationId);
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_master");

        ReplayDbCompareHeaderFilterResult tableResult = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "tableName", "账户主", 20, null, null, List.of(), List.of(), List.of(), null, null));
        ReplayDbCompareHeaderFilterResult fieldResult = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "fieldName", "账号", 20, null, null, List.of(), List.of(), List.of(), null, null));
        ReplayDbCompareHeaderFilterResult reviserResult = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "reviser", "c-zhangs", 20, null, null, List.of(), List.of(), List.of(), null, null));

        assertEquals("acct_master", tableResult.options().get(0).value());
        assertEquals("acct_master(账户主表)", tableResult.options().get(0).label());
        assertEquals("acct_no", fieldResult.options().get(0).value());
        assertEquals("acct_no(账号)", fieldResult.options().get(0).label());
        assertEquals("001", reviserResult.options().get(0).value());
        assertEquals("张三(c-zhangs)", reviserResult.options().get(0).label());
    }

    @Test
    void supportsExactMultiSelectAndExplicitEmptyPeople() {
        long firstId = insert("acct_a", "账户甲", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long secondId = insert("acct_b", "账户乙", "存款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("customer_no", "客户号", 1, 1));
        ReplayDbCompareRegistration blankActors = new ReplayDbCompareRegistration(
                null, "base", "acct_empty", "空人员登记", "存款组",
                null, null, null, null, null, LocalDate.of(2026, 9, 12), false,
                null, null, null, 0, "SYSTEM", "系统", CREATED_AT,
                "SYSTEM", "系统", CREATED_AT, List.of(field("status", "状态", 1, 1)));
        dao.insertRegistration(blankActors);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET reviser_username=? WHERE id=?",
                "c-zhangs", firstId);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET reviser_username=? WHERE id=?",
                "c-lisi", secondId);
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_a");
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_b");
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_empty");

        ReplayDbCompareQuery query = new ReplayDbCompareQuery(
                null, null, List.of("存款组"), List.of(), List.of(), null, null, 0, 20, List.of(),
                List.of("acct_a", "acct_b"), List.of("acct_no", "customer_no"),
                List.of(LocalDate.of(2026, 9, 10), LocalDate.of(2026, 9, 11)));
        ReplayDbCompareListPage page = dao.search(query);

        assertEquals(2, page.total());
        assertEquals(List.of("acct_a", "acct_b"), page.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());

        ReplayDbCompareHeaderFilterResult emptyRevisers = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "reviser", "", 20, null, null, List.of(), List.of(), List.of(), null, null));
        assertTrue(emptyRevisers.options().stream()
                .anyMatch(option -> option.value().equals("__EMPTY__") && option.label().equals("空")));

        ReplayDbCompareQuery emptyQuery = new ReplayDbCompareQuery(
                null, null, List.of(), List.of("__EMPTY__"), List.of("__EMPTY__"),
                null, null, 0, 20, List.of(), List.of(), List.of(), List.of());
        assertEquals(List.of("acct_empty"), dao.search(emptyQuery).items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
    }

    @Test
    void filtersAndGroupsNormalizedQueryConditionsIncludingFullTable() {
        long fullTableId = insert("acct_full", "全表账户", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        long scopedId = insert("acct_scoped", "条件账户", "存款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("acct_no", "账号", 1, 1));
        String conditionKey = new ReplayDatabaseComparisonConditionCodec().encode(
                new ReplayDbCompareConditionTree(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareConditionGroup(
                                ReplayDbCompareConditionConnector.AND,
                                List.of(new ReplayDbCompareCondition(
                                        "status_cd", ReplayDbCompareConditionOperator.EQ, List.of("1")))))));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET where_condition_json=? WHERE id=?",
                conditionKey, scopedId);

        ReplayDbCompareQuery fullTableOnly = new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null, 0, 20,
                List.of(), List.of(), List.of(), List.of(), List.of("__FULL_TABLE__"));
        assertEquals(List.of("acct_full"), dao.search(fullTableOnly).items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());

        ReplayDbCompareQuery both = new ReplayDbCompareQuery(
                null, null, List.of("存款组"), List.of(), List.of(), null, null, 0, 20,
                List.of(), List.of(), List.of(), List.of(), List.of("__FULL_TABLE__", conditionKey));
        assertEquals(List.of("acct_full", "acct_scoped"), dao.search(both).items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());

        ReplayDbCompareHeaderFilterResult options = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "whereCondition", "ignored-by-dao", 20, null, null,
                        List.of(), List.of(), List.of(), null, null,
                        List.of(), List.of(), List.of(), List.of()));
        assertEquals(2, options.candidateCount());
        assertEquals(List.of("__FULL_TABLE__", conditionKey), options.options().stream()
                .map(option -> option.value()).sorted().toList());
        assertEquals(fullTableId, dao.findByIdIncludingDeleted(fullTableId).id());
    }

    @Test
    void keepsUsernameOnlyRevisersDistinctAndFiltersEachSelectionIndependently() {
        ReplayDbCompareRegistration first = new ReplayDbCompareRegistration(
                null, "base", "acct_a", "账户甲", "存款组",
                null, "c-zhangs", "张三", "101", "赵经理", LocalDate.of(2026, 9, 10), false,
                null, null, null, 0, "SYSTEM", "系统", CREATED_AT,
                "SYSTEM", "系统", CREATED_AT, List.of(field("acct_no", "账号", 1, 1)));
        ReplayDbCompareRegistration second = new ReplayDbCompareRegistration(
                null, "base", "acct_b", "账户乙", "存款组",
                null, "c-lisi", "李四", "102", "钱经理", LocalDate.of(2026, 9, 11), false,
                null, null, null, 0, "SYSTEM", "系统", CREATED_AT,
                "SYSTEM", "系统", CREATED_AT, List.of(field("customer_no", "客户号", 1, 1)));
        dao.insertRegistration(first);
        dao.insertRegistration(second);
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_a");
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, "acct_b");

        ReplayDbCompareHeaderFilterResult options = dao.headerFilterOptions(
                new ReplayDbCompareHeaderFilterRequest(
                        "reviser", "", 20, null, null, List.of(), List.of(), List.of(), null, null));

        assertEquals(List.of("c-lisi", "c-zhangs"), options.options().stream()
                .map(option -> option.value()).sorted().toList());
        ReplayDbCompareQuery query = new ReplayDbCompareQuery(
                null, null, List.of(), List.of("c-zhangs"), List.of(),
                null, null, 0, 20, List.of(), List.of(), List.of(), List.of());
        assertEquals(List.of("acct_a"), dao.search(query).items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
    }

    @Test
    void findsAllMetadataCandidatesWithoutPaginationUsingNonMetadataFilters() {
        insert("acct_a", "账户甲", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        insert("acct_b", "账户乙", "存款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false, field("acct_no", "账号", 1, 1));
        insert("loan_a", "贷款甲", "贷款组", "003", "王五", "103", "孙经理",
                LocalDate.of(2026, 9, 12), false, field("contract_no", "合同号", 1, 1));
        ReplayDbCompareQuery query = new ReplayDbCompareQuery(
                "acct", null, List.of("存款组"), List.of(), List.of(), null, null,
                0, 1, List.of(ReplayDbCompareMetadataStatus.MISSING_FIELDS));

        List<ReplayDbCompareListItem> candidates = dao.findMetadataCandidates(query);

        assertEquals(List.of("acct_a", "acct_b"), candidates.stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        assertTrue(candidates.stream().allMatch(item -> item.fieldCount() == 1));
    }

    @Test
    void loadsEveryActiveRegistrationWithCompleteOrderedFieldsForVersioning() {
        insert("acct_b", "账户乙", "存款组", "002", "李四", "102", "钱经理",
                LocalDate.of(2026, 9, 11), false,
                field("status", "状态", 3, 2), field("acct_no", "账号", 1, 1));
        insert("acct_a", "账户甲", "存款组", "001", "张三", "101", "赵经理",
                LocalDate.of(2026, 9, 10), false, field("acct_no", "账号", 1, 1));
        insert("removed", "已删除", "公共组", "003", "王五", "103", "孙经理",
                LocalDate.of(2026, 9, 9), true, field("id", "主键", 1, 1));

        List<ReplayDbCompareRegistration> registrations = dao.findAllActiveWithFields();

        assertEquals(List.of("acct_a", "acct_b"), registrations.stream()
                .map(ReplayDbCompareRegistration::tableName).toList());
        assertEquals(List.of("acct_no", "status"), registrations.get(1).fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
    }

    private long insert(String tableName, String tableComment, String domain, String reviserEmpNo,
                        String reviserName, String groupOwnerEmpNo, String groupOwnerName,
                        LocalDate registeredDate, boolean deleted, ReplayDbCompareField... fields) {
        ReplayDbCompareRegistration registration = new ReplayDbCompareRegistration(
                null, "base", tableName, tableComment, domain, reviserEmpNo, reviserName,
                groupOwnerEmpNo, groupOwnerName, registeredDate, deleted,
                deleted ? "历史删除" : null, deleted ? "900" : null, deleted ? CREATED_AT : null,
                0, "001", "张三", CREATED_AT, reviserEmpNo, reviserName, CREATED_AT, List.of(fields));
        long id = dao.insertRegistration(registration);
        com.axonlink.ai.replay.ReplayDatabaseTablePersonTestFixtures.sync(jdbc, tableName);
        return id;
    }

    private ReplayDbCompareAuditEvent event(long registrationId, ReplayDbCompareAuditOperation operation,
                                             long version, int changeCount, String operatorEmpNo,
                                             String operatorName, LocalDateTime operatedAt) {
        return new ReplayDbCompareAuditEvent(null, registrationId, "base", "acct_master", operation,
                version, changeCount, operation == ReplayDbCompareAuditOperation.DELETE ? "停止比对" : null,
                operatorEmpNo, "user-" + operatorEmpNo, operatorName, operatedAt);
    }

    private ReplayDbCompareAuditDetail detail(int order, ReplayDbCompareChangeType type, String code,
                                               String label, String before, String after) {
        return new ReplayDbCompareAuditDetail(null, 0, order, type, code, label, before, after, CREATED_AT);
    }

    private static ReplayDbCompareField field(String name, String comment, int ordinal, int comparisonOrder) {
        return new ReplayDbCompareField(name, comment, ordinal, comparisonOrder);
    }
}
