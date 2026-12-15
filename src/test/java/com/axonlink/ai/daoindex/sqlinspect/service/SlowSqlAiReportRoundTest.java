package com.axonlink.ai.daoindex.sqlinspect.service;

import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSlowSqlDao;
import com.axonlink.ai.daoindex.config.DaoIndexAnalysisProperties;
import com.axonlink.ai.daoindex.controller.SlowSqlController;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSlowSqlCollectFilterDao;
import com.axonlink.ai.daoindex.sqlinspect.slowsql.SlowSqlImportService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService.ResultRequest;
import com.axonlink.ai.daoindex.sqlinspect.service.SlowSqlAiReportService.RunRequest;
import com.axonlink.ai.daoindex.sqlinspect.slowsql.dto.ParsedSlowSqlRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

class SlowSqlAiReportRoundTest {
    private static final LocalDate WEEK = LocalDate.of(2026, 11, 30);
    private static final String HASH = "a".repeat(64);
    private static final ResultRequest ANALYZED = new ResultRequest("ANALYZED", "访问路径", "索引定义",
            "调整查询条件", "核对读取量", "本周完成分析");
    private static final ResultRequest LIMITED = new ResultRequest("NEEDS_EVIDENCE", "参数缺失", null,
            null, null, "待补代表参数");
    private EmbeddedDatabase db;
    private DiiSlowSqlDao observations;
    private SlowSqlAiReportService reports;

