package com.axonlink.ai.replay.dbissue;

import com.axonlink.ai.replay.ReplayIssueTestFixtures;
import com.axonlink.ai.replay.dto.ReplayIssueOperator;
import com.axonlink.ai.user.persistence.SysUserDao;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReplayDatabaseIssueTypeRulesTest {
    private ReplayDatabaseIssueService service;
    private ReplayDatabaseIssueDao dao;
    private final ReplayIssueOperator actor = new ReplayIssueOperator("editor", "编辑人");

    @BeforeEach
    void setup() {
        JdbcTemplate jdbc = ReplayIssueTestFixtures.newJdbc();
        ReplayDatabaseIssueReviewProjectionTest.installJsonHelpers(jdbc);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/daoindex/V62__dii_replay_database_comparison_fields.sql"),
                new ClassPathResource("db/daoindex/V63__dii_replay_database_comparison_versions.sql"),
                new ClassPathResource("db/daoindex/V91__replay_db_compare_custom_sql.sql"),
                new ClassPathResource("db/daoindex/V82__replay_database_table_person.sql"),
                new ClassPathResource("db/daoindex/V77__replay_database_issues.sql"),
                new ClassPathResource("db/daoindex/V78__replay_database_issue_review_projection.sql"),
                new ClassPathResource("db/daoindex/V79__replay_database_issue_repair_date_projection.sql"),
                new ClassPathResource("db/daoindex/V80__replay_database_issue_collaborator_projection.sql"),
                new ClassPathResource("db/daoindex/V81__replay_database_issue_completion_totals.sql"),
                new ClassPathResource("db/daoindex/V83__replay_database_issue_plan_date.sql"),
                new ClassPathResource("db/daoindex/V89__replay_database_issue_registration_version.sql"),
                new ClassPathResource("db/user/01_user_ddl.sql")).execute(jdbc.getDataSource());
        jdbc.update("INSERT INTO ccbs_ai_sys_user(username,real_name,emp_no,status) VALUES ('editor','编辑人','E001',1)");
        com.axonlink.ai.replay.dbcompare.ReplayDbCompareMultiConfigurationFixture.install(jdbc);
        dao = new ReplayDatabaseIssueDao(jdbc);
        service = new ReplayDatabaseIssueService(new ReplayDatabaseIssueExcelParser(), dao, new SysUserDao(jdbc),
                Clock.fixed(Instant.parse("2026-10-12T02:00:00Z"), ZoneId.of("Asia/Shanghai")));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("issueId", "type-rule"); row.put("tableName", "type_table"); row.put("tableComment", "");
        row.put("domain", ""); row.put("owner", ""); row.put("issueLevel", "字段级"); row.put("fieldName", "amount");
        row.put("differenceCount", 1L); row.put("total528", 0L); row.put("totalCcbs", 0L);
        row.put("batchNo", "DB20261012-01"); row.put("issueStatus", "打开"); row.put("issueType", "联机代码问题");
        row.put("initialAnalysis", ""); row.put("finalSolution", ""); row.put("remark", ""); row.put("cooperationPerson", "");
        row.put("reviewStatus", ""); row.put("reviewReason", ""); row.put("defectRepairDate", ""); row.put("plannedCompletionDate", "");
        row.put("importedAt", "2026-10-12 10:00:00"); row.put("lastManualSaveAt", ""); row.put("firstOccurredDate", "2026-10-12"); row.put("lastOccurredDate", "2026-10-12");
        dao.insert(row);
    }

    @Test
    void exposesTypesAndEnforcesStatusSpecificChoices() {
        assertEquals(List.of("不参与比对", "修改比对规则", "迁移数据问题", "联机代码问题", "设计差异问题", "合理差异",
                "前序交易问题", "基础参数问题", "批量执行问题", "外围问题", "其他问题", "批量代码问题", "比对主键问题"),
                service.options(actor).get("issueTypes"));
        long id = ((Number) dao.findByIssueId("type-rule").get("id")).longValue();
        var updated = service.update(id, Map.of("version", 0, "issueStatus", "无需处理", "issueType", "设计差异问题"), actor);
        assertEquals("设计差异问题", updated.get("issueType"));
        long version = ((Number) updated.get("version")).longValue();
        assertThrows(IllegalArgumentException.class, () -> service.update(id,
                Map.of("version", version, "issueStatus", "打开", "issueType", "不参与比对"), actor));
    }

    @Test
    void savesParameterIssueTypeAndIncludesItInTheOptions() {
        var options = (List<?>) service.options(actor).get("issueTypes");
        assertTrue(options.contains("基础参数问题"));
        long id = ((Number) dao.findByIssueId("type-rule").get("id")).longValue();

        var updated = service.update(id, Map.of("version", 0, "issueType", "基础参数问题"), actor);

        assertEquals("打开", updated.get("issueStatus"));
        assertEquals("基础参数问题", updated.get("issueType"));
        assertEquals("基础参数问题", dao.find(id).get("issueType"));
        assertEquals(1, dao.history(id).size());
    }

    @Test
    void savesReasonableDifferenceForAnOpenIssueWithoutEnteringReview() {
        long id = ((Number) dao.findByIssueId("type-rule").get("id")).longValue();

        var updated = service.update(id,
                Map.of("version", 0, "issueStatus", "打开", "issueType", "合理差异"), actor);

        assertEquals("打开", updated.get("issueStatus"));
        assertEquals("合理差异", updated.get("issueType"));
        assertEquals("", updated.get("reviewStatus"));
        assertEquals("", updated.get("reviewReason"));
        assertEquals("", updated.get("defectRepairDate"));
        assertEquals(false, updated.get("canReview"));
        assertEquals(true, updated.get("canEdit"));
        assertEquals("合理差异", dao.find(id).get("issueType"));
        assertEquals("打开", dao.find(id).get("issueStatus"));
        assertEquals("合理差异", ((Map<?, ?>) dao.history(id).get(0).get("after")).get("issueType"));
        assertEquals(1L, dao.list(Map.of("issueStatuses", List.of("打开"),
                "issueTypes", List.of("合理差异"))).get("total"));
        assertThrows(IllegalArgumentException.class, () -> service.approve(id,
                Map.of("version", updated.get("version"), "reason", "审核原因"), actor));
        assertEquals(1, dao.history(id).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"不参与比对", "设计差异问题", "合理差异"})
    void savesNoActionTypeWithoutChangingTheSelectedType(String type) {
        long id = ((Number) dao.findByIssueId("type-rule").get("id")).longValue();

        var updated = service.update(id,
                Map.of("version", 0, "issueStatus", "无需处理", "issueType", type), actor);

        assertEquals("无需处理", updated.get("issueStatus"));
        assertEquals(type, updated.get("issueType"));
        assertEquals("待审核", updated.get("reviewStatus"));
        assertEquals(type, dao.find(id).get("issueType"));
        assertEquals(type, ((Map<?, ?>) dao.history(id).get(0).get("after")).get("issueType"));
    }

    @ParameterizedTest
    @MethodSource("newActionableTypes")
    void savesNewTypesAcrossActionableStatusesAndKeepsThemInOptionsHistoryAndFilters(String status, String type) {
        long id = ((Number) dao.findByIssueId("type-rule").get("id")).longValue();

        var updated = service.update(id, Map.of("version", 0, "issueStatus", status, "issueType", type), actor);

        assertTrue(((List<?>) service.options(actor).get("issueTypes")).contains(type));
        assertEquals(status, updated.get("issueStatus"));
        assertEquals(type, updated.get("issueType"));
        assertEquals(type, dao.find(id).get("issueType"));
        assertEquals(type, ((Map<?, ?>) dao.history(id).get(0).get("after")).get("issueType"));
        assertEquals(1L, dao.list(Map.of("issueTypes", List.of(type))).get("total"));
    }

    static Stream<Arguments> newActionableTypes() {
        return Stream.of("打开", "延后修复", "修复待验证").flatMap(status -> Stream.of(
                "修改比对规则", "迁移数据问题", "联机代码问题", "设计差异问题", "前序交易问题", "基础参数问题",
                "批量执行问题", "外围问题", "其他问题", "批量代码问题", "比对主键问题")
                .map(type -> Arguments.of(status, type)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"不参与比对"})
    void rejectsNoActionOnlyTypesForAnOpenIssueWithoutChangingItsHistory(String type) {
        var before = dao.findByIssueId("type-rule");
        long id = ((Number) before.get("id")).longValue();

        var failure = assertThrows(IllegalArgumentException.class, () -> service.update(id,
                Map.of("version", 0, "issueStatus", "打开", "issueType", type), actor));

        assertTrue(failure.getMessage().contains("合理差异"));
        assertEquals(before.get("version"), dao.find(id).get("version"));
        assertEquals("联机代码问题", dao.find(id).get("issueType"));
        assertEquals(0, dao.history(id).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"新建", "重新打开", "延后修复", "修复待验证", "分析中"})
    void rejectsReasonableDifferenceForOtherActionableStatuses(String status) {
        var before = dao.findByIssueId("type-rule");
        before.put("issueStatus", status);
        dao.update(before);
        long id = ((Number) before.get("id")).longValue();

        assertThrows(IllegalArgumentException.class, () -> service.update(id,
                Map.of("version", before.get("version"), "issueType", "合理差异"), actor));

        assertEquals(before.get("version"), dao.find(id).get("version"));
        assertEquals(status, dao.find(id).get("issueStatus"));
        assertEquals("联机代码问题", dao.find(id).get("issueType"));
        assertEquals(0, dao.history(id).size());
    }

    @ParameterizedTest
    @EmptySource
    @ValueSource(strings = {"修改比对规则", "迁移数据问题", "联机代码问题", "前序交易问题", "基础参数问题", "其他问题",
            "批量执行问题", "外围问题", "批量代码问题", "比对主键问题", "规则性差异问题", "规则性差异", "规则差异"})
    void rejectsInvalidNoActionTypeWithTheThreeAllowedChoices(String type) {
        var before = dao.findByIssueId("type-rule");
        long id = ((Number) before.get("id")).longValue();

        var failure = assertThrows(IllegalArgumentException.class, () -> service.update(id,
                Map.of("version", 0, "issueStatus", "无需处理", "issueType", type), actor));

        assertEquals("无需处理的问题类型只能选择：不参与比对、设计差异问题、合理差异", failure.getMessage());
        assertEquals(before.get("version"), dao.find(id).get("version"));
        assertEquals("打开", dao.find(id).get("issueStatus"));
        assertEquals("联机代码问题", dao.find(id).get("issueType"));
        assertEquals(0, dao.history(id).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"修改迁移规则", "修改代码", "规则性差异", "前后交易差异", "参数问题",
            "迁移问题", "新老批量执行差异", "528生产版本差异", "数据问题", "规则差异"})
    void rejectsRetiredTypeNamesWithoutChangingCurrentDataOrHistory(String retiredType) {
        var before = dao.findByIssueId("type-rule");
        long id = ((Number) before.get("id")).longValue();

        assertThrows(IllegalArgumentException.class, () -> service.update(id,
                Map.of("version", before.get("version"), "issueType", retiredType), actor));

        assertEquals("联机代码问题", dao.find(id).get("issueType"));
        assertEquals(before.get("version"), dao.find(id).get("version"));
        assertEquals(0, dao.history(id).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"新建", "重新打开"})
    void savesDesignDifferenceWhileKeepingAnExistingAutomaticStatus(String status) {
        var before = dao.findByIssueId("type-rule");
        before.put("issueStatus", status);
        dao.update(before);
        long id = ((Number) before.get("id")).longValue();

        var saved = service.update(id, Map.of("version", before.get("version"),
                "issueType", "设计差异问题"), actor);

        assertEquals(status, saved.get("issueStatus"));
        assertEquals("设计差异问题", saved.get("issueType"));
        assertEquals("", saved.get("reviewStatus"));
        assertEquals("", saved.get("defectRepairDate"));
    }
}
