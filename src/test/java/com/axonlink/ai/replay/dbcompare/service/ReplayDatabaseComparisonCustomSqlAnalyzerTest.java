package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.config.ReplayDatabaseComparisonProperties;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseColumnOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseKeyOption;
import com.axonlink.ai.replay.dbcompare.dto.ReplayBaseMetadataSnapshot;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSqlDraftRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.axonlink.ai.replay.dbcompare.persistence.ReplayBaseDataSourceRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReplayDatabaseComparisonCustomSqlAnalyzerTest {

    private ReplayBaseDataSourceRegistry registry;
    private ReplayBaseMetadataService metadataService;
    private Connection connection;
    private PreparedStatement tableStatement;
    private ResultSet tableRows;
    private PreparedStatement queryStatement;
    private ResultSetMetaData metadata;
    private ReplayDatabaseComparisonCustomSqlAnalyzer analyzer;

    @BeforeEach
    void setUp() throws Exception {
        registry = mock(ReplayBaseDataSourceRegistry.class);
        metadataService = mock(ReplayBaseMetadataService.class);
        DataSource source = mock(DataSource.class);
        connection = mock(Connection.class);
        tableStatement = mock(PreparedStatement.class);
        queryStatement = mock(PreparedStatement.class);
        tableRows = mock(ResultSet.class);
        ResultSet query = mock(ResultSet.class);
        metadata = mock(ResultSetMetaData.class);
        when(registry.requireDataSource()).thenReturn(source);
        when(source.getConnection()).thenReturn(connection);
        var planStatement = mock(PreparedStatement.class);
        when(planStatement.executeQuery()).thenReturn(mock(ResultSet.class));
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.startsWith("EXPLAIN ")) return planStatement;
            return sql.contains("pg_class") ? tableStatement : queryStatement;
        });
        when(tableStatement.executeQuery()).thenReturn(tableRows);
        when(tableRows.next()).thenReturn(true);
        when(tableRows.getBoolean("table_visible")).thenReturn(true);
        when(tableRows.getString("table_comment")).thenReturn("账户主表");
        when(queryStatement.executeQuery()).thenReturn(query);
        when(query.getMetaData()).thenReturn(metadata);
        columns("tenant_id", "Total_Amount");
        ReplayDatabaseComparisonProperties properties = new ReplayDatabaseComparisonProperties();
        properties.setBaseSchema("base_schema");
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenAnswer(call -> {
                    String table = call.<Collection<String>>getArgument(2).iterator().next();
                    var sourceColumns = List.of(new ReplayBaseColumnOption("tenant_id", "租户", 1, true),
                            new ReplayBaseColumnOption("item_id", "项目", 2, false),
                            new ReplayBaseColumnOption("gntltr_id", "总账", 3, false),
                            new ReplayBaseColumnOption("amount", "金额", 4, false));
                    var keyColumns = MAIN_TABLE.equals(table) ? List.of("tenant_id", "item_id") : List.of("tenant_id");
                    return Map.of(table, new ReplayBaseMetadataSnapshot(true, table, null, sourceColumns,
                            List.of(new ReplayBaseKeyOption("source_pkey", "PRIMARY_KEY", keyColumns))));
                });
        analyzer = new ReplayDatabaseComparisonCustomSqlAnalyzer(registry, properties, metadataService);
    }

    @Test
    void analyzesAggregationAndPreservesRealLabelsWhileSuggestingGroupingKeys() throws Exception {
        var result = analyzer.analyze("select tenant_id, sum(amount) as \"Total_Amount\" "
                + "from acct_master group by tenant_id having sum(amount) > 0;");

        assertThat(result.schemaName()).isEqualTo("base_schema");
        assertThat(result.sourceTableName()).isEqualTo("acct_master");
        assertThat(result.sourceTableComment()).isEqualTo("账户主表");
        assertThat(result.resultColumns()).extracting("columnName").containsExactly("tenant_id", "total_amount");
        assertThat(result.resultColumns()).extracting("columnLabel").containsExactly("tenant_id", "Total_Amount");
        assertThat(result.resultColumns()).extracting("ordinalPosition").containsExactly(1, 2);
        assertThat(result.candidateKeyColumns()).containsExactly("tenant_id");
        assertThat(result.sql()).doesNotEndWith(";");
        verify(connection).setReadOnly(true);
        verify(connection).setSchema("base_schema");
        verify(tableStatement).setQueryTimeout(5);
        verify(queryStatement).setQueryTimeout(5);
        verify(tableStatement).setString(1, "base_schema");
        verify(tableStatement).setString(2, "acct_master");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(3)).prepareStatement(sql.capture());
        assertThat(sql.getAllValues().get(1)).startsWith("EXPLAIN SELECT").doesNotContain("ANALYZE");
        assertThat(sql.getAllValues().get(2)).containsIgnoringCase("where 1=0");
    }

    @Test
    void preparesUserOrderedFieldsAndOrderedResultKeys() {
        var prepared = analyzer.prepare("select tenant_id, sum(amount) as \"Total_Amount\" "
                + "from acct_master group by tenant_id",
                List.of("TOTAL_AMOUNT", "Tenant_ID"), List.of("TENANT_ID"), 25L);

        assertThat(prepared.fields()).extracting("columnName").containsExactly("total_amount", "tenant_id");
        assertThat(prepared.fields()).extracting("comparisonOrder").containsExactly(1, 2);
        assertThat(prepared.fields()).extracting("ordinalPosition").containsExactly(2, 1);
        assertThat(prepared.comparisonKey().indexName()).isEqualTo("SQL_RESULT_KEY");
        assertThat(prepared.comparisonKey().indexType()).isEqualTo("RESULT_KEY");
        assertThat(prepared.comparisonKey().columnNames()).containsExactly("tenant_id");
    }

    private static final String MAIN_TABLE = "kgnb_chrg_item";
    private static final String AUX_TABLE = "kgna_gntl_acct";
    private static final String EXISTS_OUTER = "select kci.tenant_id,kci.item_id,kci.gntltr_id,kci.amount from "
            + MAIN_TABLE + " kci where ";
    private static final String EXISTS_INNER = "(select 1 from " + AUX_TABLE
            + " kga where kga.gntltr_id=kci.gntltr_id and kga.gntltr_bsn_stcd<>'S')";

    private static final String BILLS = """
            select loan_duebill_cd, lglpern_cd, rglr_pnp
            from klna_last_dy_bal klb
            where not exists (
                select 1 from klnl_loan_txn b, klna_loan_acct c, kapp_txn_sys_dt d
                where b.loan_duebill_cd = klb.loan_duebill_cd
                  and b.core_txn_cd = '9640' and c.cnclac_dt >= d.last_txn_dt
            ) and not exists (
                select 1 from klna_loan_acct c
                where c.loan_duebill_cd = klb.loan_duebill_cd and c.loan_duebill_cd in (
                    select b.loan_duebill_cd from klnl_loan_txn b, kapp_txn_sys_dt d
                    where b.loan_txn_ev_id = 'LN_ZCFK' and b.txn_dt = d.last_txn_dt
                    group by b.loan_duebill_cd having count(*) = 1
                )
            ) and not exists (
                select 1 from klnl_loan_txn klc, kapp_txn_sys_dt ktsd
                where klc.loan_duebill_cd = klb.loan_duebill_cd
                  and klc.core_txn_cd = '9620' and klc.txn_dt = ktsd.last_txn_dt
            )""";

    @Test
    void numberedDerivedQueriesValidateBaseColumnsAndUseFinalKeysForBothSidesAndStoredVersions() throws Exception {
        String sql = ReplayDatabaseComparisonRowNumberTest.LATEST_RENEWAL;
        String target = sql.replace("where rnew_sn", "where tmp.rnew_sn");
        var key = List.of("loan_duebill_cd", "rnew_sn");
        var fields = List.of("loan_duebill_cd", "loan_acnum", "rnew_sn");
        columns(fields.toArray(String[]::new));
        var source = new ReplayBaseMetadataSnapshot(true, "klnb_extd", null,
                List.of(new ReplayBaseColumnOption("loan_duebill_cd", null, 1, true),
                        new ReplayBaseColumnOption("loan_acnum", null, 2, false),
                        new ReplayBaseColumnOption("rnew_sn", null, 3, true)),
                List.of(new ReplayBaseKeyOption("extd_pk", "PRIMARY_KEY", key)));
        when(metadataService.inspectTables(connection, "base_schema", List.of(source.tableName()), 5))
                .thenReturn(Map.of(source.tableName(), source));
        var prepared = analyzer.prepare(sql, target, fields, key, null);
        assertThat(prepared.analysis().sourceTableName()).isEqualTo("klnb_extd");
        assertThat(prepared.targetAnalysis().sql()).isEqualTo(target);
        assertThat(prepared.comparisonKey().columnNames()).isEqualTo(key);
        verify(connection).prepareStatement("EXPLAIN SELECT * FROM (\n" + sql + "\n) result_q");
        verify(connection).prepareStatement("EXPLAIN SELECT * FROM (\n" + target + "\n) result_q");
        assertThat(analyzer.prepareStored(prepared.definition(), fields, key, null).definition())
                .isEqualTo(prepared.definition());
        assertThatThrownBy(() -> analyzer.analyze(sql.replace("order by rnew_sn", "order by unknown_column")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown_column");
        columns("loan_duebill_cd", "loan_acnum");
        assertThatThrownBy(() -> analyzer.analyze(sql.replace(", tmp.rnew_sn", "")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rnew_sn");
    }

    @Test
    void groupedMembershipKeepsOnlyTheBalanceKeyAndTheThreeOriginalExclusions() throws Exception {
        var key = List.of("lglpern_cd", "loan_duebill_cd");
        var fields = List.of("loan_duebill_cd", "lglpern_cd", "rglr_pnp");
        columns(fields.toArray(String[]::new));
        var source = new ReplayBaseMetadataSnapshot(true, "klna_last_dy_bal", null,
                List.of(new ReplayBaseColumnOption("loan_duebill_cd", null, 1, true),
                        new ReplayBaseColumnOption("lglpern_cd", null, 2, true),
                        new ReplayBaseColumnOption("rglr_pnp", null, 3, false)),
                List.of(new ReplayBaseKeyOption("balance_pk", "PRIMARY_KEY", key)));
        when(metadataService.inspectTables(connection, "base_schema", List.of(source.tableName()), 5))
                .thenReturn(Map.of(source.tableName(), source));
        var prepared = analyzer.prepare(BILLS, fields, key, null);
        assertThat(prepared.analysis().sourceTableName()).isEqualTo(source.tableName());
        assertThat(prepared.fields()).extracting("columnName").containsExactlyElementsOf(fields);
        assertThat(prepared.comparisonKey().columnNames()).isEqualTo(key);
        assertThat(prepared.analysis().sql()).isEqualTo(BILLS);
        for (String table : List.of("klna_last_dy_bal", "klnl_loan_txn", "klna_loan_acct", "kapp_txn_sys_dt"))
            verify(tableStatement).setString(2, table);
        verify(connection).prepareStatement("EXPLAIN SELECT * FROM (\n" + BILLS + "\n) result_q");
        var stored = analyzer.prepareStored(prepared.definition(), fields, key, null);
        assertThat(stored.definition()).isEqualTo(prepared.definition());
        String target = BILLS.replace("count(*) = 1", "count(1) >= 2");
        assertThat(analyzer.prepare(BILLS, target, fields, key, null).targetAnalysis().sql()).isEqualTo(target);
        assertThatThrownBy(() -> analyzer.prepare(BILLS, target.replace("count(1)", "count(b.loan_duebill_cd)"),
                fields, key, null)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("COUNT");
    }

    private static final String GROUPED = "select b.id from txn b group by b.id having count(1) = 1";
    private static final String MATCH = "c.id in (" + GROUPED + ")";
    private static final String DETAIL = "exists (select 1 from detail c where c.id=kci.item_id and ";

    @ParameterizedTest
    @ValueSource(strings = {"COUNT ( * ) = 1", "count(1) >= 2", "0 < count(*)", "COUNT(1) <> 0",
            "count(*) != 3", "COUNT(*) <= 4", "count(1) > -1", "count(*) = +1"})
    void preservesIndependentCountsAndDateLookupsWithoutExposingFilterFields(String having) {
        String inner = GROUPED.replace("from txn b", "from txn b join cal d on d.day_id=b.day_id")
                .replace("count(1) = 1", having);
        String sql = EXISTS_OUTER + DETAIL + "(c.id in (" + inner + ") or " + MATCH
                + ") and c.id in (1,2) and c.val=(select day_id from calendar))";
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql);
        assertThat(parsed.sql()).isEqualTo(sql);
        assertThat(parsed.referencedTableNames()).containsExactlyInAnyOrder(MAIN_TABLE, "detail", "txn", "cal", "calendar");
        assertThat(parsed.outerTables()).extracting("tableName").containsExactly(MAIN_TABLE);
        String single = EXISTS_OUTER + DETAIL + MATCH + ")";
        assertThat(ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(single + ";").sql()).isEqualTo(single);
    }

    @Test
    void requiresEvenTheTableOnlyReferencedByGroupedMembershipToBeVisible() throws Exception {
        var table = trackCatalogLookup();
        when(tableRows.next()).thenAnswer(call -> !"txn".equals(table.get()));
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + DETAIL + MATCH + ")"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("txn");
        verifyNoInteractions(queryStatement);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select b.id from txn b where (select id from extra) is not null group by b.id having count(*)=1",
            "select b.id from txn b where (b.id in (select id from extra)) is true group by b.id having count(*)=1",
            "select b.id from txn b where b.dt=current_date group by b.id having count(*)=1",
            "select b.id from txn b where b.dt=current_timestamp group by b.id having count(*)=1",
            "select b.id from txn b where b.id=:id group by b.id having count(*)=1",
            "select b.id from txn b where greatest(b.id,1)>0 group by b.id having count(*)=1",
            "select b.id from txn b where b.dt=to_timestamp('20260101','YYYYMMDD') group by b.id having count(*)=1",
            "select b.id from txn b where b.id=cast(1 as custom_type) group by b.id having count(*)=1",
            "select b.id from \"Txn\" b group by b.id having count(1)=1",
            "select id from txn", "select id from txn group by id", "select b.id,b.kind from txn b group by b.id,b.kind having count(1)=1",
            "select b.id from txn b group by b.kind having count(1)=1","select b.id from txn b group by b.id,b.kind having count(1)=1",
            "select c.id from txn b group by c.id having count(1)=1","select b.id from txn b,txn e group by e.id having count(1)=1",
            "select b.id from txn b(id,val) group by b.id having count(1)=1",
            "select b.id from other.txn b group by b.id having count(1)=1",
            "select b.id from txn b group by b.id having count(b.id)=1", "select id from txn group by id having count(distinct 1)=1",
            "select id from txn group by id having sum(1)=1", "select id from txn group by id having count(1)=1.5",
            "select id from txn group by id having count(1) > id","select id from txn group by id having count(1)=1 or count(1)=2",
            "select id from txn group by id having count(1) over ()=1",
            "select id from txn group by id having count(1)=1 order by id","select id from txn group by id having count(1)=1 limit 1",
            "select distinct id from txn group by id having count(1)=1",
            "select id from (select id from txn) b group by id having count(1)=1",
            "select id from txn where exists (select 1 from extra) group by id having count(1)=1",
            "select id from txn where id=(select id from extra) group by id having count(1)=1",
            "select id from txn where sum(1)=1 group by id having count(*)=1",
            "select id from txn where row_number() over ()=1 group by id having count(*)=1",
            "select id from txn group by id having count(*) filter(where id>0)=1",
            "select id from txn where unapproved(id)>0 group by id having count(*)=1",
            "select id from txn group by id having count(*)=1 for update","select id into dst from txn group by id having count(*)=1",
            "select id from txn group by id having count(*)=1 union select id from extra"
    })
    void rejectsOutOfScopeMembershipBeforeOpeningTheBaseConnection(String inner) {
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + DETAIL + "c.id in (" + inner + "))"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"count((1))", "COUNT(01)", "count(*)"})
    void groupedFilterAllowsBracketsOnPhysicalJoinsAndLiteralOne(String count) {
        String sql = EXISTS_OUTER + DETAIL + "c.id in (select b.id from txn b left join (cal d join stats e on e.name=d.name) "
                + "on b.id=d.id where b.note is not null and d.flag is true and b.s='select' group by b.id having " + count + "=1))";
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql);
        assertThat(parsed.sql()).isEqualTo(sql);
        assertThat(parsed.referencedTableNames()).containsExactlyInAnyOrder(MAIN_TABLE, "detail", "txn", "cal", "stats");
    }

    @Test
    void unqualifiedGroupedColumnMustExistOnAnInnerTableEvenIfPostgresCanReadItFromOutside() throws Exception {
        columns("tenant_id");
        String sql = "select a.tenant_id from acct_master a where not exists (select 1 from detail c "
                + "where c.tenant_id=a.tenant_id and c.tenant_id in (select tenant_id from cal d, txn b "
                + "where b.day_id=d.day_id group by tenant_id having count(*)=1))";
        var id = new ReplayBaseColumnOption("tenant_id", null, 1, true);
        var day = new ReplayBaseColumnOption("day_id", null, 1, false);
        var source = new ReplayBaseMetadataSnapshot(true, "acct_master", null, List.of(id));
        var calendar = new ReplayBaseMetadataSnapshot(true, "cal", null, List.of(day));
        var missing = new ReplayBaseMetadataSnapshot(true, "txn", null, List.of(day));
        var present = new ReplayBaseMetadataSnapshot(true, "txn", null, List.of(day, id));
        var names = List.of("acct_master", "cal", "txn");
        when(metadataService.inspectTables(connection, "base_schema", names, 5))
                .thenReturn(Map.of("acct_master", source, "cal", calendar, "txn", missing))
                .thenReturn(Map.of("acct_master", source, "cal", calendar, "txn", present));
        assertThatThrownBy(() -> analyzer.analyze(sql)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("IN 子查询").hasMessageContaining("tenant_id");
        verifyNoInteractions(queryStatement);
        assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
        verify(metadataService, times(2)).inspectTables(connection, "base_schema", names, 5);
    }

    @Test
    void redundantParenthesesKeepTheGroupedFilterAndDateLookupIntact() {
        String sql = EXISTS_OUTER + DETAIL + "c.id in ((select (b.id) from txn b group by (b.id) having count(*)=1))"
                + " and c.dt=(select biz - interval '90 days' from cal where id=c.id))";
        assertThat(ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql).sql()).isEqualTo(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "exists (select 1 from dates d where d.dt=to_timestamp('20261217','YYYYMMDD'))",
            "exists (select 1 from dates d(id,dt) where d.id=a.id)",
            "exists (select 1 from dates d where d.id = current_user)",
            "exists (select 1 from dates d where d.id = session_user)",
            "exists (select 1 from dates d where d.id = current_schema)"
    })
    void siblingFiltersFollowTheSameRulesAsTheGroupedFilter(String sibling) {
        String sql = EXISTS_OUTER + DETAIL + MATCH + ") and " + sibling;
        assertThatThrownBy(() -> analyzer.analyze(sql)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @Test
    void membershipPermissionIsLimitedToTheExactPredicateAndCount() {
        for (String predicate : List.of(DETAIL + "c.id not in (" + GROUPED + "))", MATCH,
                DETAIL + "case when " + MATCH + " then true else false end)",
                "exists (select 1 from detail c join other x on " + MATCH + ")",
                DETAIL + "exists (select 1 from txn d where " + MATCH + "))",
                DETAIL + MATCH + ") and exists (select count(1) from extra)",
                DETAIL + MATCH + ") and exists (select 1 from extra group by id having count(1)=1)",
                DETAIL + "not (" + MATCH + "))", DETAIL + "not " + MATCH + ")",
                DETAIL + MATCH + " and exists (select 1 from extra))", DETAIL + MATCH + " and count(1)=1)",
                DETAIL + MATCH + " and c.id=coalesce((select id from extra),1))",
                DETAIL + MATCH + " and c.dt=(select 1 from cal))", DETAIL + MATCH + " and c.dt=(select x+1 from cal))",
                DETAIL + MATCH + " and c.dt=(select wrong.id from cal))", DETAIL + MATCH + ") and kci.amount=(select id from x)",
                DETAIL + "c.id in (1,(select id from x)))",
                DETAIL + MATCH + ") and kci.item_id in (" + GROUPED + ")", DETAIL + MATCH + "); select * from txn")) {
            assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + predicate)).as(predicate)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(registry);
    }

    private static final String DUE_DATES = """
            SELECT loan_duebill_cd, lglpern_cd, acd_nastat_cd FROM klna_loan_acct klb
            WHERE klb.corp_loan_duebill_stcd <> '5'
              AND NOT EXISTS (SELECT 1 FROM klna_loan_acct kla
                WHERE kla.loan_duebill_cd = klb.loan_duebill_cd
                  AND kla.loan_expdt =(select txn_dt- interval '90 days' from kapp_txn_sys_dt ktsd))
              AND NOT EXISTS (SELECT 1 FROM klna_loan_acct kla
                WHERE kla.loan_duebill_cd = klb.loan_duebill_cd
                  AND kla.loan_expdt =(select txn_dt- interval '91 days' from kapp_txn_sys_dt ktsd))
            """;

    @Test
    void checksBothDateLookupsOnceAndKeepsTheLoanTableKeyOnSaveAndRevalidation() throws Exception {
        var key = List.of("lglpern_cd", "loan_duebill_cd");
        var fields = List.of("loan_duebill_cd", "lglpern_cd", "acd_nastat_cd");
        columns(fields.toArray(String[]::new));
        var source = new ReplayBaseMetadataSnapshot(true, "klna_loan_acct", null,
                List.of(new ReplayBaseColumnOption("loan_duebill_cd", null, 1, true),
                        new ReplayBaseColumnOption("lglpern_cd", null, 2, true),
                        new ReplayBaseColumnOption("acd_nastat_cd", null, 3, false)),
                List.of(new ReplayBaseKeyOption("loan_pk", "PRIMARY_KEY", key)));
        var calendar = new ReplayBaseMetadataSnapshot(true, "kapp_txn_sys_dt", null,
                List.of(new ReplayBaseColumnOption("txn_dt", null, 1, false)));
        var tables = List.of("klna_loan_acct", "kapp_txn_sys_dt");
        when(metadataService.inspectTables(connection, "base_schema", tables, 5))
                .thenReturn(Map.of(source.tableName(), source, calendar.tableName(), calendar));
        var prepared = analyzer.prepare(DUE_DATES, fields, key, null);
        assertThat(prepared.analysis().sourceTableName()).isEqualTo("klna_loan_acct");
        assertThat(prepared.fields()).extracting("columnName").containsExactlyElementsOf(fields);
        assertThat(prepared.comparisonKey().columnNames()).isEqualTo(key);
        assertThat(prepared.analysis().sql()).contains("INTERVAL '90 days'", "INTERVAL '91 days'");
        verify(tableStatement).setString(2, "klna_loan_acct");
        verify(tableStatement).setString(2, "kapp_txn_sys_dt");
        verify(metadataService).inspectTables(connection, "base_schema", tables, 5);
        var stored = analyzer.prepareStored(prepared.definition(), fields, key, null);
        assertThat(stored.definition()).isEqualTo(prepared.definition());
        var pair = analyzer.prepare(DUE_DATES, DUE_DATES.replace("91 days", "92 days"), fields, key, null);
        assertThat(pair.targetAnalysis().sql()).contains("INTERVAL '92 days'").doesNotContain("91 days");
    }

    @Test
    void rejectsUnqualifiedLookupColumnThatWouldOtherwiseBindToAnOuterRow() throws Exception {
        columns("tenant_id");
        var source = new ReplayBaseMetadataSnapshot(true, "acct_master", null,
                List.of(new ReplayBaseColumnOption("tenant_id", null, 1, true)));
        var calendar = new ReplayBaseMetadataSnapshot(true, "calendar", null,
                List.of(new ReplayBaseColumnOption("business_date", null, 1, false)));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", source, "calendar", calendar));
        String query = """
                select a.tenant_id from acct_master a where not exists (
                    select 1 from details d where d.tenant_id=a.tenant_id
                      and d.expdt=(select business_date - interval '90 days' from calendar)
                      and d.expdt=(select expdt - interval '91 days' from calendar)
                )""";
        assertThatThrownBy(() -> analyzer.analyze(query))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("calendar").hasMessageContaining("expdt");
        verifyNoInteractions(queryStatement);
    }

    @Test
    void acceptsFilteredDateLookupOnBooleanLeavesOfJoinedExistsWithoutExposingTheCalendar() {
        String sql = EXISTS_OUTER + """
                EXISTS (SELECT 1 FROM payments p JOIN branches b ON b.id=p.branch_id
                         WHERE p.item_id=kci.item_id AND NOT (p.expdt < (SELECT d.txn_dt + INTERVAL '1 day'
                              FROM calendar d WHERE d.tenant_id = p.tenant_id)
                              OR (SELECT txn_dt FROM calendar WHERE active=1) = p.expdt))""";
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql);
        assertThat(parsed.referencedTableNames()).containsExactly(MAIN_TABLE, "payments", "branches", "calendar");
        assertThat(parsed.outerTables()).extracting("tableName").containsExactly(MAIN_TABLE);
        assertThat(parsed.sql()).contains("d.tenant_id = p.tenant_id", "INTERVAL '1 day'");
    }

    @Test
    void missingCalendarFailsBeforePlanningTheLoanQuery() throws Exception {
        var table = trackCatalogLookup();
        when(tableRows.next()).thenAnswer(call -> !"kapp_txn_sys_dt".equals(table.get()));
        assertThatThrownBy(() -> analyzer.analyze(DUE_DATES)).hasMessageContaining("kapp_txn_sys_dt");
        verifyNoInteractions(metadataService, queryStatement);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select * from calendar", "select c.* from calendar c", "select d,t from calendar",
            "select aux.expdt from calendar c", "select d + 1 from calendar", "select d - interval '1 day' from calendar for share",
            "select d from other.calendar", "select d from calendar join holidays on true",
            "select d from (select d from calendar) x", "select d from calendar union select d from other",
            "with x as (select d from calendar) select d from x", "select distinct d from calendar",
            "select max(d) from calendar", "select d from calendar group by d", "select d from calendar order by d",
            "select d from calendar limit 1", "select d from calendar offset 1", "select d from calendar for update",
            "select d into copied from calendar", "select d from calendar where id=?",
            "select d from calendar where unsupported_fn(d)=1", "select current_date from calendar",
            "select d from calendar where id=(select id from other)",
            "select d from calendar where exists (select 1 from other)", "select d from calendar where id in (select id from other)"
    })
    void rejectsUnsupportedScalarLookupsBeforeOpeningBaseConnection(String lookup) {
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + "exists (select 1 from aux where expdt=(" + lookup + "))"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "id=(select d from calendar)",
            "exists (select 1 from aux a join tags t on a.expdt=(select d from calendar))",
            "exists (select 1 from aux where expdt in (select d from calendar))",
            "exists (select 1 from aux where expdt=coalesce((select d from calendar),expdt))",
            "exists (select 1 from aux where expdt=(select d from calendar)) and id=(select d from calendar)"
    })
    void rejectsCalendarLookupsInOtherPositionsEvenWhenIdentical(String predicate) {
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + predicate)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @Test
    void distinguishesParallelExistsFromUnsupportedNestedExists() {
        var sql = EXISTS_OUTER + "exists (select 1 from aux where not exists (select 1 from calendar))";
        assertThatThrownBy(() -> analyzer.analyze(sql))
                .hasMessageContaining("多个并列").hasMessageContaining("嵌套 EXISTS");
        verifyNoInteractions(registry);
    }

    private AtomicReference<String> trackCatalogLookup() throws SQLException {
        var boundTable = new AtomicReference<String>();
        doAnswer(call -> {
            boundTable.set(call.getArgument(1));
            return null;
        }).when(tableStatement).setString(eq(2), anyString());
        return boundTable;
    }

    @Test
    void correlatedPredicatesValidateBothPhysicalTablesOnceAndKeepOnlyTheOuterIdentity() throws Exception {
        var boundTable = trackCatalogLookup();
        when(tableRows.getString("table_comment")).thenAnswer(call ->
                MAIN_TABLE.equals(boundTable.get()) ? "收费项目" : "总账辅助表");
        columns("tenant_id", "item_id", "gntltr_id", "amount");
        var sql = EXISTS_OUTER + "(exists " + EXISTS_INNER + " or not (kci.amount < 0)) and not exists "
                + EXISTS_INNER.replace("select 1", "select *");

        var prepared = analyzer.prepare(sql, List.of("tenant_id", "item_id", "gntltr_id", "amount"),
                List.of("tenant_id", "item_id"), 50L);

        assertThat(prepared.analysis().sourceTableName()).isEqualTo(MAIN_TABLE);
        assertThat(prepared.analysis().sourceTableComment()).isEqualTo("收费项目");
        assertThat(prepared.analysis().candidateKeyColumns()).containsExactly("tenant_id", "item_id");
        assertThat(prepared.fields()).extracting("columnName").containsExactly("tenant_id", "item_id", "gntltr_id", "amount");
        assertThat(prepared.comparisonKey().columnNames()).containsExactly("tenant_id", "item_id");
        verify(tableStatement, times(2)).setString(1, "base_schema");
        verify(tableStatement).setString(2, MAIN_TABLE);
        verify(tableStatement).setString(2, AUX_TABLE);
        verify(connection).setReadOnly(true);
        verify(connection).setSchema("base_schema");
        verify(metadataService).inspectTables(connection, "base_schema", List.of(MAIN_TABLE), 5);
        verify(queryStatement).executeQuery();
    }

    @Test
    void allowsNotAroundParenthesizedWherePredicatesAndInfersOnlyOuterGroupingKeys() throws Exception {
        columns("tenant_id", "item_id", "total");
        var result = analyzer.analyze("select kci.tenant_id,kci.item_id,sum(kci.amount) as total from " + MAIN_TABLE
                + " kci where not (exists " + EXISTS_INNER + " or kci.amount < 0) group by kci.tenant_id,kci.item_id");
        assertThat(result.candidateKeyColumns()).containsExactly("tenant_id", "item_id");
        assertThat(result.resultColumns()).extracting("columnName").containsExactly("tenant_id", "item_id", "total");
    }

    @Test
    void requiresTheAuxiliaryRelationToExistAsAPhysicalTableInTheBaseSchema() throws Exception {
        var boundTable = trackCatalogLookup();
        when(tableRows.next()).thenAnswer(call -> MAIN_TABLE.equals(boundTable.get()));

        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + "exists " + EXISTS_INNER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(AUX_TABLE);
        var catalogSql = ArgumentCaptor.forClass(String.class);
        verify(connection, times(2)).prepareStatement(catalogSql.capture());
        assertThat(catalogSql.getAllValues()).allSatisfy(statement ->
                assertThat(statement).contains("relkind IN ('r', 'p')", "n.nspname = ?"));
        verifyNoInteractions(queryStatement);
    }

    @Test
    void permissionsFailureOnAuxiliaryTableUsesTheExistingSanitizedBaseError() throws Exception {
        var boundTable = trackCatalogLookup();
        when(tableStatement.executeQuery()).thenAnswer(call -> {
            if (AUX_TABLE.equals(boundTable.get())) throw new SQLException("private DB diagnostic", "42501");
            return tableRows;
        });
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + "exists " + EXISTS_INNER))
                .isInstanceOf(ReplayBaseDatabaseUnavailableException.class).hasMessageNotContaining("private DB diagnostic");
        verifyNoInteractions(queryStatement);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select count(*) from aux", "select 1, 2 from aux", "select aux.id from aux",
            "select aux.* from aux", "select * except (id) from aux", "select * replace (1 as id) from aux",
            "select 1 as constant from aux", "select distinct 1 from aux",
            "select 1 from public.aux", "select 1 from (select 1 from aux) x",
            "select 1 from aux x join outside_schema.other_aux y on x.id=y.id",
            "select 1 from aux where exists (select 1 from other_aux)",
            "select 1 from aux where id in (select id from other_aux)",
            "select 1 from aux group by id", "select 1 from aux having count(*)>0", "select 1 from aux order by id",
            "select 1 from aux limit 1", "select 1 from aux offset 1", "select 1 from aux fetch first 1 row only",
            "select 1 from aux for share", "select 1 into aux_copy from aux",
            "select 1 from aux union select 1 from other_aux", "with x as (select 1 from aux) select 1 from x",
            "select 1 from aux where id=?", "select 1 from aux where id=$1",
            "select 1 from aux where unsupported_fn(id)>0", "select 1 from aux where current_date=some_date",
            "select 1 from aux where cast(id as custom_type) is null"
    })
    void rejectsUnsupportedExistsClausesBeforeOpeningBaseConnection(String inner) {
        assertThatThrownBy(() -> analyzer.analyze(EXISTS_OUTER + "exists (" + inner + ")"))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select exists (select 1 from aux) as flag from acct_master",
            "select id from acct_master where case when exists (select 1 from aux) then true else false end",
            "select id from acct_master where coalesce(exists (select 1 from aux), false)",
            "select id from acct_master where id = any (select 1 from aux)",
            "select id from acct_master where id = all (select 1 from aux)",
            "select exists (select 1 from aux) as flag from acct_master where exists (select 1 from aux)",
            "select id from acct_master where exists (select 1 from aux) and id in (select 1 from aux)",
            "select id from acct_master group by id having exists (select 1 from aux)",
            "select id from acct_master order by exists (select 1 from aux)",
            "select a.id from acct_master a join outside_schema.other_table b on a.id=b.id",
            "select id from (select id from acct_master) a",
            "select (select id from other_table) as id from acct_master",
            "select id from acct_master where id in (select id from other_table)",
            "select id from acct_master union select id from other_table",
            "with a as (select id from acct_master) select id from a",
            "select row_number() over (order by id) as n from acct_master",
            "select id from acct_master offset 1",
            "select id from acct_master fetch first 1 rows only",
            "select id from acct_master where id=?",
            "select id from acct_master where id=$1",
            "select id into copied from acct_master",
            "select id from acct_master for update",
            "delete from acct_master",
            "select id from acct_master; select id from other_table",
            "select nextval('seq') as id from acct_master",
            "select unsafe_fn(id) as id from acct_master",
            "select public.round(id) as id from acct_master",
            "select current_timestamp as value from acct_master",
            "select current_user as value from acct_master",
            "select id from public.acct_master",
            "select sum(amount) from acct_master"
    })
    void rejectsUnsupportedQueriesBeforeOpeningBaseConnection(String sql) {
        assertThatThrownBy(() -> analyzer.analyze(sql)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @Test
    void acceptsCaseArithmeticAndPureBuiltInFunctions() throws Exception {
        columns("tenant_id", "amount_value");

        var result = analyzer.analyze("select tenant_id, case when amount > 0 then round(coalesce(amount,0),2) "
                + "else abs(amount) end as amount_value from acct_master where tenant_id in ('a','b') "
                + "order by tenant_id");

        assertThat(result.resultColumns()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 7, 10_000_000})
    void acceptsOuterIntegerLimitAndKeepsItInsideTheMetadataWrapper(long limit) throws Exception {
        var result = analyzer.analyze("select tenant_id, amount as \"Total_Amount\" from acct_master "
                + "order by tenant_id limit " + limit);

        assertThat(result.sql()).endsWith("LIMIT " + limit);
        verify(connection).prepareStatement("SELECT * FROM (\n" + result.sql() + "\n) result_q WHERE 1=0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"limit 0", "limit -1", "limit 1.5", "limit all", "limit null",
            "limit ?", "limit $1", "limit 10000001", "limit 9223372036854775808", "limit 1+1",
            "limit 1 offset 0", "offset 1", "fetch first 1 rows only"})
    void rejectsUnsupportedOuterLimitBeforeOpeningBaseConnection(String clause) {
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id from acct_master " + clause))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @Test
    void rejectsSqlAndLegacyLimitsTogetherBeforeOpeningBaseConnection() {
        assertThatThrownBy(() -> analyzer.prepare("select tenant_id from acct_master limit 5",
                List.of("tenant_id"), List.of("tenant_id"), 10L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不能同时");
        verifyNoInteractions(registry);
    }

    @Test
    void preparesLegacyLimitUsingExactCompositeResultLabelsWithoutOpeningBase() {
        String sql = "select tenant_id as \"TENANT_ID\", item_id as \"Item_Id\", sum(amount) as \"Total_Amount\" "
                + "from acct_master a where a.note='order by limit' and exists "
                + "(select 1 from aux x where x.id=a.item_id) group by tenant_id,item_id "
                + "having sum(amount)>0 order by sum(amount) desc";
        var request = new ReplayDbCompareCustomSqlDraftRequest(sql, 25L,
                List.of("item_id", "tenant_id"), List.of(
                new ReplayDbCompareSqlColumn("tenant_id", "TENANT_ID", "varchar", 1),
                new ReplayDbCompareSqlColumn("item_id", "Item_Id", "varchar", 2),
                new ReplayDbCompareSqlColumn("total_amount", "Total_Amount", "numeric", 3)));

        var result = analyzer.prepareDraft(request);

        assertThat(result.sourceTableName()).isEqualTo("acct_master");
        assertThat(result.sql().replaceAll("\\s+", " "))
                .contains("sum(amount) AS \"Total_Amount\"", "a.note = 'order by limit'", "EXISTS (", "x.id = a.item_id",
                        "GROUP BY tenant_id, item_id", "HAVING sum(amount) > 0")
                .endsWith("ORDER BY \"Item_Id\", \"TENANT_ID\" LIMIT 25")
                .doesNotContain("ORDER BY sum(amount)");
        verifyNoInteractions(registry, metadataService);
    }

    @Test
    void preparesSqlWithoutLegacyLimitWithoutInventingAnOrderOrLosingItsOwnLimit() {
        var result = analyzer.prepareDraft(new ReplayDbCompareCustomSqlDraftRequest(
                "select tenant_id from acct_master order by tenant_id desc limit 7;", null, null, null));

        assertThat(result.sql().replaceAll("\\s+", " ")).endsWith("ORDER BY tenant_id DESC LIMIT 7");
        assertThat(result.sourceTableName()).isEqualTo("acct_master");
        verifyNoInteractions(registry, metadataService);
    }

    @Test
    void refusesToOverwriteAnExistingSqlLimitWithTheLegacyLimit() {
        assertThatThrownBy(() -> analyzer.prepareDraft(new ReplayDbCompareCustomSqlDraftRequest(
                "select tenant_id from acct_master order by tenant_id desc limit 7", 25L,
                List.of("tenant_id"), List.of(new ReplayDbCompareSqlColumn("tenant_id", "tenant_id", "varchar", 1)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已有 LIMIT");
        verifyNoInteractions(registry, metadataService);
    }

    @Test
    void refusesToChangeDistinctOnRowSelectionWhenFoldingTheLegacyOrder() {
        assertThatThrownBy(() -> analyzer.prepareDraft(new ReplayDbCompareCustomSqlDraftRequest(
                "select distinct on (tenant_id) tenant_id, item_id from acct_master "
                        + "order by tenant_id, item_id desc", 25L, List.of("tenant_id", "item_id"), List.of(
                new ReplayDbCompareSqlColumn("tenant_id", "tenant_id", "varchar", 1),
                new ReplayDbCompareSqlColumn("item_id", "item_id", "varchar", 2)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DISTINCT ON");
        verifyNoInteractions(registry, metadataService);
    }

    @Test
    void refusesUnreliableLegacyOrderingMetadataAndInvalidLimitsWithoutOpeningBase() {
        String sql = "select tenant_id from acct_master";
        var columns = List.of(new ReplayDbCompareSqlColumn("tenant_id", "TENANT_ID", "varchar", 1));
        var invalid = List.of(
                new ReplayDbCompareCustomSqlDraftRequest(sql, 0L, List.of("tenant_id"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, -1L, List.of("tenant_id"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 10_000_001L, List.of("tenant_id"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of(), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("tenant_id", "tenant_id"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("other_id"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("tenant_id;select"), columns),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("tenant_id"), List.of()),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("tenant_id"), List.of(
                        new ReplayDbCompareSqlColumn("tenant_id", "Other_Id", "varchar", 1))),
                new ReplayDbCompareCustomSqlDraftRequest(sql, 5L, List.of("tenant_id"), List.of(
                        columns.get(0), new ReplayDbCompareSqlColumn("tenant_id", "tenant_id", "varchar", 2))));

        for (var request : invalid) {
            assertThatThrownBy(() -> analyzer.prepareDraft(request)).isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(registry, metadataService);
    }

    @Test
    void rejectsAGlobalAggregateWithoutAnyMatchingKeyName() throws Exception {
        columns("result_key", "total_amount");
        assertThatThrownBy(() -> analyzer.prepare(
                "select 'ALL' as result_key, sum(amount) as total_amount from acct_master",
                List.of("result_key", "total_amount"), List.of("result_key"), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select amount from acct_master",
            "select tenant_id+0 as amount from acct_master",
            "select amount from acct_master where exists (select 1 from aux where tenant_id=1)"
    })
    void rejectsResultsWhoseFieldNamesDoNotContainACompleteSourceKey(String sql) throws Exception {
        columns("amount");
        assertThatThrownBy(() -> analyzer.analyze(sql))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
    }

    @Test
    void rejectsArbitraryResultKeyEvenWhenTheSourceKeyIsProjected() {
        assertThatThrownBy(() -> analyzer.prepare("select tenant_id, amount as \"Total_Amount\" from acct_master",
                List.of("tenant_id", "total_amount"), List.of("total_amount"), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
    }

    @Test
    void suggestsAndAcceptsAnEntireUniqueIndexByResultFieldNames() throws Exception {
        var sourceColumns = List.of(new ReplayBaseColumnOption("tenant_id", "租户", 1, true),
                new ReplayBaseColumnOption("external_id", "外部标识", 2, false),
                new ReplayBaseColumnOption("amount", "金额", 3, false));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", null,
                        sourceColumns, List.of(new ReplayBaseKeyOption("source_pkey", "PRIMARY_KEY", List.of("tenant_id")),
                        new ReplayBaseKeyOption("external_uidx", "UNIQUE_INDEX", List.of("external_id"))))));
        columns("External_ID", "amount");
        var prepared = analyzer.prepare("select a.external_id as \"External_ID\",a.amount from acct_master a",
                List.of("amount", "external_id"), List.of("external_id"), null);
        assertThat(prepared.analysis().candidateKeyColumns()).containsExactly("external_id");
        assertThat(prepared.analysis().keyOptions()).extracting("indexName").containsExactly("external_uidx");
        assertThat(prepared.comparisonKey().columnNames()).containsExactly("external_id");
    }

    @Test
    void allowsAConstantWithThePrimaryKeyLabelForNewAndStoredGlobalAggregates() throws Exception {
        columns("tenant_id", "total");
        String sql = "select 'ALL' as tenant_id,sum(amount) as total from acct_master";
        var fields = List.of("tenant_id", "total");
        var keys = List.of("tenant_id");
        assertThat(analyzer.prepare(sql, fields, keys, null).comparisonKey().columnNames()).containsExactly("tenant_id");
        var prepared = analyzer.prepareStored(new ReplayDbCompareCustomSql(sql, "acct_master", List.of()),
                fields, keys, null);
        assertThat(prepared.comparisonKey().columnNames()).containsExactly("tenant_id");
    }

    @Test
    void aggregateAliasesCompleteTheFourColumnPrimaryKeyWithoutChangingTheGrouping() throws Exception {
        var key = List.of("lglpern_cd", "loan_duebill_cd", "crn_perds", "crn_sb_perds");
        var table = new ReplayBaseMetadataSnapshot(true, "klnb_instmt", null, List.of(
                new ReplayBaseColumnOption("lglpern_cd", null, 1, true),
                new ReplayBaseColumnOption("loan_duebill_cd", null, 2, true),
                new ReplayBaseColumnOption("crn_perds", null, 3, true),
                new ReplayBaseColumnOption("crn_sb_perds", null, 4, true),
                new ReplayBaseColumnOption("inl_pnamt", null, 5, false),
                new ReplayBaseColumnOption("crn_stcd", null, 6, false)),
                List.of(new ReplayBaseKeyOption("instmt_pk", "PRIMARY_KEY", key)));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("klnb_instmt", table));
        String sql = """
                SELECT lglpern_cd, loan_duebill_cd, MAX(crn_perds) AS crn_perds,
                       MAX(crn_sb_perds) AS "CRN_SB_PERDS", SUM(inl_pnamt) AS inl_pnamt
                FROM klnb_instmt ki
                WHERE crn_stcd <> '5' AND EXISTS (SELECT 1 FROM klnb_instmt kit
                    WHERE kit.crn_sb_perds='1001' AND kit.loan_duebill_cd=ki.loan_duebill_cd
                      AND kit.crn_perds=ki.crn_perds)
                GROUP BY loan_duebill_cd, lglpern_cd
                """;
        columns("lglpern_cd", "loan_duebill_cd", "crn_perds", "CRN_SB_PERDS", "inl_pnamt");
        var fields = List.of("lglpern_cd", "loan_duebill_cd", "crn_perds", "crn_sb_perds", "inl_pnamt");
        var prepared = analyzer.prepare(sql, fields, key, null);
        assertThat(prepared.analysis().keyOptions()).extracting("indexName").containsExactly("instmt_pk");
        assertThat(prepared.comparisonKey().columnNames()).isEqualTo(key);
        assertThat(analyzer.prepareStored(prepared.definition(), fields, key, null).comparisonKey().columnNames())
                .isEqualTo(key);
        columns("lglpern_cd", "loan_duebill_cd", "crn_perds", "last_subperiod", "inl_pnamt");
        assertThatThrownBy(() -> analyzer.analyze(sql.replace("CRN_SB_PERDS", "last_subperiod")))
                .hasMessageContaining("主键缺少 crn_sb_perds").hasMessageNotContaining("缺少 crn_perds");
    }

    @Test
    void returnsEveryCompleteMatchingIndexForTheUserToChoose() throws Exception {
        var options = List.of(new ReplayBaseKeyOption("source_pkey", "PRIMARY_KEY", List.of("tenant_id")),
                new ReplayBaseKeyOption("external_uidx", "UNIQUE_INDEX", List.of("item_id")));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", null,
                        List.of(new ReplayBaseColumnOption("tenant_id", null, 1, true),
                                new ReplayBaseColumnOption("item_id", null, 2, false),
                                new ReplayBaseColumnOption("amount", null, 3, false)), options)));
        columns("tenant_id", "item_id", "amount");
        var result = analyzer.analyze("select tenant_id,item_id,amount from acct_master");
        assertThat(result.keyOptions()).isEqualTo(options);
    }

    @Test
    void rejectsPartialCompositeKeyInTheOuterProjectionOrResultKeySelection() throws Exception {
        columns("tenant_id", "amount");
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id,amount from " + MAIN_TABLE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
        columns("tenant_id", "item_id", "amount");
        assertThatThrownBy(() -> analyzer.prepare("select tenant_id,item_id,amount from " + MAIN_TABLE,
                List.of("tenant_id", "item_id", "amount"), List.of("tenant_id"), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
    }

    @Test
    void refusesSourcesWithoutAnEligibleIndexBeforeOutputMetadata() throws Exception {
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", new ReplayBaseMetadataSnapshot(true, "acct_master", null, List.of())));
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id from acct_master"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("主键或唯一索引");
        verifyNoInteractions(queryStatement);
    }

    @Test
    void hidesIndexMetadataPermissionFailureAndDoesNotResolveOutputColumns() throws Exception {
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenThrow(new SQLException("private index permission diagnostic", "42501"));
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id from acct_master"))
                .isInstanceOf(ReplayBaseDatabaseUnavailableException.class)
                .hasMessageNotContaining("private index permission diagnostic");
        verifyNoInteractions(queryStatement);
    }

    @Test
    void rejectsUtf8OversizeSqlBeforeDatabaseAccess() {
        String sql = "select '" + "中".repeat(22_000) + "' as result_key from acct_master";
        assertThatThrownBy(() -> analyzer.analyze(sql)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    @Test
    void rejectsCaseFoldDuplicateResultAliases() throws Exception {
        columns("value", "VALUE");
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id as value, amount as \"VALUE\" from acct_master"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复");
    }

    @ParameterizedTest
    @ValueSource(strings = {"中文列", "1value", "bad-name"})
    void rejectsAliasesThatCannotBeImported(String label) throws Exception {
        columns(label);
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id as \"" + label + "\" from acct_master"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOverlongResultAliases() throws Exception {
        columns("a".repeat(101));
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id as \"" + "a".repeat(101) + "\" from acct_master"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresNonemptyUniqueSelectedFieldsAndResultKeys() {
        String sql = "select tenant_id, sum(amount) as \"Total_Amount\" from acct_master group by tenant_id";
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of(), List.of("tenant_id"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("tenant_id"), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("tenant_id", "TENANT_ID"), List.of("tenant_id"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("total_amount"), List.of("tenant_id"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("missing"), List.of("missing"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("tenant_id"), List.of("tenant_id", "TENANT_ID"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void usesExistingCompareLimitValidation() {
        assertThatThrownBy(() -> analyzer.prepare("select tenant_id, amount as \"Total_Amount\" from acct_master",
                List.of("tenant_id"), List.of("tenant_id"), 0L))
                .isInstanceOf(ReplayDatabaseComparisonScopeException.class);
    }

    @Test
    void hidesDatabaseConnectionFailureDetails() throws Exception {
        when(registry.requireDataSource().getConnection()).thenThrow(new SQLException("secret jdbc password", "08001"));
        assertThatThrownBy(() -> analyzer.analyze("select id from acct_master"))
                .isInstanceOf(ReplayBaseDatabaseUnavailableException.class)
                .hasMessageNotContaining("password");
    }

    @Test
    void reportsInvalidDatabaseGroupingAsInputError() throws Exception {
        when(queryStatement.executeQuery()).thenThrow(new SQLException("invalid grouping", "42803"));
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id, sum(amount) as total_amount from acct_master"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reportsInvalidTypedLiteralAsInputError() throws Exception {
        when(queryStatement.executeQuery()).thenThrow(new SQLException("invalid date", "22007"));
        assertThatThrownBy(() -> analyzer.analyze("select to_date('bad','YYYYMMDD') as value from acct_master"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesDifferentFirstTablesBeforeEvenLookingUpTheirColumns() {
        String source = "select tenant_id,amount from acct_master";
        String target = "select acct_master.tenant_id,acct_master.amount from acct_archive acct_master";
        assertThatThrownBy(() -> analyzer.analyzePair(source, target))
                .hasMessageContaining("主表不一致").hasMessageContaining("acct_master").hasMessageContaining("acct_archive");
        assertThatThrownBy(() -> analyzer.prepare(source, target, List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("主表不一致");
        verifyNoInteractions(registry);
    }

    @Test
    void checksEveryResultNameBeforeApplyingTheUsersFieldSelection() throws Exception {
        columns("tenant_id", "balance");
        mockTargetQuery("acct_master t", List.of("tenant_id", "other"), "numeric");
        String source = "select tenant_id, amount as balance from acct_master";
        String target = "select t.tenant_id, t.item_id as other from acct_master t";
        assertThatThrownBy(() -> analyzer.analyzePair(source, target))
                .hasMessageContaining("查询字段不一致").hasMessageContaining("balance").hasMessageContaining("other");
        assertThatThrownBy(() -> analyzer.prepare(source, target, List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("查询字段不一致");
    }

    @Test
    void allowsReorderedCaseInsensitiveAliasesForDifferentOrdinaryColumnsButChecksTheirTypes() throws Exception {
        columns("tenant_id", "Balance");
        var targetColumns = mockTargetQuery("acct_master t", List.of("balance", "TENANT_ID"), "decimal");
        String source = "select tenant_id,amount as \"Balance\" from acct_master";
        String target = "select t.item_id as balance,t.tenant_id from acct_master t";
        var result = analyzer.prepare(source, target, List.of("tenant_id", "balance"), List.of("tenant_id"), null);
        assertThat(result.fields()).extracting("columnName").containsExactly("tenant_id", "balance");
        assertThat(result.targetAnalysis().resultColumns()).extracting("columnLabel").containsExactly("balance", "TENANT_ID");
        when(targetColumns.getColumnTypeName(1)).thenReturn("text");
        assertThatThrownBy(() -> analyzer.analyzePair(source, target))
                .hasMessageContaining("类型").hasMessageContaining("balance");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a.amount", "a.tenant_id + 1", "'ALL'", "cast(a.tenant_id as int)"})
    void acceptsAValidExpressionOrOtherMainColumnWithThePrimaryKeyLabel(String projection) throws Exception {
        columns("tenant_id", "amount");
        String sql = "select " + projection + " as tenant_id,a.amount from acct_master a";
        assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
        assertThat(analyzer.prepare(sql, List.of("tenant_id"), List.of("tenant_id"), null)
                .comparisonKey().columnNames()).containsExactly("tenant_id");
    }

    @Test
    void aRenamedKeyIsOrdinaryAndCannotBeSelectedEvenWhenASpareUniqueIndexIsPresent() throws Exception {
        var table = new ReplayBaseMetadataSnapshot(true, "acct_master", null, List.of(
                new ReplayBaseColumnOption("tenant_id", null, 1, true),
                new ReplayBaseColumnOption("item_id", null, 2, false),
                new ReplayBaseColumnOption("amount", null, 3, false)), List.of(
                new ReplayBaseKeyOption("pk", "PRIMARY_KEY", List.of("tenant_id")),
                new ReplayBaseKeyOption("item_uk", "UNIQUE_INDEX", List.of("item_id")),
                new ReplayBaseKeyOption("amount_idx", "INDEX", List.of("amount"))));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", table));
        columns("a1", "item_id", "amount");
        String sql = "select tenant_id as a1,item_id,amount from acct_master";
        assertThat(analyzer.analyzePair(sql, sql).keyOptions()).extracting("indexName").containsExactly("item_uk");
        var fields = List.of("a1", "item_id", "amount");
        assertThat(analyzer.prepare(sql, sql, fields, List.of("item_id"), null).comparisonKey().columnNames())
                .containsExactly("item_id");
        for (String key : List.of("a1", "amount")) {
            assertThatThrownBy(() -> analyzer.prepare(sql, sql, fields, List.of(key), null))
                    .hasMessageContaining("主键或唯一索引");
        }
    }

    @Test
    void extractDateUnitIsSyntaxButTheDateExpressionStillRequiresMainTableFields() throws Exception {
        columns("tenant_id", "year_no");
        var query = "select tenant_id, extract(year from date '2026-01-01') as year_no from acct_master";
        assertThat(analyzer.analyze(query).resultColumns()).extracting("columnName")
                .containsExactly("tenant_id", "year_no");
        assertThatThrownBy(() -> analyzer.analyze(
                "select tenant_id,extract(year from missing_date) as year_no from acct_master"))
                .hasMessageContaining("missing_date");
    }

    @ParameterizedTest
    @ValueSource(strings = {"d.label", "label", "upper(d.label)", "case when d.account_id>0 then a.amount else 0 end",
            "extract(year from to_date(d.label,'YYYY-MM-DD'))"})
    void joinsCannotLeakAnAuxiliaryColumnIntoAnOrdinaryResult(String expression) throws Exception {
        joinedMetadata("label", "text");
        columns("tenant_id", "memo");
        String sql = "select a.tenant_id,"+expression+" as memo from acct_master a join details d on a.tenant_id=d.account_id";
        assertThatThrownBy(() -> analyzer.analyze(sql)).hasMessageContaining("首表");
        assertThatThrownBy(() -> analyzer.prepare(sql, List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("首表");
    }

    @Test
    void checksThePlanOnTheTargetAndRedactsDatabaseDetailsBeforeSaving() throws Exception {
        columns("tenant_id", "amount");
        String source = "select tenant_id, amount from acct_master";
        String target = source + " where amount > 20";
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.argThat(sql ->
                sql != null && sql.startsWith("EXPLAIN ") && sql.contains("20"))))
                .thenThrow(new SQLException("sensitive text jdbc:postgresql://internal secret=hidden", "42703"));
        assertThatThrownBy(() -> analyzer.prepare(source, target, List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("目标").hasMessageContaining("EXPLAIN").hasMessageContaining("字段")
                .hasMessageContaining("42703")
                .hasMessageNotContaining("jdbc:").hasMessageNotContaining("hidden").hasMessageNotContaining("sensitive");
    }

    @Test
    void explainReportsTheDatabaseReasonForGroupingErrorsWithoutExposingBusinessSql() throws Exception {
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.startsWith("EXPLAIN ")))
                .thenThrow(new SQLException("internal details\nSELECT secret FROM acct_master", "42803"));
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id, sum(amount) as total from acct_master"))
                .hasMessageContaining("EXPLAIN").hasMessageContaining("42803").hasMessageContaining("GROUP BY")
                .hasMessageNotContaining("internal").hasMessageNotContaining("secret");
    }

    @Test
    void bothSidesCanUseDifferentExpressionsToCoverThePrimaryAndUniqueKeys() throws Exception {
        var options = List.of(new ReplayBaseKeyOption("tenant_pk", "PRIMARY_KEY", List.of("tenant_id")),
                new ReplayBaseKeyOption("item_uk", "UNIQUE_INDEX", List.of("item_id")));
        var table = new ReplayBaseMetadataSnapshot(true, "acct_master", null, List.of(
                new ReplayBaseColumnOption("tenant_id", null, 1, true),
                new ReplayBaseColumnOption("item_id", null, 2, false),
                new ReplayBaseColumnOption("amount", null, 3, false)), options);
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", table));
        columns("tenant_id", "item_id");
        String source = "select tenant_id,amount as item_id from acct_master";
        String target = "select coalesce(tenant_id,0) as tenant_id,item_id from acct_master";
        assertThat(analyzer.analyzePair(source, target).keyOptions()).isEqualTo(options);
        var fields = List.of("tenant_id", "item_id");
        for (var key : List.of(List.of("tenant_id"), List.of("item_id"))) {
            var prepared = analyzer.prepare(source, target, fields, key, null);
            assertThat(analyzer.prepareStored(prepared.definition(), fields, key, null)
                    .comparisonKey().columnNames()).isEqualTo(key);
        }
    }

    @Test
    void preservesDifferentTablesAndAliasedKeysOnlyForStoredPairs() throws Exception {
        columns("source_only", "Id", "Amount");
        var targetColumns = mockTargetQuery("ccbs_accounts", List.of("amount", "ID", "target_only"), "numeric");
        when(targetColumns.getColumnTypeName(1)).thenReturn("decimal");
        var targetIndex = new ReplayBaseKeyOption("target_uidx", "UNIQUE_INDEX", List.of("old_id"));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), eq(List.of("ccbs_accounts")), eq(5)))
                .thenReturn(Map.of("ccbs_accounts", new ReplayBaseMetadataSnapshot(true, "ccbs_accounts", null,
                        List.of(new ReplayBaseColumnOption("old_id", null, 1, false)), List.of(targetIndex))));

        String source = "select amount as source_only, a.tenant_id as \"Id\", amount as \"Amount\" from acct_master a";
        String target = "select amount, old_id as \"ID\", amount as target_only from ccbs_accounts";
        var saved = new ReplayDbCompareCustomSql(source, "acct_master", snapshot("source_only", "Id", "Amount"),
                target, "ccbs_accounts", snapshot("amount", "ID", "target_only"));
        assertThatThrownBy(() -> analyzer.prepare(source, target, List.of("id", "amount"), List.of("id"), null))
                .hasMessageContaining("主表不一致");
        var prepared = analyzer.prepareStored(saved, List.of("id", "amount"), List.of("id"), null);

        assertThat(prepared.fields()).extracting("columnName").containsExactly("id", "amount");
        assertThat(prepared.fields()).extracting("ordinalPosition").containsExactly(2, 3);
        assertThat(prepared.definition().resultColumns()).extracting("columnLabel")
                .containsExactly("source_only", "Id", "Amount");
        assertThat(prepared.definition().targetResultColumns()).extracting("columnLabel")
                .containsExactly("amount", "ID", "target_only");
        assertThat(prepared.definition().targetTableName()).isEqualTo("ccbs_accounts");
        assertThat(prepared.comparisonKey().columnNames()).containsExactly("id");
        assertThatThrownBy(() -> analyzer.prepareStored(saved, List.of("id", "source_only"), List.of("id"), null))
                .hasMessageContaining("目标").hasMessageContaining("source_only");
        when(targetColumns.getColumnTypeName(1)).thenReturn("text");
        assertThatThrownBy(() -> analyzer.prepareStored(saved, List.of("id", "amount"), List.of("id"), null))
                .hasMessageContaining("amount").hasMessageContaining("类型");
    }

    @Test
    void rejectsIncompleteDualResultKeysAndLabelsTheFailingSide() throws Exception {
        columns("tenant_id", "item_id", "amount");
        String source = "select tenant_id, item_id, amount from acct_master";
        mockTargetQuery("acct_master t", List.of("other_id", "item_id", "amount"), "numeric");
        assertThatThrownBy(() -> analyzer.prepare(source,
                "select t.tenant_id as other_id, t.item_id, t.amount from acct_master t",
                List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("目标").hasMessageContaining("主键");
        assertThatThrownBy(() -> analyzer.prepare(source,
                "select tenant_id, item_id, amount from " + MAIN_TABLE,
                List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("主表不一致").hasMessageContaining(MAIN_TABLE);
        assertThatThrownBy(() -> analyzer.prepare(source, " ", List.of("tenant_id"), List.of("tenant_id"), null))
                .hasMessageContaining("目标").hasMessageContaining("空");
    }

    private static final String GROUPED_JOIN = """
            from acct_master a
            left join (
                select f.account_id, sum(f.amount) as delta
                from details f where f.amount > 0 group by f.account_id
            ) g on a.tenant_id = g.account_id
            """;

    @Test
    void groupedAdjustmentsAndNotExistsPreserveTheFirstTableAndItsDirectKey() throws Exception {
        joinedMetadata("amount", "integer");
        columns("tenant_id", "amount");
        String sql = "select a.tenant_id as tenant_id, (a.amount + coalesce(g.delta, 0)) as amount "
                + GROUPED_JOIN + """
                where not exists (select 1 from extra b where b.tenant_id=a.tenant_id)
                  and not exists (select 1 from extra c where c.tenant_id=a.tenant_id and c.tenant_id=1)
                  and not exists (select 1 from other d where d.tenant_id=a.tenant_id)
                  and not exists (select 1 from payments e where e.tenant_id=a.tenant_id)""";
        var analysis = analyzer.analyze(sql + ";");
        assertThat(analysis.sourceTableName()).isEqualTo("acct_master");
        assertThat(analysis.sql()).isEqualTo(sql);
        assertThat(analysis.candidateKeyColumns()).containsExactly("tenant_id");
        assertThat(analysis.resultColumns()).extracting("columnName").containsExactly("tenant_id", "amount");
        var names = ArgumentCaptor.forClass(String.class);
        verify(tableStatement, times(5)).setString(eq(2), names.capture());
        assertThat(names.getAllValues()).containsExactly("acct_master", "details", "extra", "other", "payments");
        var fields = List.of("tenant_id", "amount");
        var keys = List.of("tenant_id");
        var pair = analyzer.prepare(sql, "select tenant_id,amount from acct_master", fields, keys, null);
        assertThat(pair.comparisonKey().columnNames()).isEqualTo(keys);
        var stored = new ReplayDbCompareCustomSql(sql, "acct_master", analysis.resultColumns());
        assertThat(analyzer.prepareStored(stored, fields, keys, null).analysis().sql()).isEqualTo(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sum(f.amount)", "avg(f.amount)", "max(f.amount)", "min(f.amount)", "count(*)"})
    void groupedAliasIsVisibleButUnprojectedDetailColumnsAreNot(String aggregate) throws Exception {
        joinedMetadata("tenant_id", "integer");
        columns("tenant_id", "amount");
        String sql = "select tenant_id, a.amount + g.delta as amount "
                + GROUPED_JOIN.replace("left join", "inner join").replace("sum(f.amount)", aggregate);
        assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
        String collision = sql.replace("select f.account_id", "select f.account_id as tenant_id")
                .replace("g.account_id", "g.tenant_id");
        assertThatThrownBy(() -> analyzer.analyze(collision)).hasMessageContaining("首表");
    }

    @ParameterizedTest
    @ValueSource(strings = {"g.delta", "coalesce(g.delta,0)", "a.amount + g.account_id", "a.amount + g.amount",
            "a.amount + g.missing", "a.amount + delta", "g.*"})
    void onlyQualifiedGroupedTotalsCanParticipateInMainTableCalculations(String expression) throws Exception {
        joinedMetadata("amount", "integer");
        columns("tenant_id", "amount");
        assertThatThrownBy(() -> analyzer.analyze("select a.tenant_id," + expression + " as amount " + GROUPED_JOIN))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("首表");
    }

    @Test
    void groupedJoinChecksThePhysicalDetailTableBeforeExplainingTheQuery() throws Exception {
        var bound = trackCatalogLookup();
        when(tableRows.next()).thenAnswer(call -> !"details".equals(bound.get()));
        String sql = "select a.tenant_id, a.amount + g.delta as amount " + GROUPED_JOIN;
        assertThatThrownBy(() -> analyzer.analyze(sql)).hasMessageContaining("不存在来源表：details");
        verifyNoInteractions(metadataService, queryStatement);
    }

    @Test
    void groupedAliasesRespectQuotingAndDoNotExposeOtherGroupsKeys() throws Exception {
        joinedMetadata("amount", "integer");
        columns("tenant_id", "amount");
        String sql = """
                select a.tenant_id, coalesce("GroupA"."Delta",0) + a.amount + g2.num as amount
                from acct_master a join (
                    select f.account_id as ref, sum(f.amount) as "Delta" from details f group by f.account_id
                ) "GroupA" on "GroupA".ref=a.tenant_id
                left outer join (
                    select b.account_id, count(*) as num from details b group by b.account_id
                ) g2 on g2.account_id=a.tenant_id""";
        assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
        verify(tableStatement).setString(2, "details");
        assertThatThrownBy(() -> analyzer.analyze(sql.replace("g2.num", "g2.account_id")))
                .hasMessageContaining("首表");
        assertThatThrownBy(() -> analyzer.analyze(sql.replace("\"Delta\"", "delta").replace("g2.num", "g2.delta")))
                .hasMessageContaining("首表");
    }

    @Test
    void anInvalidStoredSelectionDoesNotReportAMissingKeyThatIsAlreadyReturned() throws Exception {
        joinedMetadata("amount", "integer");
        columns("tenant_id", "amount");
        String sql = "select a.tenant_id + g.delta as tenant_id,a.amount " + GROUPED_JOIN;
        var stored = new ReplayDbCompareCustomSql(sql, "acct_master", snapshot("tenant_id", "amount"));
        assertThatThrownBy(() -> analyzer.prepareStored(stored, List.of("tenant_id", "amount"), List.of("amount"), null))
                .hasMessageContaining("结果比对键").hasMessageNotContaining("主键缺少");
    }

    @Test
    void groupedCalculationCanCoverAKeyWithoutAuthorizingOtherTables() throws Exception {
        joinedMetadata("amount", "integer");
        columns("tenant_id", "amount");
        String sql = "select a.tenant_id + g.delta as tenant_id,a.amount " + GROUPED_JOIN;
        var fields = List.of("tenant_id", "amount");
        var keys = List.of("tenant_id");
        var saved = analyzer.prepare(sql, fields, keys, null).definition();
        assertThat(analyzer.prepareStored(saved, fields, keys, null).comparisonKey().columnNames()).isEqualTo(keys);
        var paired = analyzer.prepare(sql, "select tenant_id,amount from acct_master", fields, keys, null);
        assertThat(analyzer.prepareStored(paired.definition(), fields, keys, null).comparisonKey().columnNames())
                .isEqualTo(keys);
        assertThatThrownBy(() -> analyzer.analyze("select a.tenant_id, a.amount + g.delta + x.tenant_id as amount "
                + GROUPED_JOIN + "join extra x on x.tenant_id=a.tenant_id")).hasMessageContaining("首表");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select * from details", "select account_id,amount from details",
            "select account_id,sum(amount) from details group by account_id",
            "select account_id,sum(amount) as account_id from details group by account_id",
            "select account_id,sum(amount) as delta from other_schema.details group by account_id",
            "select account_id,sum(amount) as delta from details group by account_id limit 1",
            "select account_id,sum(amount) as delta from details group by account_id for update",
            "select account_id,sum(amount) as delta from details where amount=? group by account_id",
            "select account_id,sum(unsafe_fn(amount)) as delta from details group by account_id",
            "select account_id,sum(amount) over () as delta from details group by account_id",
            "select account_id,sum(amount) as delta from details where exists(select 1 from x) group by account_id",
            "select account_id,sum(amount) as delta from (select * from details) f group by account_id",
            "select account_id,sum(amount) as delta from details group by account_id union select 1,2"
    })
    void groupedJoinDoesNotAllowArbitrarySubqueriesOrUnsafeInnerClauses(String inner) {
        String sql = "select a.tenant_id from acct_master a left join (" + inner + ") g on a.tenant_id=g.account_id";
        assertThatThrownBy(() -> analyzer.analyze(sql)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(registry);
    }

    private void joinedMetadata(String detailKeyName, String detailKeyType) throws SQLException {
        var first = new ReplayBaseMetadataSnapshot(true, "acct_master", null, List.of(
                new ReplayBaseColumnOption("tenant_id", null, "integer", 1, true, 1),
                new ReplayBaseColumnOption("amount", null, "integer", 2, false, null)),
                List.of(new ReplayBaseKeyOption("acct_pk", "PRIMARY_KEY", List.of("tenant_id"))));
        var other = new ReplayBaseMetadataSnapshot(true, "details", null,
                List.of(new ReplayBaseColumnOption(detailKeyName, null, detailKeyType, 1, false, null),
                        new ReplayBaseColumnOption("account_id", null, "integer", 2, false, null)));
        var extra = new ReplayBaseMetadataSnapshot(true, "extra", null,
                List.of(new ReplayBaseColumnOption("tenant_id", null, "integer", 1, false, null)));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), anyCollection(), eq(5)))
                .thenReturn(Map.of("acct_master", first, "details", other, "extra", extra));
    }

    @ParameterizedTest
    @ValueSource(strings = {"exists", "not exists"})
    void usesOuterKeyLabelsWhenOnlyTheExistencePredicateJoinsTables(String predicate) throws Exception {
        String tail = " from acct_master a where " + predicate
                + " (select 1 from details d join extra e on e.item_id=d.item_id where d.account_id=a.tenant_id)";
        columns("tenant_id");
        assertThat(analyzer.analyze("select a.amount as tenant_id" + tail).candidateKeyColumns())
                .containsExactly("tenant_id");
        columns("result_id");
        assertThatThrownBy(() -> analyzer.prepare("select a.tenant_id as result_id" + tail, List.of("result_id"),
                List.of("result_id"), null)).hasMessageContaining("主键缺少 tenant_id");
        columns("tenant_id", "result_id");
        assertThat(analyzer.prepare("select a.tenant_id,a.tenant_id as result_id" + tail,
                List.of("tenant_id", "result_id"), List.of("tenant_id"), null).comparisonKey().columnNames())
                .containsExactly("tenant_id");
    }

    @Test
    void preservesTheConfiguredAliasOfARepeatedMainKeyProjection() throws Exception {
        joinedMetadata("detail_label", "text");
        columns("other_id", "record_id", "detail_label");
        String sql = "select a.tenant_id as other_id, a.tenant_id as record_id, d.detail_label "
                + "from acct_master a join details d on a.tenant_id=d.account_id";
        assertThatThrownBy(() -> analyzer.analyze(sql)).hasMessageContaining("首表");
        var saved = new ReplayDbCompareCustomSql(sql, "acct_master", snapshot("other_id", "record_id", "detail_label"));
        var result = analyzer.prepareStored(saved, List.of("record_id", "detail_label"), List.of("record_id"), null);
        assertThat(result.comparisonKey().columnNames()).containsExactly("record_id");
    }

    @Test
    void usesOnlyTheFirstOuterOccurrenceForJoinedKeysIncludingSelfJoins() throws Exception {
        columns("tenant_id", "parent_value");
        var sql = "select a.tenant_id, a.amount as parent_value "
                + "from acct_master a join acct_master p on p.item_id=a.item_id";
        assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
        assertThat(analyzer.prepare(sql, sql, List.of("tenant_id", "parent_value"), List.of("tenant_id"), null)
                .comparisonKey().columnNames()).containsExactly("tenant_id");
        assertThatThrownBy(() -> analyzer.analyze(sql.replace("a.amount", "p.amount"))).hasMessageContaining("首表");
        assertThat(analyzer.analyzePair(sql, sql.replace("a.tenant_id", "a.amount + 1 as tenant_id"))
                .keyOptions()).extracting("columnNames").containsExactly(List.of("tenant_id"));
        for (String other : List.of("p.tenant_id", "p.item_id")) {
            String wrong = "select " + other + " as tenant_id, a.amount as parent_value "
                    + "from acct_master a join acct_master p on p.item_id=a.item_id";
            assertThatThrownBy(() -> analyzer.analyze(wrong)).hasMessageContaining("首表");
            assertThatThrownBy(() -> analyzer.analyzePair(sql, wrong)).hasMessageContaining("目标库");
        }
    }

    @Test
    void disallowsAJoinedTablesColumnMasqueradingAsTheFirstTablesKey() throws Exception {
        joinedMetadata("detail_id", "integer");
        columns("tenant_id");
        String from = " from acct_master a join details d on a.tenant_id=d.account_id";
        assertThat(analyzer.analyze("select a.amount as tenant_id" + from).candidateKeyColumns())
                .containsExactly("tenant_id");
        for (String projection : List.of("d.detail_id as tenant_id", "detail_id as tenant_id")) {
            String sql = "select " + projection + from;
            assertThatThrownBy(() -> analyzer.prepare(sql, List.of("tenant_id"), List.of("tenant_id"), null))
                    .hasMessageContaining("首表");
        }
        columns("tenant_id", "amount");
        assertThat(analyzer.analyze("select a.*" + from).candidateKeyColumns()).containsExactly("tenant_id");
        assertThat(analyzer.analyze("select tenant_id, a.amount" + from).candidateKeyColumns()).containsExactly("tenant_id");
        joinedMetadata("tenant_id", "integer");
        columns("tenant_id", "account_id");
        assertThatThrownBy(() -> analyzer.analyze("select d.*" + from)).hasMessageContaining("首表");
    }

    @Test
    void followsUsingColumnProvenanceForBareColumnsAndUnqualifiedStars() throws Exception {
        joinedMetadata("tenant_id", "integer");
        columns("tenant_id", "amount");
        for (String projection : List.of("tenant_id, a.amount", "*")) {
            for (String join : List.of("inner join", "left join")) {
                String sql = "select " + projection + " from acct_master a " + join + " details d using (tenant_id)";
                if (projection.equals("*")) {
                    assertThatThrownBy(() -> analyzer.analyze(sql)).hasMessageContaining("首表");
                    var saved = new ReplayDbCompareCustomSql(sql, "acct_master", snapshot("tenant_id", "amount"));
                    assertThat(analyzer.prepareStored(saved, List.of("tenant_id"), List.of("tenant_id"), null)
                            .comparisonKey().columnNames()).containsExactly("tenant_id");
                } else {
                    assertThat(analyzer.analyze(sql).candidateKeyColumns()).containsExactly("tenant_id");
                }
            }
            for (String join : List.of("right join", "full join")) {
                String sql = "select " + projection + " from acct_master a " + join + " details d using (tenant_id)";
                assertThatThrownBy(() -> analyzer.analyze(sql)).hasMessageContaining("首表");
                assertThatThrownBy(() -> analyzer.analyze(sql + " left join extra e using (tenant_id)"))
                        .hasMessageContaining("首表");
            }
        }
        assertThat(analyzer.analyze("select a.tenant_id, a.amount from acct_master a full join details d "
                + "using (tenant_id)").candidateKeyColumns()).containsExactly("tenant_id");
        joinedMetadata("tenant_id", "bigint");
        assertThatThrownBy(() -> analyzer.analyze("select tenant_id, amount from acct_master "
                + "join details using (tenant_id)")).hasMessageContaining("首表");
    }

    @Test
    void tracesImplicitNaturalColumnsLikeUsingAndHonorsQualifiedSourceKeys() throws Exception {
        joinedMetadata("tenant_id", "integer");
        columns("tenant_id");
        for (String join : List.of("natural join", "natural inner join", "natural left join")) {
            assertThat(analyzer.analyze("select tenant_id from acct_master " + join + " details")
                    .candidateKeyColumns()).containsExactly("tenant_id");
        }
        for (String join : List.of("natural right join", "natural full join")) {
            String sql = " from acct_master a " + join + " details d";
            assertThatThrownBy(() -> analyzer.analyze("select tenant_id" + sql)).hasMessageContaining("首表");
            assertThat(analyzer.analyze("select a.tenant_id" + sql).candidateKeyColumns()).containsExactly("tenant_id");
        }
    }

    @Test
    void alignsRepeatedCompositeKeyProjectionsEvenWhenTheFirstAliasLeadsToTheWrongKeyComponent() throws Exception {
        // Both keys have two components. x and y target the same component, so the source must use z + y.
        columns("x", "z", "y", "source_only");
        mockTargetQuery("ccbs_accounts", List.of("x", "z", "y"), "numeric");
        var targetIndex = new ReplayBaseKeyOption("target_unique", "UNIQUE_INDEX", List.of("first_id", "last_id"));
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), eq(List.of("ccbs_accounts")), eq(5)))
                .thenReturn(Map.of("ccbs_accounts", new ReplayBaseMetadataSnapshot(true, "ccbs_accounts", null,
                        List.of(), List.of(targetIndex))));
        String source = "select tenant_id as x, tenant_id as z, item_id as y, item_id as source_only from " + MAIN_TABLE;
        String target = "select first_id as x, last_id as z, first_id as y from ccbs_accounts";
        var saved = new ReplayDbCompareCustomSql(source, MAIN_TABLE, snapshot("x", "z", "y", "source_only"),
                target, "ccbs_accounts", snapshot("x", "z", "y"));
        var result = analyzer.prepareStored(saved, List.of("x", "z", "y"), List.of("z", "y"), null);
        assertThat(result.comparisonKey().columnNames()).containsExactly("z", "y");
    }

    @Test
    void resolvesQualifiedStarsAndPrefersAPrimaryKeyOverOtherCommonUniqueIndexes() throws Exception {
        columns("tenant_id", "item_id", "amount");
        var indexes = List.of(new ReplayBaseKeyOption("item_uidx", "UNIQUE_INDEX", List.of("item_id")),
                new ReplayBaseKeyOption("ordinary", "INDEX", List.of("amount")),
                new ReplayBaseKeyOption("tenant_backing_idx", "UNIQUE_INDEX", List.of("tenant_id")),
                new ReplayBaseKeyOption("tenant_pk", "PRIMARY_KEY", List.of("tenant_id")));
        var tableColumns = List.of(new ReplayBaseColumnOption("tenant_id", null, 1, true),
                new ReplayBaseColumnOption("item_id", null, 2, false), new ReplayBaseColumnOption("amount", null, 3, false));
        var table = new ReplayBaseMetadataSnapshot(true, "acct_master", null, tableColumns, indexes);
        when(metadataService.inspectTables(eq(connection), eq("base_schema"), eq(List.of("acct_master")), eq(5)))
                .thenReturn(Map.of("acct_master", table));
        var result = analyzer.analyzePair("select a.* from acct_master a", "select * from acct_master");
        assertThat(result.keyOptions()).extracting("indexName").containsExactly("tenant_pk", "item_uidx");
        assertThat(analyzer.prepare("select a.* from acct_master a", "select * from acct_master",
                List.of("tenant_id", "item_id"), List.of("item_id"), null).comparisonKey().columnNames())
                .containsExactly("item_id");
    }

    @Test
    void identifiesWhichSidesEmbeddedLimitConflictsWithALegacyExternalLimit() {
        String sql = "select tenant_id from acct_master";
        assertThatThrownBy(() -> analyzer.prepare(sql, sql + " limit 1", List.of("tenant_id"), List.of("tenant_id"), 5L))
                .hasMessageContaining("目标库").hasMessageContaining("LIMIT");
        assertThatThrownBy(() -> analyzer.prepare(sql + " limit 1", sql, List.of("tenant_id"), List.of("tenant_id"), 5L))
                .hasMessageContaining("源库").hasMessageContaining("LIMIT");
        verifyNoInteractions(registry);
    }

    private ResultSetMetaData mockTargetQuery(String table, List<String> labels, String type) throws Exception {
        PreparedStatement targetStatement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData columns = mock(ResultSetMetaData.class);
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.contains("FROM " + table)))
                .thenReturn(targetStatement);
        when(targetStatement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(columns);
        when(columns.getColumnCount()).thenReturn(labels.size());
        for (int i = 0; i < labels.size(); i++) {
            when(columns.getColumnLabel(i + 1)).thenReturn(labels.get(i));
            when(columns.getColumnTypeName(i + 1)).thenReturn(type);
        }
        return columns;
    }

    private static List<ReplayDbCompareSqlColumn> snapshot(String... labels) {
        return java.util.stream.IntStream.range(0, labels.length)
                .mapToObj(i -> new ReplayDbCompareSqlColumn(labels[i].toLowerCase(java.util.Locale.ROOT),
                        labels[i], "numeric", i + 1)).toList();
    }

    private void columns(String... labels) throws Exception {
        when(metadata.getColumnCount()).thenReturn(labels.length);
        for (int index = 0; index < labels.length; index++) {
            when(metadata.getColumnLabel(index + 1)).thenReturn(labels[index]);
            when(metadata.getColumnTypeName(index + 1)).thenReturn("numeric");
        }
    }
}