    @BeforeEach
    void setUp() {
        db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
                .setName("round_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE").build();
        new ResourceDatabasePopulator(
                new ClassPathResource("db/daoindex/V22__dii_slow_sql_v2.sql"),
                new ClassPathResource("db/daoindex/V23__dii_slow_sql_collect_filter.sql"),
                new ClassPathResource("db/daoindex/V100__dii_slow_sql_ai_report.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        for (String column : List.of("optimize_status", "optimized_round", "reappeared_round")) {
            jdbc.execute("ALTER TABLE dii_slow_sql ADD COLUMN " + column + " VARCHAR(20)");
        }
        jdbc.execute("CREATE TABLE dii_slow_sql_optimization (service_name VARCHAR(128), abstract_hash CHAR(64), "
                + "optimized_by VARCHAR(100), optimized_by_name VARCHAR(100), optimize_note VARCHAR(200))");
        jdbc.execute("CREATE TABLE dii_whitelist_application (id BIGINT, applicant VARCHAR(100), "
                + "applicant_name VARCHAR(100), l1_approver VARCHAR(100), l2_approver VARCHAR(100))");
        observations = new DiiSlowSqlDao(jdbc);
        reports = new SlowSqlAiReportService(jdbc, observations);
    }

    @AfterEach
    void close() {
        if (db != null) db.shutdown();
    }

    @Test
    void importsMultipartCsvAndDrillsIntoExactObservationThroughMvc() throws Exception {
        var filters = new DiiSlowSqlCollectFilterDao(new JdbcTemplate(db));
        var beans = new StaticListableBeanFactory();
        var props = new DaoIndexAnalysisProperties();
        var imports = new SlowSqlImportService(observations, filters, new NsqlIdProjectIndex(props), loc -> "other",
                beans.getBeanProvider(WhitelistApplicationService.class), beans.getBeanProvider(SlowSqlOptimizeService.class));
        var whitelist = new WhitelistApplicationService(null, null, null, observations, props);
        var mvc = MockMvcBuilders.standaloneSetup(new SlowSqlController(imports, observations, filters,
                props, null, null, whitelist)).build();
        var json = new ObjectMapper();
        String base = "/api/ai/dao-index/slow-sql";
        String csv = """
                ServiceName,slowSqlStatement,slowSqlParams,slowSqlTimeCost,slowSqlLocation,sssCount
                ,select * from samples where id=?,one,20ms,platform,1
                svc,select * from samples where id=?,two,80ms,platform,6
                svc,select * from samples where id=?,three,150ms,platform,3
                """;
        var file = new MockMultipartFile("file", "source.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));
        var result = mvc.perform(multipart(base + "/import").file(file).param("env", "uat").param("round", "R1"))
                .andReturn().getResponse();
        assertEquals(200, result.getStatus());
        assertEquals(2, json.readTree(result.getContentAsByteArray()).at("/data/aggregatedRows").intValue());
        long run = open("R1", 1, WEEK);
        var frozen = items(reports.targets(run, 1, 20));
        assertEquals(2, frozen.size());
        var aggregated = frozen.stream().filter(it -> "svc".equals(it.get("serviceName"))).findFirst().orElseThrow();
        assertEquals(9, number(aggregated, "execCount"));
        assertEquals(150, number(aggregated, "maxTimeMs"));
        assertEquals("three", aggregated.get("params"));
        String hash = (String) aggregated.get("abstractHash");
        var precise = get(base).param("round", "R1").param("serviceName", "").param("abstractHash", hash)
                .param("expectedSourceVersion", "1");
        var exact = mvc.perform(precise).andReturn().getResponse();
        assertEquals(200, exact.getStatus());
        var page = json.readTree(exact.getContentAsByteArray()).get("data");
        assertEquals(1, page.get("sourceVersion").intValue());
        assertEquals("", page.at("/items/0/service_name").textValue());
        assertTrue(page.at("/items/0/low_frequency").booleanValue());
        var list = mvc.perform(get(base).param("round", "R1")).andReturn().getResponse();
        assertEquals("svc", json.readTree(list.getContentAsByteArray()).at("/data/items/0/service_name").textValue());
        assertEquals(400, mvc.perform(get(base).param("round", "R1").param("abstractHash", hash))
                .andReturn().getResponse().getStatus());
        importRows("R1", row("svc", 12));
        assertEquals(409, mvc.perform(precise).andReturn().getResponse().getStatus());
    }

    @Test
    void matchesTwoServicesWithTheSameHashAndPreservesResultOnRetry() {
        importRows("R1", row("", 1), row("payments", 9));
        long run = open("R1", 1, WEEK);
        assertEquals(run, open("R1", 1, WEEK));
        var first = items(reports.targets(run, 1, 1)).get(0);
        var second = items(reports.targets(run, 2, 1)).get(0);
        assertTrue(first.keySet().stream().anyMatch("targetId"::equals));
        assertTrue(reports.targets(run, 1, 1).keySet().stream().anyMatch("runId"::equals));
        assertEquals("", first.get("serviceName"));
        assertEquals("params-payments", second.get("params"));
        long firstId = number(first, "targetId");
        long secondId = number(second, "targetId");
        assertNotEquals(firstId, secondId);
        reports.save(run, firstId, ANALYZED);
        reports.save(run, secondId, LIMITED);
        var before = reports.report(WEEK, "R1", null, "", HASH, 1, 10);
        reports.save(run, firstId, ANALYZED);
        var after = reports.report(WEEK, "R1", null, "", HASH, 1, 10);
        assertEquals(items(before), items(after));
        assertEquals(1, number(after, "total"));
        assertEquals(ANALYZED.weeklyNote(), items(after).get(0).get("weeklyNote"));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> reports.save(run, firstId, LIMITED)).getStatusCode().value());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> reports.save(run + 100, secondId, LIMITED)).getStatusCode().value());

        var observation = observations.findObservation("R1", "", HASH, 1L);
        assertEquals(1, observation.total());
        assertEquals(Boolean.TRUE, observation.items().get(0).get("low_frequency"));
        assertEquals("", observation.items().get(0).get("service_name"));
        assertEquals(1, observations.countAggregated(null, null, null, null, null, null, null, null, "R1", null));
    }

    @Test
    void ordersRoundsByImportTimeThenIdAcrossDashboardAndReportPages() {
        var time = LocalDateTime.of(2026, 12, 8, 10, 0);
        String bx = "bx1201-bx1208";
        String tied = "bx1125-bx1130";
        String uat = "uat1116-uat1119";
        observations.replaceRound(bx, List.of(row("svc", 7), row("other", 8)), time, "bx");
        observations.replaceRound(tied, List.of(row("svc", 9)), time, "bx");
        observations.replaceRound(uat, List.of(row("svc", 10)), time.minusDays(1), "uat");

        assertEquals(List.of(uat, bx, tied), observations.distinctRoundsSorted());
        assertEquals(List.of(bx, tied), observations.aggregateByRound(2).stream().map(r -> r.get("round")).toList());
        assertEquals(List.of(tied, bx), items(reports.rounds(1, 2)).stream().map(r -> r.get("round")).toList());
        assertEquals(List.of(uat), items(reports.rounds(2, 2)).stream().map(r -> r.get("round")).toList());

        observations.replaceRound(uat, List.of(row("svc", 11)), time.plusDays(1), "uat");
        assertEquals(List.of(bx, tied, uat), observations.distinctRoundsSorted());
        assertEquals(uat, observations.aggregateByRound(1).get(0).get("round"));
        var latest = items(reports.rounds(1, 1)).get(0);
        assertEquals(uat, latest.get("round"));
        assertEquals(2, number(latest, "sourceVersion"));
    }

    @Test
    void keepsOldSnapshotAndRejectsStaleSourceOrChangedRoundOwnership() {
        importRows("R1", row("svc", 2));
        long first = open("R1", 1, WEEK);
        long oldId = number(items(reports.targets(first, 1, 10)).get(0), "targetId");
        reports.save(first, oldId, ANALYZED);
        var oldSource = observations.findObservation("R1", "svc", HASH, 1L);
        assertThrows(IllegalArgumentException.class, () -> observations.replaceRound("R1",
                List.of(row("different-env", 22)), LocalDateTime.now(), "prod"));
        assertEquals(oldSource, observations.findObservation("R1", "svc", HASH, 1L));
        importRows("R1", row("svc", 15));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> observations.findObservation("R1", "svc", HASH, 1L)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> open("R1", 1, WEEK)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> open("R1", 2, WEEK.plusWeeks(1))).getStatusCode().value());
        var next = open("R1", 2, WEEK);
        assertNotEquals(first, next);
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> reports.save(next, oldId, LIMITED)).getStatusCode().value());
        var history = items(reports.report(WEEK, "R1", first, null, null, 1, 10)).get(0);
        assertEquals(Boolean.FALSE, history.get("currentSource"));
        assertEquals(2, number(history, "execCount"));
        assertEquals(ANALYZED.summary(), history.get("summary"));
        var active = items(reports.report(WEEK, "R1", null, null, null, 1, 10)).get(0);
        assertEquals(Boolean.TRUE, active.get("currentSource"));
        assertEquals(15, number(active, "execCount"));
        assertEquals("PENDING", active.get("status"));
        assertEquals(Boolean.FALSE, observations.findObservation("R1", "svc", HASH, 2L).items().get(0).get("low_frequency"));
    }

    @Test
    void sumsOnlyLatestRevisionWithinSelectedWeekAndKeepsAllPagesAligned() {
        importRows("R1", row("one", 1), row("two", 3));
        importRows("R2", row("one", 8));
        importRows("R3", row("one", 50));
        var oldRun = open("R1", 1, WEEK);
        var current = reports.openRun(new RunRequest("R1", "uat", WEEK, "v1", 2, 1L));
        reports.save(number(current, "runId"), number(items(reports.targets(number(current, "runId"), 1, 1))
                .get(0), "targetId"), ANALYZED);
        open("R2", 1, WEEK);
        open("R3", 1, WEEK.plusWeeks(1));
        var firstPage = reports.report(WEEK, null, null, null, null, 1, 2);
        var secondPage = reports.report(WEEK, null, null, null, null, 2, 2);
        assertEquals(3, number(firstPage, "total"));
        assertEquals(2, items(firstPage).size());
        assertEquals(1, items(secondPage).size());
        var summary = (Map<?, ?>) firstPage.get("summary");
        assertEquals(12, number(summary, "execCount"));
        assertEquals(2, number(summary, "pending"));
        assertEquals(1, number(summary, "analyzed"));
        assertEquals(3, ((List<?>) firstPage.get("versions")).size());
        assertEquals(WEEK.plusWeeks(1), reports.report(null, null, null, null, null, 1, 2).get("weekStart"));
        assertEquals("PENDING", items(reports.report(WEEK, "R1", oldRun, null, null, 1, 2)).get(0).get("status"));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> reports.report(
                WEEK, "R2", oldRun, null, null, 1, 2)).getStatusCode().value());
    }

    private long open(String round, long version, LocalDate week) {
        return number(reports.openRun(new RunRequest(round, "uat", week, "v1", 1, version)), "runId");
    }

    private void importRows(String round, ParsedSlowSqlRow... rows) {
        observations.replaceRound(round, List.of(rows), LocalDateTime.now(), "uat");
    }

    private static ParsedSlowSqlRow row(String service, int count) {
        return new ParsedSlowSqlRow(service, "联机", "select 1 where id=?", HASH, 100L * count, "ms",
                "params-" + service, "service.java", count);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> response) {
        return (List<Map<String, Object>>) response.get("items");
    }

    private static long number(Map<?, ?> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
