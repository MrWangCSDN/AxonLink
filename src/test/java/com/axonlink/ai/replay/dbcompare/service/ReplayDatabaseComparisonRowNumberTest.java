package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSqlDraftRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ReplayDatabaseComparisonRowNumberTest {
    static final String LATEST_RENEWAL = """
            select tmp.loan_duebill_cd, tmp.loan_acnum, tmp.rnew_sn
            from (select loan_duebill_cd, loan_acnum,
                         row_number () over (partition by loan_duebill_cd order by rnew_sn desc) as rnew_sn
                  from klnb_extd) tmp where rnew_sn = 1""";

    @Test
    void bdBackfillKeepsTheNumberedResultFilterAndThePhysicalTable() throws Exception {
        var source = BdTssBackfillPlan.query("(" + LATEST_RENEWAL + ") orig", "", "", null, null);
        var target = BdTssBackfillPlan.query("(select result_q.loan_duebill_cd, result_q.loan_acnum, "
                + "result_q.rnew_sn from (" + LATEST_RENEWAL + ") result_q) dest", "", "", null, null);
        assertThat(source.sql()).isEqualTo(LATEST_RENEWAL);
        assertThat(target.sql()).isEqualTo(source.sql());
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(source.sql());
        assertThat(parsed.sourceTableName()).isEqualTo("klnb_extd");
        assertThat(parsed.referencedTableNames()).containsExactly("klnb_extd");

        try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:latest_renewal;MODE=PostgreSQL");
             var statement = db.createStatement()) {
            statement.execute("create table klnb_extd(loan_duebill_cd int, loan_acnum int, rnew_sn int)");
            statement.execute("insert into klnb_extd values (1,100,3),(1,110,7),(2,200,9)");
            try (var rows = statement.executeQuery(source.sql() + " order by loan_duebill_cd")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt("loan_acnum")).isEqualTo(110);
                assertThat(rows.getInt("rnew_sn")).isOne();
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt("loan_acnum")).isEqualTo(200);
                assertThat(rows.getInt("rnew_sn")).isOne();
                assertThat(rows.next()).isFalse();
            }
        }
    }

    @Test
    void numberedSourceKeepsItsWindowWhenApplyingAnOuterResultLimit() {
        var analyzer = new ReplayDatabaseComparisonCustomSqlAnalyzer(null, null, null);
        var draft = analyzer.prepareDraft(new ReplayDbCompareCustomSqlDraftRequest(LATEST_RENEWAL, 5L,
                List.of("loan_duebill_cd"), List.of(new ReplayDbCompareSqlColumn(
                        "loan_duebill_cd", "loan_duebill_cd", "int4", 1))));
        assertThat(draft.sql()).startsWith(LATEST_RENEWAL).contains("ORDER BY \"loan_duebill_cd\"", "LIMIT 5");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select tmp.id from (select id, 1 as rn from acct) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from public.acct) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct join other on true) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from (select id,seq from acct) t) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct limit 1) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct for update) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct where id in (select id from t)) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct where bad_fn(id)=0) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where id=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=1 or id=2",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=2",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp",
            "select tmp.seq from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=1",
            "select t.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as id from acct) tmp where id=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp(x,y) where rn=1",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=?",
            "select tmp.id from (select id, row_number() over (partition by id order by seq) as rn from acct) tmp where rn=1; delete from acct"
    })
    void refusesUnrelatedOrUnsafeDerivedQueries(String sql) {
        assertThatIllegalArgumentException().isThrownBy(() -> ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql));
    }

    @Test
    void backfillKeepsTheBusinessPartitionColumnDespiteAnIdenticallyNamedOutputAlias() {
        String bd = """
                (SELECT result_q."txnsrlnum" AS "txnsrlnum",
                        result_q."ast_tp_itrbk_bsnid" AS "ast_tp_itrbk_bsnid",
                        result_q."acml_bnch_int" AS "acml_bnch_int"
                 FROM (
                    SELECT ROW_NUMBER () OVER (PARTITION BY ast_tp_itrbk_bsnid
                              ORDER BY ast_tp_itrbk_bsnid, intardy_prd, data_crt_tms_chg_val) AS txnsrlnum,
                           ast_tp_itrbk_inracnum AS ast_tp_itrbk_bsnid,
                           NVL(acml_bnch_int, 0) AS acml_bnch_int
                    FROM kibl_itrbk_acct_int_caln WHERE core_txn_cd = '9931'
                 ) result_q) orig""";
        var parsed = BdTssBackfillPlan.query(bd, "", "", null, null);
        assertThat(parsed.sql().replaceAll("\\s+", " "))
                .containsIgnoringCase("ROW_NUMBER() OVER (PARTITION BY ast_tp_itrbk_bsnid ORDER BY ast_tp_itrbk_bsnid, intardy_prd, data_crt_tms_chg_val) AS txnsrlnum")
                .containsIgnoringCase("ast_tp_itrbk_inracnum AS ast_tp_itrbk_bsnid")
                .containsIgnoringCase("NVL(acml_bnch_int, 0)")
                .contains("core_txn_cd = '9931'").doesNotContain("result_q");
        assertThat(ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(parsed.sql()).sourceTableName())
                .isEqualTo("kibl_itrbk_acct_int_caln");
    }

    @Test
    void applyingAHistoricalResultLimitPreservesTheInnerRowOrder() {
        var analyzer = new ReplayDatabaseComparisonCustomSqlAnalyzer(null, null, null);
        String body = "SELECT a.id, row_number() over (partition by a.tenant, a.acct "
                + "order by a.biz_dt desc nulls last, a.id asc) as seq from acct a order by a.amount";
        var draft = analyzer.prepareDraft(new ReplayDbCompareCustomSqlDraftRequest(body, 25L, List.of("id"),
                List.of(new ReplayDbCompareSqlColumn("id", "id", "int4", 1))));
        assertThat(draft.sql().replaceAll("\\s+", " "))
                .containsIgnoringCase("PARTITION BY a.tenant, a.acct ORDER BY a.biz_dt DESC NULLS LAST, a.id ASC")
                .containsIgnoringCase("ORDER BY \"id\" LIMIT 25").doesNotContain("a.amount");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "row_number()", "row_number() over ()", "row_number() over (partition by a.id)",
            "row_number() over (order by a.id)", "row_number(1) over (partition by a.id order by a.id)",
            "row_number() over w", "public.row_number() over (partition by a.id order by a.id)",
            "row_number() over (partition by a.id order by a.id rows unbounded preceding)",
            "row_number() filter (where a.id=2) over (partition by a.id order by a.id)",
            "row_number() over (partition by b.id order by a.id)",
            "row_number() over (partition by a.id order by b.id)",
            "row_number() over (partition by a.id order by (select id from other_table))",
            "row_number() over (partition by a.id order by unsupported_fn(a.id))",
            "row_number() over (partition by a.id order by 1)",
            "abs(row_number() over (partition by a.id order by a.id))",
            "rank() over (partition by a.id order by a.id)",
            "sum(a.id) over (partition by a.id order by a.id)"
    })
    void rejectsOtherWindowsAndInvalidRowNumberArguments(String expr) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(
                        "select a.id, " + expr + " as seq from acct a join events b on a.id=b.id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select row_number() over (partition by id order by id) from acct",
            "select id from acct where row_number() over (partition by id order by id)=1",
            "select id from acct order by row_number() over (partition by id order by id)",
            "select id from acct where exists (select 1 from aux where row_number() over (partition by id order by id)=1)",
            "select a.id from acct a join (select id, sum(row_number() over (partition by id order by id)) as n from aux group by id) b on a.id=b.id"
    })
    void neverGrantsWindowAccessToFiltersSubqueriesOrAnonymousOutputs(String sql) {
        assertThatIllegalArgumentException().isThrownBy(() -> ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql));
    }

    @Test
    void identifiesAnUnsupportedFunctionWithoutReturningTheEntireBusinessSql() {
        assertThatIllegalArgumentException().isThrownBy(() -> ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(
                "select other_fn(id) as seq from acct where code='sensitive-text'"))
                .withMessageContaining("OTHER_FN").withMessageNotContaining("sensitive-text");
    }
}
