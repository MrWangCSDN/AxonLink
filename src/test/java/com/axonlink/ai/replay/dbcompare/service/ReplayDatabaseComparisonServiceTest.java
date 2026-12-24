package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.ReplayIssueTestFixtures;
import com.axonlink.ai.replay.dbcompare.ReplayDbCompareSampleLimitMigrationFixture;
import com.axonlink.ai.replay.dbcompare.dto.BdTssBackfillResult;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseColumnOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseMetadataSnapshot;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseValidatedTable;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditDetail;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditEvent;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditOperation;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCondition;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionConnector;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionGroup;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionOperator;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareConditionTree;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareChangeType;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareAuditGroupPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareDeleteRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareHeaderFilterRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListItem;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareListPage;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareMetadataStatus;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbComparePrimaryKeySyncResult;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareQuery;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareReregisterRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSaveRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareScopeFilterValue;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayDatabaseComparisonDao;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayDatabaseComparisonVersionDao;
import com.axonlink.ai.replay.dto.ReplayIssueOperator;
import com.axonlink.ai.user.persistence.SysUserDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReplayDatabaseComparisonServiceTest {

    private static final Clock CLOCK = Clock.fixed(
            Instant.parse("2026-09-12T06:36:08Z"), ZoneId.of("Asia/Shanghai"));

    private JdbcTemplate jdbc;
    private ReplayDatabaseComparisonDao dao;
    private ReplayDatabaseComparisonVersionDao versionDao;
    private ReplayBaseMetadataService metadataService;
    private ReplayDatabaseComparisonService service;

    private ReplayDbCompareSaveRequest partitionSave(String table, Long version, String value) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"tableName\":\"" + table + "\",\"domainName\":\"存款组\","
                + "\"groupOwnerEmpNo\":\"101\",\"fieldNames\":[\"acct_no\"],"
                + "\"version\":" + version + ",\"partitionNum\":" + value + "}",
                ReplayDbCompareSaveRequest.class);
    }

    private ReplayDbCompareSaveRequest sampleSave(Long version, String value) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"tableName\":\"acct_master\",\"domainName\":\"存款组\",\"groupOwnerEmpNo\":\"101\","
                + "\"fieldNames\":[\"acct_no\"],\"version\":" + version + ",\"sampleLimit\":" + value + "}",
                ReplayDbCompareSaveRequest.class);
    }

    private ReplayDbCompareSaveRequest maxSave(Long version, String value) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue("{\"tableName\":\"acct_master\",\"domainName\":\"存款组\",\"groupOwnerEmpNo\":\"101\","
                        + "\"fieldNames\":[\"acct_no\"],\"version\":" + version + ",\"maxPartitionNum\":" + value + "}",
                        ReplayDbCompareSaveRequest.class);
    }

    private int maximum(Object value) {
        return new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .valueToTree(value).path("maxPartitionNum").asInt();
    }

    @Test
    void maximumHashPartitionsDefaultTo64AndAreEditableWithoutPartitionAdmin() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(maxSave(null, "null"), operator);
        assertEquals(64, maximum(created));
        var changed = service.update(created.id(), maxSave(created.version(), "100"), operator);
        assertEquals(100, maximum(changed));
        assertEquals(1, changed.partitionNum());
        assertEquals(100, changed.sampleLimit());
        assertEquals(created.version() + 1, changed.version());
        assertEquals(changed.version(), service.update(changed.id(), maxSave(changed.version(), "100"), operator).version());
        assertEquals(100, maximum(service.update(changed.id(), maxSave(changed.version(), "null"), operator)));
        var currentMetadata = metadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        when(metadataService.inspectTable("acct_master")).thenReturn(currentMetadata);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", currentMetadata));
        assertEquals(100, maximum(service.detail(changed.id())));
        assertEquals(100, maximum(service.search(ReplayDbCompareQuery.empty(0, 50)).items().get(0)));
        assertEquals("64", jdbc.queryForObject("SELECT before_value FROM dii_replay_db_compare_audit_detail WHERE field_code='maxPartitionNum'", String.class));
        assertEquals("100", jdbc.queryForObject("SELECT after_value FROM dii_replay_db_compare_audit_detail WHERE field_code='maxPartitionNum'", String.class));
        assertThrows(ReplayDatabaseComparisonVersionConflictException.class,
                () -> service.update(changed.id(), maxSave(created.version(), "256"), operator));
        doThrow(new IllegalStateException("field write failed")).when(dao).replaceFields(org.mockito.ArgumentMatchers.anyLong(), any(), any());
        assertThrows(IllegalStateException.class,
                () -> service.update(changed.id(), maxSave(changed.version(), "256"), operator));
        assertEquals(100, maximum(dao.findByIdIncludingDeleted(changed.id())));
        assertEquals(changed.version(), dao.findByIdIncludingDeleted(changed.id()).version());
    }

    @Test
    void maximumHashPartitionsSurviveMetadataMaintenanceAndReregistration() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(maxSave(null, "256"), operator);
        assertEquals(256, maximum(created));
        var currentMetadata = metadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        when(metadataService.inspectTable("acct_master")).thenReturn(currentMetadata);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", currentMetadata));
        service.synchronizePrimaryKeys();
        var current = dao.findByIdIncludingDeleted(created.id());
        assertEquals(256, maximum(current));
        var deleted = service.delete(current.id(), new ReplayDbCompareDeleteRequest(current.version(), "删除"), operator);
        var restored = service.reregister(current.id(), new ReplayDbCompareReregisterRequest(deleted.version(),
                "存款组", "101", List.of("acct_no"), "恢复"), operator);
        assertEquals(256, maximum(restored));
        var deletedAgain = service.delete(restored.id(), new ReplayDbCompareDeleteRequest(restored.version(), "删除"), operator);
        var changedOnRestore = service.reregister(restored.id(), new ReplayDbCompareReregisterRequest(deletedAgain.version(),
                "存款组", "101", List.of("acct_no"), "恢复", null, null, null, null, null, 100), operator);
        assertEquals(100, maximum(changedOnRestore));
    }

    @Test void sampleLimitUsesPartitionPermissionAndPreservesOnOrdinarySave() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), operator);
        assertEquals(100, created.sampleLimit());
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () ->
                service.update(created.id(), sampleSave(created.version(), "17"), operator));
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("creator"));
        service.setPartitionProperties(properties);
        var changed = service.update(created.id(), sampleSave(created.version(), "17"), operator);
        assertEquals(17, changed.sampleLimit());
        assertEquals(created.version()+1, changed.version());

    }

    @Test void fullDifferenceSamplingUsesExistingPermissionAndSurvivesOmittedEditsAndReregistration() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var request = assertDoesNotThrow(() -> sampleSave(null, "-1"));
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class,
                () -> service.create(request, operator));
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("creator"));
        service.setPartitionProperties(properties);

        ReplayDbCompareSampleLimitMigrationFixture.apply(jdbc);
        when(metadataService.inspectTable("acct_master")).thenReturn(
                metadata("acct_master", List.of("acct_no"), List.of("acct_no")));
        var created = service.create(request, operator);
        assertEquals(-1, created.sampleLimit());
        assertEquals(-1, service.detail(created.id()).sampleLimit());
        assertEquals("-1", jdbc.queryForObject("SELECT after_value FROM dii_replay_db_compare_audit_detail "
                + "WHERE field_code='sampleLimit' AND before_value='100'", String.class));
        var hasher = new ReplayDatabaseComparisonConfigurationHasher();
        assertNotEquals(hasher.hash(List.of(created)), hasher.hash(List.of(created.withSampleLimit(100))));

        properties.setPartitionAdminEmpNos(List.of());
        var edited = service.update(created.id(),
                save("acct_master", "存款组", "101", List.of("acct_no"), created.version()), operator);
        assertEquals(-1, edited.sampleLimit());
        var deleted = service.delete(edited.id(), new ReplayDbCompareDeleteRequest(edited.version(), "删除"), operator);
        var restored = service.reregister(edited.id(), new ReplayDbCompareReregisterRequest(deleted.version(),
                "存款组", "101", List.of("acct_no"), "恢复", null, null), operator);
        assertEquals(-1, restored.sampleLimit());
    }

    @Test void sampleLimitKeepsTheStrictIntegerWireContract() throws Exception {
        for (String invalid : List.of("-2", "10001", "-1.0", "0.5", "\"-1\"", "true", "9223372036854775808")) {
            assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class, () -> sampleSave(null, invalid));
        }
        assertEquals(0, sampleSave(null, "0").sampleLimit());
        assertEquals(10000, sampleSave(null, "10000").sampleLimit());
        assertEquals(-1, assertDoesNotThrow(() -> sampleSave(null, "-1")).sampleLimit());
    }

    @Test void sampleLimitReregisterAndMetadataRefreshKeepTheConfiguredValue() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () -> service.create(sampleSave(null,"19"),operator));
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("100"));
        service.setPartitionProperties(properties);
        var created = service.create(sampleSave(null,"19"), operator);
        var currentMetadata = metadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        when(metadataService.inspectTable("acct_master")).thenReturn(currentMetadata);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", currentMetadata));
        service.synchronizePrimaryKeys();
        var current = dao.findByIdIncludingDeleted(created.id());
        assertEquals(19, current.sampleLimit());
        var deleted = service.delete(current.id(),new ReplayDbCompareDeleteRequest(current.version(),"删除"),operator);
        var request = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"version\":"+deleted.version()+",\"domainName\":\"存款组\",\"groupOwnerEmpNo\":\"101\","
                +"\"fieldNames\":[\"acct_no\"],\"reason\":\"恢复\",\"sampleLimit\":10000}",ReplayDbCompareReregisterRequest.class);
        properties.setPartitionAdminEmpNos(List.of());
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () -> service.reregister(current.id(),request,operator));
        assertTrue(dao.findByIdIncludingDeleted(current.id()).deleted());
        properties.setPartitionAdminEmpNos(List.of("100"));
        assertEquals(10000,service.reregister(current.id(),request,operator).sampleLimit());
    }

    @Test
    void ordinarySaveAcceptsUsernameAndPersistsPartitionOnlyChangesAtomically() throws Exception {
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("creator", "editor"));
        service.setPartitionProperties(properties);
        var creator = new ReplayIssueOperator("creator", "创建人");
        var editor = new ReplayIssueOperator("editor", "编辑人");
        var created = service.create(partitionSave("acct_master", null, "8"), creator);
        assertEquals(8, created.partitionNum());
        var updated = service.update(created.id(), partitionSave("acct_master", created.version(), "16"), editor);
        assertEquals(16, updated.partitionNum());
        assertEquals(created.version() + 1, updated.version());
        var events = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50));
        assertTrue(service.auditDetails(events.items().get(0).id()).stream().anyMatch(d ->
                "partitionNum".equals(d.fieldCode()) && "8".equals(d.beforeValue()) && "16".equals(d.afterValue())));
        assertEquals(updated.version(), service.update(updated.id(), partitionSave("acct_master", updated.version(), "16"), editor).version());
        assertThrows(ReplayDatabaseComparisonVersionConflictException.class, () ->
                service.update(created.id(), partitionSave("acct_master", created.version(), "32"), editor));
        doThrow(new IllegalStateException("field write failed")).when(dao).replaceFields(org.mockito.ArgumentMatchers.anyLong(), any(), any());
        assertThrows(IllegalStateException.class, () ->
                service.update(updated.id(), partitionSave("acct_master", updated.version(), "32"), editor));
        assertEquals(16, dao.findByIdIncludingDeleted(updated.id()).partitionNum());
        assertEquals(updated.version(), dao.findByIdIncludingDeleted(updated.id()).version());
        assertEquals(events.total(), dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void unauthorizedOrdinarySavesPreserveCountsAndRejectChanges() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(partitionSave("acct_master", null, "1"), operator);
        assertEquals(1, created.partitionNum());
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () ->
                service.create(partitionSave("other_table", null, "8"), operator));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET partition_num=16 WHERE id=?", created.id());
        assertEquals(16, service.update(created.id(), save("acct_master", "公共组", "101", List.of("acct_no"), created.version()), operator).partitionNum());
        var saved = dao.findByIdIncludingDeleted(created.id());
        assertEquals(16, service.update(saved.id(), partitionSave("acct_master", saved.version(), "16"), operator).partitionNum());
        saved = dao.findByIdIncludingDeleted(created.id());
        final var current = saved;
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () ->
                service.update(current.id(), partitionSave("acct_master", current.version(), "32"), operator));
        assertEquals(16, dao.findByIdIncludingDeleted(created.id()).partitionNum());
    }

    @Test
    void reregisterPreservesCountUnlessAuthorizedToChangeIt() throws Exception {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(partitionSave("acct_master", null, "1"), operator);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET partition_num=16 WHERE id=?", created.id());
        var deleted = service.delete(created.id(), new ReplayDbCompareDeleteRequest(created.version(), "删除"), operator);
        var unchanged = service.reregister(deleted.id(), new ReplayDbCompareReregisterRequest(
                deleted.version(), "存款组", "101", List.of("acct_no"), "恢复"), operator);
        assertEquals(16, unchanged.partitionNum());
        deleted = service.delete(unchanged.id(), new ReplayDbCompareDeleteRequest(unchanged.version(), "删除"), operator);
        var request = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                "{\"version\":" + deleted.version() + ",\"domainName\":\"存款组\",\"groupOwnerEmpNo\":\"101\","
                        + "\"fieldNames\":[\"acct_no\"],\"reason\":\"恢复\",\"partitionNum\":256}",
                ReplayDbCompareReregisterRequest.class);
        final long id = deleted.id();
        assertThrows(ReplayDatabaseComparisonPartitionForbiddenException.class, () -> service.reregister(id, request, operator));
        assertTrue(dao.findByIdIncludingDeleted(id).deleted());
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("100"));
        service.setPartitionProperties(properties);
        assertEquals(256, service.reregister(id, request, operator).partitionNum());
    }

    @Test
    void registrationPartitionRequiresJsonIntegerInRange() {
        for (String value : List.of("0", "257", "-1", "1.5", "\"16\"", "true", "{}", "2147483648")) {
            assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                    () -> partitionSave("acct_master", null, value), value);
        }
    }

    @Test
    void partitionUpdateIsVersionedAuditedAndPreservedByOrdinaryEditsAndSync() {
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("200"));
        service.setPartitionProperties(properties);
        var created = createWithMetadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        var operator = new ReplayIssueOperator("editor", "编辑人");
        var updated = service.updatePartitioning(created.id(), created.version(), 8, operator);
        assertEquals(8, updated.partitionNum());
        assertEquals(created.version() + 1, updated.version());
        var events = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50));
        var detail = service.auditDetails(events.items().get(0).id()).get(0);
        assertEquals("partitionNum", detail.fieldCode());
        assertEquals("1", detail.beforeValue());
        assertEquals("8", detail.afterValue());
        assertEquals(updated.version(), service.updatePartitioning(
                created.id(), updated.version(), 8, operator).version());
        assertEquals(events.total(), dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
        assertThrows(ReplayDatabaseComparisonVersionConflictException.class,
                () -> service.updatePartitioning(created.id(), created.version(), 16, operator));
        var edited = service.update(created.id(), save("acct_master", "公共组", "102",
                List.of("acct_no"), updated.version()), operator);
        assertEquals(8, edited.partitionNum());
        var currentMetadata = metadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        when(metadataService.inspectTable("acct_master")).thenReturn(currentMetadata);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", currentMetadata));
        assertEquals(8, service.detail(created.id()).partitionNum());
        assertEquals(8, service.search(ReplayDbCompareQuery.empty(0, 50)).items().get(0).partitionNum());
        service.synchronizePrimaryKeys();
        assertEquals(8, dao.findByIdIncludingDeleted(created.id()).partitionNum());
    }

    @Test
    void partitionUpdateRejectsUnauthorizedOperatorsAndInvalidCounts() {
        var created = createWithMetadata("acct_master", List.of("acct_no"), List.of("acct_no"));
        var operator = new ReplayIssueOperator("editor", "编辑人");
        assertThrows(com.axonlink.ai.replay.dbcompare.service.ReplayDatabaseComparisonPartitionForbiddenException.class,
                () -> service.updatePartitioning(created.id(), created.version(), 8, operator));
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("200"));
        service.setPartitionProperties(properties);
        for (Integer count : java.util.Arrays.asList(null, 0, -1, 257)) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.updatePartitioning(created.id(), created.version(), count, operator));
        }
        assertEquals(1, dao.findByIdIncludingDeleted(created.id()).partitionNum());
    }

    @Test
    void assemblesPagedAuditGroupsWithLatestOperator() {
        createWithMetadata("acct_master", List.of("acct_no"), List.of("acct_no"));

        ReplayDbCompareAuditGroupPage page = service.searchGroupedAudits(
                ReplayDbCompareAuditQuery.empty(0, 20));

        assertEquals(1, page.totalElements());
        assertEquals(1, page.totalPages());
        assertEquals("acct_master", page.content().get(0).tableName());
        assertEquals("creator", page.content().get(0).latestOperatorUsername());
        assertEquals("创建人", page.content().get(0).latestOperatorName());
        assertEquals(1, page.content().get(0).events().size());
    }

    @Test
    void auditDetailsMergeLegacyConditionAndLimitIntoReadableQueryCondition() {
        LocalDateTime operatedAt = LocalDateTime.of(2026, 9, 18, 9, 14, 58);
        long eventId = dao.insertAuditEvent(new ReplayDbCompareAuditEvent(
                null, 99L, "base_schema", "acct_master",
                ReplayDbCompareAuditOperation.UPDATE, 1L, 2, null,
                "100", "creator", "创建人", operatedAt));
        String conditionJson = new ReplayDatabaseComparisonConditionCodec().encode(
                new ReplayDbCompareConditionTree(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareConditionGroup(
                                ReplayDbCompareConditionConnector.AND,
                                List.of(new ReplayDbCompareCondition(
                                        "cst_id", ReplayDbCompareConditionOperator.EQ,
                                        List.of("22")))))));
        dao.insertAuditDetails(eventId, List.of(
                new ReplayDbCompareAuditDetail(
                        null, eventId, 1, ReplayDbCompareChangeType.MODIFY,
                        "whereCondition", "WHERE 条件", "未配置", conditionJson, operatedAt),
                new ReplayDbCompareAuditDetail(
                        null, eventId, 2, ReplayDbCompareChangeType.MODIFY,
                        "compareLimit", "比对条数", "全表", "1000", operatedAt)), operatedAt);

        List<ReplayDbCompareAuditDetail> details = service.auditDetails(eventId);

        assertEquals(1, details.size());
        assertEquals("queryCondition", details.get(0).fieldCode());
        assertEquals("查询条件", details.get(0).fieldLabel());
        assertEquals("全表", details.get(0).beforeValue());
        assertEquals("where cst_id = '22'\nlimit 1000", details.get(0).afterValue());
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
        createUsers(jdbc);
        dao = spy(new ReplayDatabaseComparisonDao(jdbc));
        versionDao = new ReplayDatabaseComparisonVersionDao(jdbc);
        metadataService = mock(ReplayBaseMetadataService.class);
        when(metadataService.schemaName()).thenReturn("base_schema");
        when(metadataService.requireTableWithColumns(anyString(), any(Collection.class)))
                .thenAnswer(invocation -> {
                    Collection<String> fields = invocation.getArgument(1);
                    if (fields.isEmpty()) {
                        throw new IllegalArgumentException("至少选择一个比对字段");
                    }
                    return validated(invocation.getArgument(0), fields);
                });
        service = new ReplayDatabaseComparisonService(
                metadataService, dao, versionDao, new SysUserDao(jdbc),
                new ReplayDatabaseComparisonAuditDiff(), jdbc, CLOCK);
    }

    private BdTssBackfillResult backfill(List<BdTssBackfillScript.Entry> entries, ReplayIssueOperator actor) {
        var rows = java.util.stream.IntStream.range(0, entries.size())
                .mapToObj(i -> new BdTssBackfillScript.Row(i + 2, entries.get(i))).toList();
        return service.backfillBd(rows, actor);
    }

    private BdTssBackfillScript.Entry bdEntry(ReplayDbCompareRegistration row, String name) {
        var projection = ReplayDatabaseComparisonConfigScriptGenerator.tssProjection(row, null);
        var fields = projection.fields().stream().map(f -> new BdTssBackfillScript.Field(
                f.name(), f.type(), f.memo(), f.oldIndex(), f.newIndex(), f.key())).toList();
        return new BdTssBackfillScript.Entry(row.sourceTableName(), row.comparisonCode(), name,
                ReplayDatabaseComparisonConfigScriptGenerator.effectiveTssPartitionNum(row),
                row.sampleLimit(), row.maxPartitionNum(), projection.origSql(), projection.destSql(), fields);
    }

    @Test void bdBackfillUsesFullPhysicalTableAndSuffixAndAuditsOnlyActualChanges() {
        var creator = new ReplayIssueOperator("creator", "创建人");
        var editor = new ReplayIssueOperator("editor", "伪造的显示名");
        String source = "acct_master_2";
        var first = service.create(save(source, "存款组", "101", List.of("acct_no"), null), creator);
        var next = service.create(new ReplayDbCompareSaveRequest(source, "存款组", "101", List.of("acct_no", "status"),
                null, false, null, null, null, null, null, null, "第二组", true), creator);
        assertEquals("acct_master_2_1", next.comparisonCode());
        var noop = bdEntry(first, first.configurationName());
        var old = bdEntry(next, "回补后的名称");
        var key = old.fields().get(0);
        var changed = new BdTssBackfillScript.Entry(source, next.comparisonCode(), old.configurationName(),
                1, 100, 12, old.origSql(), old.destSql(), List.of(
                        new BdTssBackfillScript.Field(key.name(), "2", "新备注", null, 225L, true)));
        // Another physical table ends in a numeric suffix and shares a candidate code.
        var wrongSource = new BdTssBackfillScript.Entry("acct_master", first.comparisonCode(), "错误匹配",
                1, 100, 64, old.origSql(), old.destSql(), old.fields());
        var wrongCase = new BdTssBackfillScript.Entry(source.toUpperCase(java.util.Locale.ROOT),
                first.comparisonCode().toUpperCase(java.util.Locale.ROOT), "错误匹配", 1, 100, 64,
                old.origSql(), old.destSql(), old.fields());
        var result = backfill(List.of(noop, changed, wrongSource, wrongCase), editor);
        assertEquals(1, result.updated());
        assertEquals(1, result.unchanged());
        assertEquals(2, result.skipped());
        var updated = dao.findByIdIncludingDeleted(next.id());
        assertEquals(next.version() + 1, updated.version());
        assertEquals(first.version(), dao.findByIdIncludingDeleted(first.id()).version());
        assertEquals(changed.configurationName(), updated.configurationName());
        assertEquals(List.of("acct_no"), updated.fields().stream().map(ReplayDbCompareField::columnName).toList());
        assertEquals(changed, bdEntry(updated, updated.configurationName()));
        var event = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .filter(e -> "bd回补".equals(e.reason())).findFirst().orElseThrow();
        assertEquals("editor", event.operatorUsername());
        assertEquals("编辑人", event.operatorName());
        assertEquals(next.id(), event.registrationId());
        assertTrue(service.auditDetails(event.id()).stream().anyMatch(d -> d.fieldCode().equals("bdField")
                && d.beforeValue() != null && d.afterValue() != null && d.afterValue().contains("新备注")));
        assertEquals(1, backfill(List.of(changed), editor).unchanged());
        assertEquals(updated, dao.findByIdIncludingDeleted(next.id()));
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .filter(e -> "bd回补".equals(e.reason())).count());
        service.delete(next.id(), new ReplayDbCompareDeleteRequest(updated.version(), "删除登记"), creator);
        assertEquals(1, backfill(List.of(changed), editor).skipped());
    }

    @Test void bdBackfillSkipsMalformedAndDuplicateLinesBeforeWritingAndKeepsScriptOrder() throws Exception {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var a = service.create(save("a_test", "存款组", "101", List.of("acct_no"), null), actor);
        var b = service.create(save("b_test", "存款组", "101", List.of("acct_no"), null), actor);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String duplicate = "SELECT '" + java.util.Base64.getEncoder().encodeToString(
                mapper.writeValueAsBytes(bdEntry(a, "重复"))) + "' AS bd_tss_config;\n";
        String good = "SELECT '" + java.util.Base64.getEncoder().encodeToString(
                mapper.writeValueAsBytes(bdEntry(b, "保留"))) + "' AS bd_tss_config;\n";
        String file = "-- BD TSS BACKFILL V1\n" + duplicate + "\nDELETE FROM a_test;\n" + good + duplicate;
        var rows = BdTssBackfillScript.read(new org.springframework.mock.web.MockMultipartFile(
                "file", file.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var result = service.backfillBd(rows, actor);
        assertEquals(3, result.failed());
        assertEquals(1, result.updated());
        assertEquals(0, result.skipped());
        assertEquals(0, result.unchanged());
        assertEquals(List.of(2, 4, 5, 6), result.items().stream().map(BdTssBackfillResult.Item::lineNumber).toList());
        assertEquals(List.of("FAILED", "FAILED", "UPDATED", "FAILED"),
                result.items().stream().map(i -> i.status().name()).toList());
        assertEquals("a_test", result.items().get(0).comparisonCode());
        assertTrue(result.items().get(0).message().contains("重复"));
        assertTrue(result.items().get(1).message().contains("格式"));
        assertEquals(a, dao.findByIdIncludingDeleted(a.id()));
        assertEquals("保留", dao.findByIdIncludingDeleted(b.id()).configurationName());
        assertEquals(1, service.backfillBd(rows, actor).unchanged());
    }

    @Test void bdBackfillRollsBackTheAuditHeaderAndFieldsIfAuditDetailsFailAndHidesDriverText() {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var a = service.create(save("a_test", "存款组", "101", List.of("acct_no", "status"), null), actor);
        var b = service.create(save("b_test", "存款组", "101", List.of("acct_no"), null), actor);
        var before = bdEntry(a, "不应写入");
        var changed = new BdTssBackfillScript.Entry(a.sourceTableName(), a.comparisonCode(), before.configurationName(),
                1, 100, 64, before.origSql(), before.destSql(), List.of(before.fields().get(0)));
        doThrow(new org.springframework.dao.DataIntegrityViolationException("sensitive SQL before_value",
                        new java.sql.SQLException("driver secret", "23000", 1062)))
                .doCallRealMethod().when(dao).insertAuditDetails(org.mockito.ArgumentMatchers.anyLong(), any(), any());
        var result = backfill(List.of(changed, bdEntry(b, "成功")), actor);
        assertEquals(1, result.updated());
        assertEquals(1, result.failed());
        assertFalse(result.items().get(0).message().contains("sensitive"));
        assertFalse(result.items().get(0).message().contains("driver secret"));
        assertTrue(result.items().get(0).message().contains("写入审计"));
        assertTrue(result.items().get(0).message().contains("SQLSTATE 23000"));
        assertEquals(a, dao.findByIdIncludingDeleted(a.id()));
        assertEquals("成功", dao.findByIdIncludingDeleted(b.id()).configurationName());
        assertEquals(List.of(b.id()), jdbc.queryForList(
                "SELECT registration_id FROM dii_replay_db_compare_audit_event WHERE reason='bd回补'", Long.class));
        assertEquals(1, backfill(List.of(changed), actor).updated());
    }

    @Test void unreadableStoredRegistrationDoesNotBlockIndependentRowsOrExposePayloads() {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var a = service.create(save("a_test", "存款组", "101", List.of("acct_no"), null), actor);
        var b = service.create(save("b_test", "存款组", "101", List.of("acct_no"), null), actor);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET bd_tss_overrides=? WHERE id=?",
                "private broken settings", a.id());
        var result = backfill(List.of(bdEntry(a, "损坏"), bdEntry(b, "仍可更新")), actor);
        assertEquals(1, result.failed());
        assertEquals(1, result.updated());
        assertTrue(result.items().get(0).message().contains("读取登记"));
        assertFalse(result.items().get(0).message().contains("private"));
        assertEquals("仍可更新", dao.findByIdIncludingDeleted(b.id()).configurationName());
    }

    @Test void bdBackfillNeverSelectsAnIdenticalTableInAnotherSchema() {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var local = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), actor);
        var foreign = service.create(save("foreign_acct", "存款组", "101", List.of("acct_no"), null), actor);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET schema_name=?, table_name=?, source_table_name=? WHERE id=?",
                "foreign_schema", local.comparisonCode(), local.sourceTableName(), foreign.id());
        var requested = bdEntry(local, "新配置名");
        assertEquals(1, backfill(List.of(requested), actor).updated());
        var changed = dao.findByIdIncludingDeleted(local.id());
        assertEquals("新配置名", changed.configurationName());
        assertEquals(foreign.version(), dao.findByIdIncludingDeleted(foreign.id()).version());
        service.delete(local.id(), new ReplayDbCompareDeleteRequest(changed.version(), "删除"), actor);
        assertEquals(1, backfill(List.of(requested), actor).skipped());
        assertEquals(foreign.version(), dao.findByIdIncludingDeleted(foreign.id()).version());
    }

    @Test void bdBackfillIsolatesInvalidAndUnauthorizedChangesAndRollsBackOnlyTheConflictingWrite() {
        var user = new ReplayIssueOperator("creator", "创建人");
        var a = service.create(save("a_test", "存款组", "101", List.of("acct_no"), null), user);
        var b = service.create(save("b_test", "存款组", "101", List.of("acct_no", "status"), null), user);
        var c = service.create(save("c_test", "存款组", "101", List.of("acct_no"), null), user);
        var first = bdEntry(a, "新名称");
        var second = bdEntry(b, "新名称");
        var last = bdEntry(c, "新名称");
        var invalid = new BdTssBackfillScript.Entry(b.sourceTableName(), b.comparisonCode(), second.configurationName(),
                1, 100, 64, "DELETE FROM b_test", second.destSql(), second.fields());
        var result = backfill(List.of(first, invalid, last), user);
        assertEquals(List.of("UPDATED", "FAILED", "UPDATED"), result.items().stream().map(i -> i.status().name()).toList());
        assertTrue(result.items().get(1).message().contains("源库 SQL"));
        assertEquals(2, result.updated());
        assertThrows(IllegalArgumentException.class, () -> BdTssBackfillPlan.query(
                "(select acct_no from b_test;) orig", "", "", null, null));
        var unauthorized = new BdTssBackfillScript.Entry(b.sourceTableName(), b.comparisonCode(), second.configurationName(),
                2, 100, 64, second.origSql(), second.destSql(), second.fields());
        var retried = backfill(List.of(first, unauthorized, last), user);
        assertEquals(2, retried.unchanged());
        assertTrue(retried.items().get(1).message().contains("无权"));
        assertTrue(retried.items().get(1).message().contains("读取分区数"));
        assertFalse(retried.items().get(1).message().contains("样本数"));
        doThrow(new ReplayDatabaseComparisonVersionConflictException()).when(dao).saveBdTssProjection(
                org.mockito.ArgumentMatchers.eq(b.id().longValue()), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
        var changeFields = new BdTssBackfillScript.Entry(b.sourceTableName(), b.comparisonCode(), "中间项修改",
                1, 100, 64, second.origSql(), second.destSql(), List.of(second.fields().get(0)));
        var conflict = backfill(List.of(bdEntry(a, "再修改"), changeFields, bdEntry(c, "再修改")), user);
        assertEquals(2, conflict.updated());
        assertTrue(conflict.items().get(1).message().contains("刷新"));
        assertEquals(a.version() + 2, dao.findByIdIncludingDeleted(a.id()).version());
        assertEquals(b, dao.findByIdIncludingDeleted(b.id()));
        assertEquals(c.version() + 2, dao.findByIdIncludingDeleted(c.id()).version());
        assertEquals(4, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .filter(e -> "bd回补".equals(e.reason())).count());
    }

    @Test void bdBackfillKeepsLegacyNativePartitionOnNoopAndEnforcesRightsForNewEffectivePartition() throws Exception {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var properties = new com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties();
        properties.setPartitionAdminEmpNos(List.of("creator"));
        service.setPartitionProperties(properties);
        var row = service.create(partitionSave("acct_master", null, "8"), actor);
        var legacy = bdEntry(row, row.configurationName());
        assertEquals(1, legacy.partitionNum());
        var padded = legacy.fields().stream().map(f -> new BdTssBackfillScript.Field(
                " " + f.name().toUpperCase(java.util.Locale.ROOT) + " ", f.type(), f.memo(), f.oldIndex(), f.newIndex(), f.key())).toList();
        var paddedEntry = new BdTssBackfillScript.Entry(legacy.sourceTableName(), legacy.comparisonCode(), legacy.configurationName(),
                1, 100, 64, legacy.origSql(), legacy.destSql(), padded);
        var editor = new ReplayIssueOperator("editor", "编辑人");
        assertEquals(1, backfill(List.of(paddedEntry), editor).unchanged());
        assertEquals(8, dao.findByIdIncludingDeleted(row.id()).partitionNum());
        var desired = new BdTssBackfillScript.Entry(legacy.sourceTableName(), legacy.comparisonCode(), legacy.configurationName(),
                8, 100, 64, legacy.origSql(), legacy.destSql(), legacy.fields());
        assertEquals("FAILED", backfill(List.of(desired), editor).items().get(0).status().name());
        assertEquals(1, backfill(List.of(desired), actor).updated());
        assertEquals(1, backfill(List.of(desired), editor).unchanged());
        assertEquals(8, bdEntry(dao.findByIdIncludingDeleted(row.id()), row.configurationName()).partitionNum());
    }

    @Test
    void bdBackfillIdentifiesTheInvalidSideAndCommitsEarlierChanges() {
        var actor = new ReplayIssueOperator("creator", "创建人");
        var first = service.create(save("a_test", "存款组", "101", List.of("acct_no"), null), actor);
        var second = service.create(save("b_test", "存款组", "101", List.of("acct_no"), null), actor);
        var baseline = bdEntry(second, second.configurationName());
        String outerFilter = "(select result_q.acct_no from (select acct_no from b_test) result_q where acct_no > 0) dest";
        var unsafe = new BdTssBackfillScript.Entry("b_test", "b_test", second.configurationName(),
                1, 100, 64, baseline.origSql(), outerFilter, baseline.fields());
        var result = backfill(List.of(bdEntry(first, "新名称"), unsafe), actor);
        var error = result.items().get(1);
        assertEquals("b_test", error.comparisonCode());
        assertTrue(error.message().contains("目标库 SQL"));
        assertTrue(error.message().contains("result_q") && error.message().contains("外层"));
        assertEquals(first.version() + 1, dao.findByIdIncludingDeleted(first.id()).version());
        assertEquals(second.version(), dao.findByIdIncludingDeleted(second.id()).version());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_db_compare_audit_event WHERE reason='bd回补'", Integer.class));
    }

    static java.util.stream.Stream<Arguments> bdCustomRegistrationQueries() {
        String dates = "select acct_no from acct_master a where not exists (select 1 from due_dates d "
                + "where d.acct_no=a.acct_no and d.expdt=(select txn_dt - interval '90 days' from calendar))";
        String grouped = "select acct_no from acct_master a where not exists (select 1 from detail c "
                + "where c.acct_no=a.acct_no and c.acct_no in (select b.acct_no from txn b, calendar d "
                + "where b.txn_dt=d.biz_dt group by b.acct_no having count(*)=1))";
        return java.util.stream.Stream.of(
                Arguments.of("select acct_no from acct_master where acct_no > 0", "select acct_no from acct_master where acct_no > 5", false),
                Arguments.of("select acct_no from acct_master where deal_ind = '1'", "select acct_no from acct_master where deal_ind = '2'", true),
                Arguments.of("select tmp.acct_no from (select acct_no, row_number() over (partition by acct_no order by status desc) as seq from acct_master) tmp where seq=1",
                        "select tmp.acct_no from (select acct_no, row_number() over (partition by acct_no order by status asc) as seq from acct_master) tmp where tmp.seq=1", true),
                Arguments.of(dates, dates.replace("90 days", "91 days"), false),
                Arguments.of(grouped, grouped.replace("count(*)=1", "count(1)>=2"), false));
    }

    @ParameterizedTest
    @MethodSource("bdCustomRegistrationQueries")
    void bdBackfillStoresBothEditedQuerySidesInNativeCustomRegistration(String source, String target, boolean wrapped) {
        var creator = new ReplayIssueOperator("creator", "创建人");
        var row = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), creator);
        var baseline = bdEntry(row, row.configurationName());
        var custom = mock(ReplayDatabaseComparisonCustomSqlAnalyzer.class);
        service.setCustomSqlAnalyzer(custom);
        var sourceSql = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(source).sql();
        var targetSql = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(target).sql();
        var columns = List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn("acct_no", "acct_no", "int", 1));
        var key = List.of("acct_no");
        when(custom.prepare(sourceSql, targetSql, key, key, null)).thenReturn(new ReplayDatabaseComparisonCustomSqlAnalyzer.PreparedSql(
                new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis(sourceSql, "base_schema", "acct_master", null, columns, key),
                new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis(targetSql, "base_schema", "acct_master", null, columns, key),
                row.fields(), new com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareKeySelection("SQL_RESULT_KEY", "RESULT_KEY", key)));
        String shell = wrapped ? "(select result_q.\"acct_no\" as \"acct_no\" from (\n%s\n) result_q)" : "(%s)";
        var changed = new BdTssBackfillScript.Entry(baseline.sourceTableName(), baseline.comparisonCode(), baseline.configurationName(),
                1, 100, 64, shell.formatted(source) + " orig", shell.formatted(target) + " dest", baseline.fields());
        assertEquals(1, backfill(List.of(changed), creator).updated());
        var updated = dao.findByIdIncludingDeleted(row.id());
        assertEquals("acct_master", updated.customSql().targetTableName());
        assertEquals(sourceSql, updated.customSql().sql());
        assertEquals(targetSql, updated.customSql().targetSql());
        assertEquals(changed, bdEntry(updated, updated.configurationName()));
        assertEquals(1, backfill(List.of(changed), creator).unchanged());
    }

    @Test void personnelListOverridesLegacyRegistrationValues() {
        var people = mock(com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao.class);
        when(people.findByTableName("acct_master")).thenReturn(new com.axonlink.ai.replay.dto.ReplayDatabaseTablePersonRow(
                1L, "贷款组", "acct_master", "账户", "张三(dev1)", "dev1", "", "王五(owner1)、赵六(owner2)", "owner1、owner2", "101、102", java.time.LocalDateTime.now()));
        service.setTablePersonDao(people);
        var created = service.create(save("acct_master", "存款组", "错误人员", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        assertEquals("贷款组", created.domainName());
        assertEquals("张三", created.reviserName());
        assertEquals("dev1", created.reviserUsername());
        assertEquals("101、102", created.groupOwnerEmpNo());
        assertEquals("王五(owner1)、赵六(owner2)",created.groupOwnerName());
        when(metadataService.inspectTable("acct_master")).thenReturn(new ReplayBaseMetadataSnapshot(false,"acct_master",null,List.of()));
        assertEquals("王五(owner1)、赵六(owner2)",service.detail(created.id()).groupOwnerName());
    }

    @Test void newRegistrationRequiresPersonnelListRow() {
        service.setTablePersonDao(mock(com.axonlink.ai.replay.persistence.ReplayDatabaseTablePersonDao.class));
        var error = assertThrows(IllegalArgumentException.class, () -> service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人")));
        assertTrue(error.getMessage().contains("请先导入人员清单"));
    }

    @Test void changingOnlyIndexChoiceCreatesAuditAndRetainsPhysicalPrimaryFlag() {
        var physical = new ReplayBaseColumnOption("acct_no", "账号", "text", 1, true, 1);
        var unique = new ReplayBaseColumnOption("customer_no", "客户号", "text", 2, false, null);
        var keys = List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("acct_pkey", "PRIMARY_KEY", List.of("acct_no")),
                new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("customer_unique", "UNIQUE_INDEX", List.of("customer_no")));
        when(metadataService.requireTableWithColumns("acct_master", List.of("acct_no", "customer_no")))
                .thenReturn(new ReplayBaseValidatedTable("base_schema", "acct_master", "账户", List.of(physical, unique), List.of(physical), List.of(physical, unique), keys));
        var created = service.create(save("acct_master", "存款组", "101", List.of("acct_no", "customer_no"), null), new ReplayIssueOperator("creator", "创建人"));
        var changed = service.update(created.id(), new ReplayDbCompareSaveRequest("acct_master", "存款组", "101",
                List.of("acct_no", "customer_no"), created.version(), false, null, null, null, null, "customer_unique"), new ReplayIssueOperator("editor", "编辑人"));
        assertEquals(created.version() + 1, changed.version());
        assertTrue(changed.fields().get(0).primaryKey());
        var update = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .filter(event -> event.operation() == ReplayDbCompareAuditOperation.UPDATE).findFirst().orElseThrow();
        var detail = service.auditDetails(update.id()).stream().filter(d -> d.fieldCode().equals("comparisonKey")).findFirst().orElseThrow();
        assertTrue(detail.beforeValue().contains("acct_pkey"));
        assertTrue(detail.afterValue().contains("customer_unique"));
    }

    @Test void uniqueSelectionPersistsAcrossUpdateDetailListAndSyncWithoutAddingPhysicalPrimary() {
        var physical = new ReplayBaseColumnOption("acct_no", "账号", "text", 1, true, 1);
        var unique = new ReplayBaseColumnOption("customer_no", "客户号", "text", 2, false, null);
        var keys = List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("acct_pkey", "PRIMARY_KEY", List.of("acct_no")),
                new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("customer_unique", "UNIQUE_INDEX", List.of("customer_no")));
        when(metadataService.requireTableWithColumns("acct_master", List.of("customer_no")))
                .thenReturn(new ReplayBaseValidatedTable("base_schema", "acct_master", "账户", List.of(unique), List.of(physical), List.of(physical, unique), keys));
        var request = new ReplayDbCompareSaveRequest("acct_master", "存款组", "101", List.of("customer_no"), null,
                false, null, 10L, null, null, "customer_unique");
        var created = service.create(request, new ReplayIssueOperator("creator", "创建人"));
        assertEquals("customer_unique", created.comparisonKey().indexName());
        assertFalse(created.fields().get(0).primaryKey());
        var metadata = new ReplayBaseMetadataSnapshot(true, "acct_master", "账户", List.of(physical, unique), keys);
        when(metadataService.inspectTable("acct_master")).thenReturn(metadata);
        when(metadataService.inspectTables(any())).thenReturn(Map.of("acct_master", metadata));
        var updated = service.update(created.id(), new ReplayDbCompareSaveRequest("acct_master", "公共组", "101",
                List.of("customer_no"), created.version(), false, null, 10L), new ReplayIssueOperator("editor", "编辑人"));
        assertEquals(created.comparisonKey(), updated.comparisonKey());
        assertEquals(List.of("customer_no"), updated.orderingPrimaryKeyNames());
        assertEquals(created.comparisonKey(), service.detail(created.id()).comparisonKey());
        assertEquals(created.comparisonKey(), service.search(ReplayDbCompareQuery.empty(0, 50)).items().get(0).comparisonKey());
        assertEquals(0, service.synchronizePrimaryKeys().addedFieldCount());
        assertEquals(List.of("customer_no"), dao.findByIdIncludingDeleted(created.id()).fields().stream().map(ReplayDbCompareField::columnName).toList());

    }

    @Test void noPhysicalPrimaryDefaultsToWholeUniqueIndexAndRejectsIncompleteSelection() {
        var a = new ReplayBaseColumnOption("a", "A", "text", 1, false, null);
        var b = new ReplayBaseColumnOption("b", "B", "text", 2, false, null);
        var keys = List.of(new com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption("ab_unique", "UNIQUE_INDEX", List.of("b", "a")));
        when(metadataService.requireTableWithColumns("unique_only", List.of("a", "b")))
                .thenReturn(new ReplayBaseValidatedTable("base_schema", "unique_only", "唯一表", List.of(a, b), List.of(), List.of(a, b), keys));
        var created = service.create(save("unique_only", "存款组", "101", List.of("a", "b"), null), new ReplayIssueOperator("creator", "创建人"));
        assertEquals(List.of("b", "a"), created.comparisonKey().columnNames());
        when(metadataService.requireTableWithColumns("unique_only", List.of("a")))
                .thenReturn(new ReplayBaseValidatedTable("base_schema", "unique_only", "唯一表", List.of(a), List.of(), List.of(a,b), keys));
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(), save("unique_only", "存款组", "101", List.of("a"), created.version()), new ReplayIssueOperator("creator", "创建人")));
        assertEquals(created.version(), dao.findByIdIncludingDeleted(created.id()).version());
    }

    @Test
    void unrelatedLoggedInUserCanEditAndTrustedMetadataWins() {
        ReplayDbCompareRegistration created = service.create(
                save("ACCT_MASTER", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "伪造姓名"));

        ReplayDbCompareRegistration updated = service.update(
                created.id(),
                save("acct_master", "公共组", "102", List.of("customer_no", "acct_no"), created.version()),
                new ReplayIssueOperator("editor", "另一个伪造姓名"));

        assertEquals("母库账户主表", updated.tableComment());
        assertEquals("200", updated.reviserEmpNo());
        assertEquals("editor", updated.reviserUsername());
        assertEquals("编辑人", updated.reviserName());
        assertEquals("102", updated.groupOwnerEmpNo());
        assertEquals("钱经理", updated.groupOwnerName());
        assertEquals(List.of("customer_no", "acct_no"),
                updated.fields().stream().map(field -> field.columnName()).toList());
        assertEquals(2, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void createPersistsConditionOnNonComparisonColumnAndLimit() {
        List<ReplayBaseColumnOption> selected = List.of(
                new ReplayBaseColumnOption("acct_no", "账号", "character varying", 1, true, 1));
        List<ReplayBaseColumnOption> all = List.of(
                selected.get(0),
                new ReplayBaseColumnOption("status", "状态", "character varying", 2, false, null));
        when(metadataService.requireTableWithColumns("acct_master", List.of("acct_no")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "acct_master", "母库账户主表", selected, selected, all));
        ReplayDbCompareConditionTree condition = new ReplayDbCompareConditionTree(
                ReplayDbCompareConditionConnector.AND,
                List.of(new ReplayDbCompareConditionGroup(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareCondition(
                                "status", ReplayDbCompareConditionOperator.EQ, List.of("1"))))));

        ReplayDbCompareRegistration created = service.create(
                new ReplayDbCompareSaveRequest(
                        "acct_master", "存款组", "101", List.of("acct_no"),
                        null, false, condition, 1000L),
                new ReplayIssueOperator("creator", "创建人"));

        assertEquals("status", created.whereCondition().groups().get(0).conditions().get(0).columnName());
        assertEquals(1000L, created.compareLimit());
        assertTrue(created.metadataValidation() == null);
    }

    @Test
    void detailReportsMissingConditionFieldsSeparately() {
        ReplayDbCompareRegistration created = createWithMetadata(
                "acct_master", List.of("acct_no"), List.of("acct_no"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET where_condition_json=? WHERE id=?",
                "{\"connector\":\"AND\",\"groups\":[{\"connector\":\"AND\",\"conditions\":[{\"columnName\":\"legacy_status\",\"operator\":\"EQ\",\"values\":[\"1\"]}]}]}",
                created.id());
        when(metadataService.inspectTable("acct_master")).thenReturn(metadata(
                "acct_master", List.of("acct_no"), List.of("acct_no")));

        ReplayDbCompareRegistration detail = service.detail(created.id());

        assertEquals(List.of("legacy_status"),
                detail.metadataValidation().missingConditionFieldNames());
        assertTrue(detail.metadataValidation().missingFieldNames().isEmpty());
    }

    @Test
    void authenticatedUserWithoutEmployeeNumberCanCreateRegistration() {
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                "login-user", "登录用户", null, 1);

        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("login-user", "登录用户"));

        assertEquals("login-user", created.reviserEmpNo());
        assertEquals("login-user", created.reviserUsername());
        assertEquals("登录用户", created.reviserName());
    }

    @Test
    void technologyOwnerMustHaveRealEmployeeNumberForNewRegistration() {
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                "owner-user", "科技负责人", null, 1);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.create(
                save("acct_master", "存款组", "owner-user", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人")));
        assertTrue(error.getMessage().contains("工号"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_db_compare_registration", Integer.class));
    }

    @Test
    void technologyOwnerCanBeSelectedByUsernameWhenEmployeeNumberExists() {
        var created = service.create(
                save("acct_master", "存款组", "leader-a", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        assertEquals("101", created.groupOwnerEmpNo());
        assertEquals("赵经理", created.groupOwnerName());
    }

    @Test
    void technologyOwnerRejectsAnIdentityMatchingDifferentEmployeeAndUsername() {
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                "101", "另一行员", "900101", 1);
        assertThrows(IllegalArgumentException.class, () -> service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人")));
    }

    @Test
    void technologyOwnerSelectedByUsernameRejectsAnAmbiguousStoredEmployeeNumber() {
        jdbc.batchUpdate("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                List.of(new Object[]{"staff-owner", "行员负责人", "500101", 1},
                        new Object[]{"500101", "碰撞账号", null, 1}));
        assertThrows(IllegalArgumentException.class, () -> service.create(
                save("acct_master", "存款组", "staff-owner", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人")));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_db_compare_registration", Integer.class));
    }

    @Test
    void changingTechnologyOwnerRejectsAnEmployeeNumberSharedByDifferentUsers() {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), operator);
        jdbc.batchUpdate("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                List.of(new Object[]{"staff-owner", "行员负责人", "500101", 1},
                        new Object[]{"duplicate-owner", "同工号行员", "500101", 1}));
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                save("acct_master", "公共组", "staff-owner", List.of("acct_no"), created.version()), operator));
        var retained = dao.findByIdIncludingDeleted(created.id());
        assertEquals("101", retained.groupOwnerEmpNo());
        assertEquals("存款组", retained.domainName());
        assertEquals(created.version(), retained.version());
    }

    @Test
    void technologyOwnerLookupSearchesEmployeeNumberAndExcludesExternalOrInactiveUsers() {
        jdbc.batchUpdate("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                List.of(new Object[]{"staff-owner", "行员负责人", "500101", 1},
                        new Object[]{"500101", "外部负责人", null, 1},
                        new Object[]{"blank-owner", "行员空工号", " ", 1},
                        new Object[]{"disabled-owner", "行员停用", "500102", 0}));
        var byEmpNo = service.searchTechnologyOwners("500101", 20);
        assertEquals(1, byEmpNo.size());
        assertEquals("staff-owner", byEmpNo.get(0).username());
        assertEquals("500101", byEmpNo.get(0).empNo());
        assertEquals("行员负责人(500101)", byEmpNo.get(0).displayName());
        assertEquals(byEmpNo, service.searchTechnologyOwners("staff-owner", 20));
        assertEquals(byEmpNo, service.searchTechnologyOwners("行员", 20));
        assertEquals(1, service.searchTechnologyOwners("", 1).size());
        assertTrue(service.searchTechnologyOwners("停用", 20).isEmpty());
        assertTrue(service.searchTechnologyOwners("外部", 20).isEmpty());
    }

    @Test
    void batchedTechnologyOwnerIdentityLookupRetainsInactiveCollisionCandidates() {
        jdbc.batchUpdate("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                List.of(new Object[]{"101", "停用碰撞账号", "90101", 0},
                        new Object[]{"external-user", "外部人员", null, 1}));
        var users = new SysUserDao(jdbc).findByUsernamesOrEmpNos(List.of(" 101 ", "101", "external-user", " "));
        assertEquals(Set.of("leader-a", "101", "external-user"), users.stream().map(user -> user.getUsername()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(users.stream().anyMatch(user -> Integer.valueOf(0).equals(user.getStatus())));
        assertTrue(new SysUserDao(jdbc).findByUsernamesOrEmpNos(List.of()).isEmpty());
    }

    @Test
    void existingLegacyTechnologyOwnerCanRemainUnchangedButCannotBeNewlySelected() {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), operator);
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                "legacy-owner", "旧负责人", null, 0);
        jdbc.update("UPDATE dii_replay_db_compare_registration SET group_owner_emp_no=?,group_owner_name=? WHERE id=?",
                "legacy-owner", "旧负责人", created.id());
        var retained = service.update(created.id(), save("acct_master", "公共组", "legacy-owner", List.of("acct_no"), created.version()), operator);
        assertEquals("legacy-owner", retained.groupOwnerEmpNo());
        assertEquals("旧负责人", retained.groupOwnerName());

        var replaced = service.update(retained.id(), save("acct_master", "公共组", "leader-b", List.of("acct_no"), retained.version()), operator);
        assertEquals("102", replaced.groupOwnerEmpNo());
        jdbc.update("UPDATE ccbs_ai_sys_user SET status=1 WHERE username='legacy-owner'");
        assertThrows(IllegalArgumentException.class, () -> service.update(replaced.id(),
                save("acct_master", "公共组", "legacy-owner", List.of("acct_no"), replaced.version()), operator));
        assertEquals("102", dao.findByIdIncludingDeleted(replaced.id()).groupOwnerEmpNo());
    }

    @Test
    void reregisterRejectsLegacyOwnerWithoutEmployeeNumber() {
        var operator = new ReplayIssueOperator("creator", "创建人");
        var created = service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null), operator);
        var deleted = service.delete(created.id(), new ReplayDbCompareDeleteRequest(created.version(), "删除"), operator);
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                "legacy-owner", "旧负责人", " ", 1);
        assertThrows(IllegalArgumentException.class, () -> service.reregister(deleted.id(),
                new ReplayDbCompareReregisterRequest(deleted.version(), "存款组", "legacy-owner", List.of("acct_no"), "重新登记"), operator));

        assertTrue(dao.findByIdIncludingDeleted(deleted.id()).deleted());
    }

    @Test
    void noOpSaveDoesNotChangeVersionReviserOrAudit() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        assertEquals("creator", created.reviserUsername());

        ReplayDbCompareRegistration unchanged = service.update(
                created.id(),
                save("ACCT_MASTER", " 存款组 ", "101", List.of("ACCT_NO"), created.version()),
                new ReplayIssueOperator("editor", "编辑人"));

        assertEquals(created.version(), unchanged.version());
        assertEquals("创建人", unchanged.reviserName());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void updateRejectsEveryMissingCurrentPrimaryKeyWithoutWriting() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET comparison_key_json=NULL WHERE id=?", created.id()); // Legacy registration follows current physical primary.
        List<ReplayBaseColumnOption> selected = List.of(
                new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                new ReplayBaseColumnOption("c", "主键C", 3, true, 3),
                new ReplayBaseColumnOption("d", "普通字段D", 4, false, null));
        List<ReplayBaseColumnOption> currentPrimaryKeys = List.of(
                new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                new ReplayBaseColumnOption("b", "主键B", 2, true, 2),
                new ReplayBaseColumnOption("c", "主键C", 3, true, 3),
                new ReplayBaseColumnOption("f", "主键F", 6, true, 4));
        when(metadataService.requireTableWithColumns("acct_master", List.of("a", "c", "d")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "acct_master", "母库账户主表",
                        selected, currentPrimaryKeys));

        ReplayBasePrimaryKeysRequiredException error = assertThrows(
                ReplayBasePrimaryKeysRequiredException.class,
                () -> service.update(created.id(),
                        save("acct_master", "存款组", "101", List.of("a", "c", "d"), created.version()),
                        new ReplayIssueOperator("editor", "编辑人")));

        assertEquals("acct_master", error.tableName());
        assertEquals(List.of("b", "f"), error.missingPrimaryKeyNames());
        ReplayDbCompareRegistration unchanged = dao.findByIdIncludingDeleted(created.id());
        assertEquals(created.version(), unchanged.version());
        assertEquals(List.of("acct_no"), unchanged.fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void createRejectsTableWithoutPrimaryKeyWithoutWriting() {
        List<ReplayBaseColumnOption> columns = List.of(
                new ReplayBaseColumnOption("customer_no", "客户号", 1, false, null),
                new ReplayBaseColumnOption("status", "状态", 2, false, null));
        when(metadataService.requireTableWithColumns(
                "no_primary_key", List.of("customer_no", "status")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "no_primary_key", "无主键表", columns, List.of()));

        ReplayBasePrimaryKeyMissingException error = assertThrows(
                ReplayBasePrimaryKeyMissingException.class,
                () -> service.create(
                        save("no_primary_key", "存款组", "101",
                                List.of("customer_no", "status"), null),
                        new ReplayIssueOperator("creator", "创建人")));

        assertEquals("no_primary_key", error.tableName());
        assertEquals("该表没有主键或可用唯一索引，请联系 DBA 创建比对键索引", error.getMessage());
        assertEquals(0, dao.search(ReplayDbCompareQuery.empty(0, 50)).total());
        assertEquals(0, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void updateRemovingAllFieldsRejectsTableWithoutPrimaryKeyWithoutWriting() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        List<ReplayBaseColumnOption> columns = List.of(
                new ReplayBaseColumnOption("acct_no", "账号", 1, false, null));
        doReturn(new ReplayBaseValidatedTable(
                "base_schema", "acct_master", "母库账户主表", columns, List.of()))
                .when(metadataService).requireTableWithColumns("acct_master", List.of());

        ReplayBasePrimaryKeyMissingException error = assertThrows(
                ReplayBasePrimaryKeyMissingException.class,
                () -> service.update(
                        created.id(),
                        new ReplayDbCompareSaveRequest(
                                "acct_master", "存款组", "101", List.of(), created.version(), true),
                        new ReplayIssueOperator("editor", "编辑人")));

        assertEquals("acct_master", error.tableName());
        assertEquals("该表没有主键或可用唯一索引，请联系 DBA 创建比对键索引", error.getMessage());
        ReplayDbCompareRegistration unchanged = dao.findByIdIncludingDeleted(created.id());
        assertFalse(unchanged.deleted());
        assertEquals(created.version(), unchanged.version());
        assertEquals(List.of("acct_no"), unchanged.fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void independentDeleteRemainsAvailableWhenTableHasNoPrimaryKey() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        ReplayDbCompareRegistration deleted = service.delete(
                created.id(), new ReplayDbCompareDeleteRequest(created.version(), "删除登记"),
                new ReplayIssueOperator("editor", "编辑人"));

        assertTrue(deleted.deleted());
        assertTrue(deleted.fields().isEmpty());
        verify(metadataService, never()).requireTableWithColumns("acct_master", List.of());
    }

    @Test
    void deleteAndReregisterReusePermanentIdWithoutRestoringOldFields() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no", "customer_no"), null),
                new ReplayIssueOperator("creator", "创建人"));

        service.delete(created.id(), new ReplayDbCompareDeleteRequest(created.version(), "停止比对"),
                new ReplayIssueOperator("editor", "编辑人"));
        ReplayDbCompareRegistration deleted = dao.findByIdIncludingDeleted(created.id());
        assertTrue(deleted.deleted());
        assertTrue(deleted.fields().isEmpty());
        assertEquals("editor", deleted.reviserUsername());

        ReplayDbCompareRegistration restored = service.reregister(
                created.id(),
                new ReplayDbCompareReregisterRequest(
                        deleted.version(), "平台组", "102", List.of("status"), "重新启用", null, null, null, null, "PRIMARY"),
                new ReplayIssueOperator("other", "其他人"));

        assertEquals(created.id(), restored.id());
        assertFalse(restored.deleted());
        assertEquals(List.of("status"), restored.fields().stream().map(field -> field.columnName()).toList());
        assertEquals("other", restored.reviserUsername());
        assertEquals("其他人", restored.reviserName());
        assertEquals(3, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void cleanupDeletionAuditRemainsQueryableAfterSameTableIsReregistered() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no", "customer_no"), null),
                new ReplayIssueOperator("creator", "创建人"));

        service.delete(created.id(),
                new ReplayDbCompareDeleteRequest(created.version(), "母库表已删除，清理登记"),
                new ReplayIssueOperator("editor", "编辑人"));
        long deleteEventId = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                .filter(event -> event.operation() == ReplayDbCompareAuditOperation.DELETE)
                .findFirst()
                .orElseThrow()
                .id();

        ReplayDbCompareRegistration deleted = dao.findByIdIncludingDeleted(created.id());
        service.reregister(created.id(),
                new ReplayDbCompareReregisterRequest(
                        deleted.version(), "存款组", "101", List.of("status"), "重新登记", null, null, null, null, "PRIMARY"),
                new ReplayIssueOperator("other", "其他人"));

        assertEquals("母库表已删除，清理登记",
                dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).items().stream()
                        .filter(event -> event.id() == deleteEventId)
                        .findFirst()
                        .orElseThrow()
                        .reason());
        assertEquals(List.of("comparisonFields.acct_no", "comparisonFields.customer_no", "deleted"),
                dao.findAuditDetails(deleteEventId).stream()
                        .map(detail -> detail.fieldCode())
                        .sorted()
                        .toList());
    }

    @Test
    void updateWritesNothingWhenBaseTableDisappearsBeforeSave() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.requireTableWithColumns(anyString(), any(Collection.class)))
                .thenThrow(new ReplayBaseTableNotFoundException("acct_master"));

        assertThrows(ReplayBaseTableNotFoundException.class, () -> service.update(
                created.id(),
                save("acct_master", "公共组", "102", List.of("customer_no"), created.version()),
                new ReplayIssueOperator("editor", "编辑人")));

        ReplayDbCompareRegistration unchanged = dao.findByIdIncludingDeleted(created.id());
        assertEquals(created.version(), unchanged.version());
        assertEquals("存款组", unchanged.domainName());
        assertEquals(List.of("acct_no"), unchanged.fields().stream()
                .map(ReplayDbCompareField::columnName)
                .toList());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void rejectsBlankOrUnknownOperatorAndStaleVersionWithoutWriting() {
        assertThrows(IllegalStateException.class, () -> service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator(" ", "匿名")));
        assertNull(dao.findBySchemaAndTable("base_schema", "acct_master"));

        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        assertThrows(ReplayDatabaseComparisonVersionConflictException.class, () -> service.update(
                created.id(), save("acct_master", "公共组", "101", List.of("acct_no"), 99L),
                new ReplayIssueOperator("editor", "编辑人")));
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void auditDetailFailureRollsBackRegistrationFieldsAndEvent() {
        ReplayDatabaseComparisonDao failingDao = spy(new ReplayDatabaseComparisonDao(jdbc));
        doThrow(new IllegalStateException("detail insert failed"))
                .when(failingDao).insertAuditDetails(any(Long.class), any(List.class), any());
        ReplayDatabaseComparisonService failingService = new ReplayDatabaseComparisonService(
                metadataService, failingDao, versionDao, new SysUserDao(jdbc),
                new ReplayDatabaseComparisonAuditDiff(), jdbc, CLOCK);

        assertThrows(IllegalStateException.class, () -> failingService.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人")));

        assertNull(dao.findBySchemaAndTable("base_schema", "acct_master"));
        assertEquals(0, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void generationInProgressDoesNotBlockPublicRegistrationWrites() {
        ReplayDbCompareRegistration active = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        ReplayDbCompareRegistration removed = service.create(
                save("loan_master", "贷款组", "101", List.of("loan_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        removed = service.delete(removed.id(),
                new ReplayDbCompareDeleteRequest(removed.version(), "清理"),
                new ReplayIssueOperator("creator", "创建人"));
        assertDoesNotThrow(() -> service.create(
                save("customer_master", "公共组", "101", List.of("customer_no"), null),
                new ReplayIssueOperator("editor", "编辑人")));
        ReplayDbCompareRegistration updated = assertDoesNotThrow(() -> service.update(active.id(),
                save("acct_master", "公共组", "101", List.of("acct_no"), active.version()),
                new ReplayIssueOperator("editor", "编辑人")));
        assertDoesNotThrow(() -> service.delete(updated.id(),
                new ReplayDbCompareDeleteRequest(updated.version(), "删除"),
                new ReplayIssueOperator("editor", "编辑人")));
        ReplayDbCompareRegistration deleted = removed;
        assertDoesNotThrow(() -> service.reregister(deleted.id(),
                new ReplayDbCompareReregisterRequest(
                        deleted.version(), "贷款组", "101", List.of("loan_no"), "重新登记"),
                new ReplayIssueOperator("editor", "编辑人")));
        when(metadataService.inspectTables(any())).thenReturn(Map.of());
        assertDoesNotThrow(() -> {
            service.synchronizePrimaryKeys();
        });
    }

    @Test
    void explicitlyRemovingAllFieldsDeletesWhenBaseTableStillHasPrimaryKey() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        ReplayBaseColumnOption primaryKey =
                new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1);
        doReturn(new ReplayBaseValidatedTable(
                "base_schema", "acct_master", "母库账户主表",
                List.of(primaryKey), List.of(primaryKey)))
                .when(metadataService).requireTableWithColumns("acct_master", List.of());

        ReplayDbCompareRegistration deleted = service.update(
                created.id(),
                new ReplayDbCompareSaveRequest(
                        "acct_master", "存款组", "101", List.of(), created.version(), true),
                new ReplayIssueOperator("editor", "编辑人"));

        assertTrue(deleted.deleted());
        assertTrue(deleted.fields().isEmpty());
        assertEquals(2, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void searchMarksMissingFieldsAndTablesUsingOneBatchLookup() {
        service.create(save("acct_master", "存款组", "101", List.of("acct_no", "customer_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        service.create(save("valid_table", "公共组", "101", List.of("status"), null),
                new ReplayIssueOperator("creator", "创建人"));
        service.create(save("removed_table", "贷款组", "101", List.of("legacy_id"), null),
                new ReplayIssueOperator("creator", "创建人"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET comparison_key_json=NULL"); // Legacy metadata status contract.
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", "账户主表",
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true))),
                "valid_table", new ReplayBaseMetadataSnapshot(true, "valid_table", "有效表",
                        List.of(new ReplayBaseColumnOption("status", "状态", 1, false))),
                "removed_table", new ReplayBaseMetadataSnapshot(false, "removed_table", null, List.of())));

        ReplayDbCompareListPage page = service.search(ReplayDbCompareQuery.empty(0, 50));

        assertEquals(ReplayDbCompareMetadataStatus.MISSING_FIELDS,
                item(page, "acct_master").metadataValidation().status());
        assertEquals(List.of("customer_no"),
                item(page, "acct_master").metadataValidation().missingFieldNames());
        assertEquals(List.of("acct_no"), item(page, "acct_master").primaryKeyNames());
        assertEquals(ReplayDbCompareMetadataStatus.VALID,
                item(page, "valid_table").metadataValidation().status());
        assertEquals(ReplayDbCompareMetadataStatus.TABLE_MISSING,
                item(page, "removed_table").metadataValidation().status());
        verify(metadataService, times(1)).inspectTables(any(Collection.class));
        verify(metadataService, never()).inspectTable(anyString());
    }

    @Test
    void searchKeepsRowsAndMarksUnavailableWhenBaseCannotBeReached() {
        service.create(save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTables(any(Collection.class)))
                .thenThrow(new ReplayBaseDatabaseUnavailableException("BASE 母库未配置或暂不可用"));

        ReplayDbCompareListPage page = service.search(ReplayDbCompareQuery.empty(0, 50));

        assertEquals(1, page.items().size());
        assertEquals(ReplayDbCompareMetadataStatus.UNAVAILABLE,
                page.items().get(0).metadataValidation().status());
    }

    @Test
    void missingFieldStatusFiltersBeforePaginationWithAccurateTotal() {
        for (String tableName : List.of("drift_a", "drift_b", "drift_c", "valid_a", "valid_b")) {
            service.create(save(tableName, "存款组", "101", List.of("acct_no"), null),
                    new ReplayIssueOperator("creator", "创建人"));
        }
        when(metadataService.inspectTables(any(Collection.class))).thenAnswer(invocation -> {
            Collection<String> tableNames = invocation.getArgument(0);
            return tableNames.stream().collect(java.util.stream.Collectors.toMap(
                    name -> name,
                    name -> new ReplayBaseMetadataSnapshot(true, name, null,
                            name.startsWith("drift_")
                                    ? List.of()
                                    : List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true))),
                    (left, right) -> left,
                    java.util.LinkedHashMap::new));
        });

        ReplayDbCompareQuery firstQuery = new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null,
                0, 2, List.of(ReplayDbCompareMetadataStatus.MISSING_FIELDS));
        ReplayDbCompareQuery secondQuery = new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null,
                1, 2, List.of(ReplayDbCompareMetadataStatus.MISSING_FIELDS));

        ReplayDbCompareListPage first = service.search(firstQuery);
        ReplayDbCompareListPage second = service.search(secondQuery);

        assertEquals(3, first.total());
        assertEquals(5, first.globalTableCount());
        assertEquals(5, first.globalFieldCount());
        assertEquals(List.of("drift_a", "drift_b"), first.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(3, second.total());
        assertEquals(5, second.globalTableCount());
        assertEquals(5, second.globalFieldCount());
        assertEquals(List.of("drift_c"), second.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        verify(dao, never()).search(firstQuery);
        verify(dao, never()).search(secondQuery);
    }

    @Test
    void missingTableStatusSupportsStandaloneAndCombinedFiltering() {
        for (String tableName : List.of("drift_a", "removed_a", "valid_a")) {
            service.create(save(tableName, "存款组", "101", List.of("acct_no"), null),
                    new ReplayIssueOperator("creator", "创建人"));
        }
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "drift_a", new ReplayBaseMetadataSnapshot(true, "drift_a", null, List.of()),
                "removed_a", new ReplayBaseMetadataSnapshot(false, "removed_a", null, List.of()),
                "valid_a", new ReplayBaseMetadataSnapshot(true, "valid_a", null,
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true)))));

        ReplayDbCompareListPage missingTables = service.search(new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(ReplayDbCompareMetadataStatus.TABLE_MISSING)));
        ReplayDbCompareListPage combined = service.search(new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(
                        ReplayDbCompareMetadataStatus.MISSING_FIELDS,
                        ReplayDbCompareMetadataStatus.TABLE_MISSING)));

        assertEquals(List.of("removed_a"), missingTables.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(List.of("drift_a", "removed_a"), combined.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(2, combined.total());
    }

    @Test
    void sampleFiltersSurviveMetadataStatusOrTableSelectionAndSyntheticHeaderCounts() throws Exception {
        for (String tableName : List.of("drift_a", "drift_b", "valid_a")) {
            var created = service.create(save(tableName, "存款组", "101", List.of("acct_no"), null),
                    new ReplayIssueOperator("creator", "创建人"));
            jdbc.update("UPDATE dii_replay_db_compare_registration SET sample_limit=? WHERE id=?",
                    "drift_b".equals(tableName) ? 0 : 100, created.id());
        }
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "drift_a", new ReplayBaseMetadataSnapshot(true, "drift_a", null, List.of()),
                "drift_b", new ReplayBaseMetadataSnapshot(true, "drift_b", null, List.of()),
                "valid_a", new ReplayBaseMetadataSnapshot(true, "valid_a", null,
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true)))));
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var result = service.search(json.readValue(
                "{\"sampleLimits\":[100],\"metadataStatuses\":[\"MISSING_FIELDS\"],\"tableNames\":[\"valid_a\"],\"size\":20}", ReplayDbCompareQuery.class));
        assertEquals(List.of("drift_a", "valid_a"), result.items().stream().map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(2, result.total());
        var candidates = service.headerFilterOptions(json.readValue(
                "{\"targetColumn\":\"tableName\",\"keyword\":\"比对字段母库中不存在\",\"sampleLimits\":[100]}", ReplayDbCompareHeaderFilterRequest.class));
        assertEquals(1, candidates.options().size());
        assertEquals(1, candidates.options().get(0).count());
        assertEquals(ReplayDbCompareMetadataStatus.MISSING_FIELDS, candidates.options().get(0).metadataStatus());
    }

    @Test
    void tableNamesAndMetadataStatusesUseOrWithinTheSameColumn() {
        for (String tableName : List.of("drift_a", "removed_a", "valid_a")) {
            service.create(save(tableName, "存款组", "101", List.of("acct_no"), null),
                    new ReplayIssueOperator("creator", "创建人"));
        }
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "drift_a", new ReplayBaseMetadataSnapshot(true, "drift_a", null, List.of()),
                "removed_a", new ReplayBaseMetadataSnapshot(false, "removed_a", null, List.of()),
                "valid_a", new ReplayBaseMetadataSnapshot(true, "valid_a", null,
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true)))));

        ReplayDbCompareListPage result = service.search(new ReplayDbCompareQuery(
                null, null, List.of(), List.of(), List.of(), null, null,
                0, 20, List.of(ReplayDbCompareMetadataStatus.MISSING_FIELDS),
                List.of("valid_a"), List.of(), List.of()));

        assertEquals(List.of("drift_a", "valid_a"), result.items().stream()
                .map(ReplayDbCompareListItem::tableName).toList());
        assertEquals(2, result.total());
    }

    @Test
    void primaryKeyChangesAreNotExposedAsMetadataStatusOrHeaderOption() {
        service.create(save("drift_key", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        service.create(save("valid_key", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET comparison_key_json=NULL"); // Legacy metadata status contract.
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "drift_key", new ReplayBaseMetadataSnapshot(true, "drift_key", null, List.of(
                        new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1),
                        new ReplayBaseColumnOption("f", "新增联合主键", 6, true, 2))),
                "valid_key", new ReplayBaseMetadataSnapshot(true, "valid_key", null, List.of(
                        new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1)))));

        ReplayDbCompareListPage normal = service.search(ReplayDbCompareQuery.empty(0, 20));
        var validation = item(normal, "drift_key").metadataValidation();
        assertEquals(ReplayDbCompareMetadataStatus.VALID, validation.status());
        assertFalse(validation.primaryKeyChanged());
        assertTrue(validation.missingPrimaryKeyNames().isEmpty());
        assertTrue(validation.formerPrimaryKeyNames().isEmpty());

        var options = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "tableName", "主键", 20, null, null,
                List.of(), List.of(), List.of(), null, null));
        assertTrue(options.options().stream()
                .noneMatch(option -> "母库主键已变更".equals(option.value())));
    }

    @Test
    void limitedComparisonExposesOrderedPrimaryKeyDriftAndHeaderFilter() {
        List<ReplayBaseColumnOption> originalColumns = List.of(
                new ReplayBaseColumnOption("acct_no", "账号", 1, true, 1),
                new ReplayBaseColumnOption("tenant_id", "租户", 2, true, 2));
        when(metadataService.requireTableWithColumns(
                "limited_key", List.of("acct_no", "tenant_id")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "limited_key", "限量表",
                        originalColumns, originalColumns));
        service.create(new ReplayDbCompareSaveRequest(
                        "limited_key", "存款组", "101", List.of("acct_no", "tenant_id"),
                        null, false, null, 1000L),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "limited_key", new ReplayBaseMetadataSnapshot(true, "limited_key", null, List.of(
                        new ReplayBaseColumnOption("acct_no", "账号", 1, true, 2),
                        new ReplayBaseColumnOption("tenant_id", "租户", 2, true, 1)))));

        ReplayDbCompareListPage page = service.search(ReplayDbCompareQuery.empty(0, 20));
        var validation = item(page, "limited_key").metadataValidation();

        assertTrue(validation.orderingPrimaryKeyChanged());
        assertEquals(List.of("acct_no", "tenant_id"), validation.savedOrderingPrimaryKeyNames());
        assertEquals(List.of("tenant_id", "acct_no"), validation.currentOrderingPrimaryKeyNames());

        var options = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "tableName", "排序主键", 20, null, null,
                List.of(), List.of(), List.of(), null, null));
        assertEquals(1, options.options().size());
        assertEquals("排序主键已变更", options.options().get(0).value());
        assertEquals(ReplayDbCompareMetadataStatus.ORDERING_PRIMARY_KEY_CHANGED,
                options.options().get(0).metadataStatus());
    }

    @Test
    void primaryKeySyncSilentlyInitializesLegacyLimitedSnapshot() {
        ReplayDbCompareRegistration created = service.create(new ReplayDbCompareSaveRequest(
                        "legacy_limited", "存款组", "101", List.of("acct_no"),
                        null, false, null, 1000L),
                new ReplayIssueOperator("creator", "创建人"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET order_by_primary_keys_json=NULL WHERE id=?",
                created.id());
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "legacy_limited", metadata("legacy_limited", List.of("acct_no"), List.of("acct_no"))));

        service.synchronizePrimaryKeys();

        ReplayDbCompareRegistration initialized = dao.findByIdIncludingDeleted(created.id());
        assertEquals(List.of("acct_no"), initialized.orderingPrimaryKeyNames());
        assertEquals(created.version(), initialized.version());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 20)).total());
    }

    @Test
    void detailReportsDeletedFieldWithoutExposingPrimaryKeyDrift() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTable("acct_master")).thenReturn(new ReplayBaseMetadataSnapshot(
                true, "acct_master", "账户主表", List.of()));

        var changed = service.detail(created.id()).metadataValidation();
        assertEquals(ReplayDbCompareMetadataStatus.MISSING_FIELDS, changed.status());
        assertEquals(List.of("acct_no"), changed.missingFieldNames());
        assertFalse(changed.primaryKeyChanged());
        assertTrue(changed.missingPrimaryKeyNames().isEmpty());
        assertTrue(changed.formerPrimaryKeyNames().isEmpty());

        when(metadataService.inspectTable("acct_master")).thenThrow(
                new ReplayBaseDatabaseUnavailableException("BASE 母库未配置或暂不可用"));
        var unavailable = service.detail(created.id()).metadataValidation();
        assertFalse(unavailable.primaryKeyChanged());
        assertTrue(unavailable.missingPrimaryKeyNames().isEmpty());
        assertTrue(unavailable.formerPrimaryKeyNames().isEmpty());
    }

    @Test
    void existingFormerCompositeKeyBecomesNormalWithoutActionableDrift() {
        List<ReplayBaseColumnOption> savedColumns = List.of(
                new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                new ReplayBaseColumnOption("b", "主键B", 2, true, 2),
                new ReplayBaseColumnOption("c", "普通字段C", 3, false, null),
                new ReplayBaseColumnOption("d", "普通字段D", 4, false, null));
        when(metadataService.requireTableWithColumns(
                "acct_master", List.of("a", "b", "c", "d")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "acct_master", "母库账户主表", savedColumns,
                        savedColumns.stream().filter(ReplayBaseColumnOption::primaryKey).toList()));
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("a", "b", "c", "d"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTable("acct_master")).thenReturn(new ReplayBaseMetadataSnapshot(
                true, "acct_master", "母库账户主表", List.of(
                        new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                        new ReplayBaseColumnOption("b", "主键B", 2, false, null),
                        new ReplayBaseColumnOption("c", "普通字段C", 3, false, null),
                        new ReplayBaseColumnOption("d", "普通字段D", 4, false, null))));

        ReplayDbCompareRegistration detail = service.detail(created.id());

        assertFalse(detail.metadataValidation().primaryKeyChanged());
        assertTrue(detail.metadataValidation().missingPrimaryKeyNames().isEmpty());
        assertTrue(detail.metadataValidation().formerPrimaryKeyNames().isEmpty());
        assertEquals(List.of("a", "b", "c", "d"), detail.fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertTrue(detail.fields().get(0).primaryKey());
        assertFalse(detail.fields().get(1).primaryKey());
        assertEquals(created.version(), detail.version());
        assertEquals(1, dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50)).total());
    }

    @Test
    void existingSelectedFieldPromotedToPrimaryDoesNotRequireSave() {
        List<ReplayBaseColumnOption> savedColumns = List.of(
                new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                new ReplayBaseColumnOption("f", "普通字段F", 2, false, null));
        when(metadataService.requireTableWithColumns("acct_master", List.of("a", "f")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "acct_master", "母库账户主表", savedColumns,
                        List.of(savedColumns.get(0))));
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("a", "f"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTable("acct_master")).thenReturn(new ReplayBaseMetadataSnapshot(
                true, "acct_master", "母库账户主表", List.of(
                        new ReplayBaseColumnOption("a", "主键A", 1, true, 1),
                        new ReplayBaseColumnOption("f", "新主键F", 2, true, 2))));

        ReplayDbCompareRegistration detail = service.detail(created.id());

        assertFalse(detail.metadataValidation().primaryKeyChanged());
        assertTrue(detail.metadataValidation().missingPrimaryKeyNames().isEmpty());
        assertEquals(List.of("a", "f"), detail.fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertTrue(detail.fields().get(1).primaryKey());
    }

    @Test
    void synchronizePrimaryKeysAddsOnlyMissingKeysWithoutDuplicates() {
        ReplayDbCompareRegistration missing = createWithMetadata(
                "missing_key", List.of("a", "c", "d"), List.of("a"));
        ReplayDbCompareRegistration existing = createWithMetadata(
                "existing_key", List.of("a", "c", "b", "d"), List.of("a"));
        ReplayDbCompareRegistration unchanged = createWithMetadata(
                "unchanged_key", List.of("a", "c"), List.of("a"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET comparison_key_json=NULL"); // Legacy sync compatibility.
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "missing_key", metadata("missing_key", List.of("a", "b"), List.of("a", "b", "c", "d")),
                "existing_key", metadata("existing_key", List.of("a", "b"), List.of("a", "b", "c", "d")),
                "unchanged_key", metadata("unchanged_key", List.of("a"), List.of("a", "c"))));

        ReplayDbComparePrimaryKeySyncResult result = service.synchronizePrimaryKeys();

        assertEquals(3, result.scannedCount());
        assertEquals(1, result.updatedCount());
        assertEquals(1, result.addedFieldCount());
        assertEquals(0, result.conflictCount());
        ReplayDbCompareRegistration synchronizedRegistration =
                dao.findByIdIncludingDeleted(missing.id());
        assertEquals(List.of("a", "b", "c", "d"), synchronizedRegistration.fields().stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals(missing.version() + 1, synchronizedRegistration.version());
        assertEquals("creator", synchronizedRegistration.reviserUsername());
        assertEquals("SYSTEM", synchronizedRegistration.updatedBy());
        assertEquals(List.of("a", "c", "b", "d"), dao.findFields(existing.id()).stream()
                .map(ReplayDbCompareField::columnName).toList());
        assertEquals(existing.version(), dao.findByIdIncludingDeleted(existing.id()).version());
        assertEquals(unchanged.version(), dao.findByIdIncludingDeleted(unchanged.id()).version());
        ReplayDbCompareAuditPage audits = dao.searchAuditEvents(ReplayDbCompareAuditQuery.empty(0, 50));
        assertEquals(4, audits.total());
        assertEquals("系统", audits.items().get(0).operatorName());
    }

    @Test
    void normalSearchKeepsDatabasePaginationPath() {
        ReplayDbCompareQuery query = ReplayDbCompareQuery.empty(0, 20);

        service.search(query);

        verify(dao).search(query);
        verify(dao, never()).findMetadataCandidates(any());
    }

    @Test
    void tableHeaderOptionsIncludeSyntheticMissingFieldStatusWithAccurateCount() {
        service.create(save("drift_a", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        service.create(save("valid_a", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "drift_a", new ReplayBaseMetadataSnapshot(true, "drift_a", null, List.of()),
                "valid_a", new ReplayBaseMetadataSnapshot(true, "valid_a", null,
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true)))));

        var result = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "tableName", "母库中不", 20, null, null,
                List.of(), List.of(), List.of(), null, null));

        assertEquals(1, result.options().size());
        assertEquals("比对字段母库中不存在", result.options().get(0).value());
        assertEquals(ReplayDbCompareMetadataStatus.MISSING_FIELDS,
                result.options().get(0).metadataStatus());
        assertEquals(1, result.options().get(0).count());
    }

    @Test
    void tableHeaderOptionsIncludeIndependentMissingConditionFieldStatus() {
        List<ReplayBaseColumnOption> selected = List.of(
                new ReplayBaseColumnOption("acct_no", "账号", "character varying", 1, true, 1));
        List<ReplayBaseColumnOption> originalColumns = List.of(
                selected.get(0),
                new ReplayBaseColumnOption("legacy_status", "历史状态", "character varying", 2, false, null));
        when(metadataService.requireTableWithColumns("condition_missing", List.of("acct_no")))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", "condition_missing", "条件缺失表",
                        selected, selected, originalColumns));
        ReplayDbCompareConditionTree condition = new ReplayDbCompareConditionTree(
                ReplayDbCompareConditionConnector.AND,
                List.of(new ReplayDbCompareConditionGroup(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareCondition(
                                "legacy_status", ReplayDbCompareConditionOperator.EQ, List.of("1"))))));
        service.create(new ReplayDbCompareSaveRequest(
                        "condition_missing", "存款组", "101", List.of("acct_no"),
                        null, false, condition, null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "condition_missing", new ReplayBaseMetadataSnapshot(
                        true, "condition_missing", null, selected)));

        var result = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "tableName", "条件字段", 20, null, null,
                List.of(), List.of(), List.of(), null, null));

        assertEquals(1, result.options().size());
        assertEquals("条件字段母库中不存在", result.options().get(0).value());
        assertEquals("MISSING_CONDITION_FIELDS", result.options().get(0).metadataStatus().name());
        assertEquals(1, result.options().get(0).count());
    }

    @Test
    void tableHeaderOptionsIncludeSyntheticMissingTableStatus() {
        service.create(save("removed_a", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        service.create(save("valid_a", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of(
                "removed_a", new ReplayBaseMetadataSnapshot(false, "removed_a", null, List.of()),
                "valid_a", new ReplayBaseMetadataSnapshot(true, "valid_a", null,
                        List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true)))));

        var result = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "tableName", "已删除", 20, null, null,
                List.of(), List.of(), List.of(), null, null));

        assertEquals(1, result.options().size());
        assertEquals("母库表已删除", result.options().get(0).value());
        assertEquals(ReplayDbCompareMetadataStatus.TABLE_MISSING,
                result.options().get(0).metadataStatus());
        assertEquals(1, result.options().get(0).count());
    }

    @Test
    void tableHeaderMetadataCandidatesPreserveSelectedQueryConditions() {
        when(metadataService.inspectTables(any(Collection.class))).thenReturn(Map.of());
        var request = new ReplayDbCompareHeaderFilterRequest(
                "tableName", "母库", 20, null, null,
                List.of("存款组"), List.of("creator"), List.of("101"), null, null,
                List.of("acct_master"), List.of("acct_no"), List.of(),
                List.of("__FULL_TABLE__"));

        service.headerFilterOptions(request);

        var queryCaptor = forClass(ReplayDbCompareQuery.class);
        verify(dao).findMetadataCandidates(queryCaptor.capture());
        ReplayDbCompareQuery query = queryCaptor.getValue();
        assertEquals(List.of("acct_master"), query.tableNames());
        assertEquals(List.of("acct_no"), query.fieldNames());
        assertEquals(List.of("__FULL_TABLE__"), query.whereConditionValues());
    }

    @Test
    void queryConditionHeaderOptionsUseReadableLabelsAndLabelKeywordSearch() {
        ReplayDbCompareRegistration fullTable = service.create(
                save("acct_full", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        ReplayDbCompareRegistration scoped = service.create(
                save("acct_scoped", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        String conditionKey = new ReplayDatabaseComparisonConditionCodec().encode(
                new ReplayDbCompareConditionTree(
                        ReplayDbCompareConditionConnector.AND,
                        List.of(new ReplayDbCompareConditionGroup(
                                ReplayDbCompareConditionConnector.AND,
                                List.of(new ReplayDbCompareCondition(
                                        "status_cd", ReplayDbCompareConditionOperator.EQ, List.of("1")))))));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET where_condition_json=? WHERE id=?",
                conditionKey, scoped.id());

        var configured = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "whereCondition", "status_cd", 20, null, null,
                List.of(), List.of(), List.of(), null, null));
        assertEquals(1, configured.options().size());
        assertEquals(conditionKey, configured.options().get(0).value());
        assertEquals("where status_cd = '1'", configured.options().get(0).label());

        ReplayDbCompareRegistration limited = service.create(
                save("acct_limited", "存款组", "101", List.of("acct_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        jdbc.update("UPDATE dii_replay_db_compare_registration SET compare_limit=1000 WHERE id=?",
                limited.id());
        var limitedOptions = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "whereCondition", "order by acct_no", 20, null, null,
                List.of(), List.of(), List.of(), null, null));
        assertEquals(1, limitedOptions.options().size());
        ReplayDbCompareScopeFilterValue scope = ReplayDbCompareScopeFilterValue.decode(
                limitedOptions.options().get(0).value());
        assertEquals("acct_limited", scope.tableName());
        assertEquals("order by acct_no\nlimit 1000", limitedOptions.options().get(0).label());

        var allRows = service.headerFilterOptions(new ReplayDbCompareHeaderFilterRequest(
                "whereCondition", "全表", 20, null, null,
                List.of(), List.of(), List.of(), null, null));
        assertEquals(1, allRows.options().size());
        assertEquals("__FULL_TABLE__", allRows.options().get(0).value());
        assertEquals("全表", allRows.options().get(0).label());
        assertEquals(fullTable.id(), dao.findByIdIncludingDeleted(fullTable.id()).id());
    }

    @Test
    void detailPreservesSnapshotAcrossMissingFieldsMissingTableAndUnavailableStates() {
        ReplayDbCompareRegistration created = service.create(
                save("acct_master", "存款组", "101", List.of("acct_no", "customer_no"), null),
                new ReplayIssueOperator("creator", "创建人"));
        when(metadataService.inspectTable("acct_master")).thenReturn(new ReplayBaseMetadataSnapshot(
                true, "acct_master", "母库账户主表",
                List.of(new ReplayBaseColumnOption("acct_no", "账号", 1, true))));

        ReplayDbCompareRegistration missingFields = service.detail(created.id());
        assertEquals(ReplayDbCompareMetadataStatus.MISSING_FIELDS,
                missingFields.metadataValidation().status());
        assertEquals(List.of(true, false),
                missingFields.fields().stream().map(ReplayDbCompareField::existsInBase).toList());

        when(metadataService.inspectTable("acct_master")).thenReturn(
                new ReplayBaseMetadataSnapshot(false, "acct_master", null, List.of()));
        ReplayDbCompareRegistration missingTable = service.detail(created.id());
        assertEquals(ReplayDbCompareMetadataStatus.TABLE_MISSING,
                missingTable.metadataValidation().status());
        assertTrue(missingTable.fields().stream()
                .allMatch(field -> Boolean.FALSE.equals(field.existsInBase())));

        when(metadataService.inspectTable("acct_master")).thenThrow(
                new ReplayBaseDatabaseUnavailableException("BASE 母库未配置或暂不可用"));
        ReplayDbCompareRegistration unavailable = service.detail(created.id());
        assertEquals(ReplayDbCompareMetadataStatus.UNAVAILABLE,
                unavailable.metadataValidation().status());
        assertTrue(unavailable.fields().stream().allMatch(field -> field.existsInBase() == null));
        assertEquals(List.of("acct_no", "customer_no"),
                unavailable.fields().stream().map(ReplayDbCompareField::columnName).toList());
    }

    private ReplayDbCompareListItem item(ReplayDbCompareListPage page, String tableName) {
        return page.items().stream()
                .filter(item -> item.tableName().equals(tableName))
                .findFirst()
                .orElseThrow();
    }

    private ReplayDbCompareSaveRequest save(String table, String domain, String owner,
                                            List<String> fields, Long version) {
        return new ReplayDbCompareSaveRequest(table, domain, owner, fields, version, false);
    }

    private ReplayDbCompareRegistration createWithMetadata(
            String tableName,
            List<String> fieldNames,
            List<String> primaryKeyNames) {
        ReplayBaseMetadataSnapshot snapshot = metadata(tableName, primaryKeyNames, fieldNames);
        when(metadataService.requireTableWithColumns(tableName, fieldNames))
                .thenReturn(new ReplayBaseValidatedTable(
                        "base_schema", tableName, "母库测试表", snapshot.columns(),
                        snapshot.columns().stream().filter(ReplayBaseColumnOption::primaryKey).toList()));
        return service.create(
                save(tableName, "存款组", "101", fieldNames, null),
                new ReplayIssueOperator("creator", "创建人"));
    }

    private ReplayBaseMetadataSnapshot metadata(
            String tableName,
            List<String> primaryKeyNames,
            List<String> fieldNames) {
        Set<String> primaryKeys = Set.copyOf(primaryKeyNames);
        List<ReplayBaseColumnOption> columns = java.util.stream.IntStream.range(0, fieldNames.size())
                .mapToObj(index -> {
                    String fieldName = fieldNames.get(index);
                    int keyIndex = primaryKeyNames.indexOf(fieldName);
                    return new ReplayBaseColumnOption(
                            fieldName, fieldName.toUpperCase(), index + 1,
                            primaryKeys.contains(fieldName), keyIndex < 0 ? null : keyIndex + 1);
                })
                .toList();
        return new ReplayBaseMetadataSnapshot(true, tableName, "母库测试表", columns);
    }

    private ReplayBaseValidatedTable validated(String table, Collection<String> fieldNames) {
        List<String> normalizedNames = fieldNames.stream()
                .map(String::trim)
                .map(String::toLowerCase)
                .distinct()
                .toList();
        String fallbackPrimaryKey = normalizedNames.contains("acct_no")
                ? "acct_no"
                : normalizedNames.get(0);
        List<ReplayBaseColumnOption> columns = normalizedNames.stream()
                .map(name -> new ReplayBaseColumnOption(
                        name,
                        switch (name) {
                            case "acct_no" -> "账号";
                            case "customer_no" -> "客户号";
                            case "status" -> "状态";
                            default -> null;
                        },
                        switch (name) {
                            case "acct_no" -> 1;
                            case "customer_no" -> 2;
                            default -> 3;
                        },
                        name.equals(fallbackPrimaryKey)))
                .toList();
        return new ReplayBaseValidatedTable(
                "base_schema", table.trim().toLowerCase(), "母库账户主表", columns);
    }

    static void createUsers(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE ccbs_ai_sys_user (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                + "username VARCHAR(128), real_name VARCHAR(128), emp_no VARCHAR(64), email VARCHAR(128), "
                + "phone VARCHAR(64), department VARCHAR(128), status INT, remark VARCHAR(255), "
                + "creator_id BIGINT, create_time DATETIME, updater_id BIGINT, update_time DATETIME)");
        jdbc.batchUpdate("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES (?,?,?,?)",
                List.of(
                        new Object[]{"creator", "创建人", "100", 1},
                        new Object[]{"editor", "编辑人", "200", 1},
                        new Object[]{"other", "其他人", "300", 1},
                        new Object[]{"leader-a", "赵经理", "101", 1},
                        new Object[]{"leader-b", "钱经理", "102", 1}));
    }
}
