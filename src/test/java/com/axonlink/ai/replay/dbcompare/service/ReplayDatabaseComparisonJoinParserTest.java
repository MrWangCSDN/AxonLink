package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSqlDraftRequest;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplayDatabaseComparisonJoinParserTest {
    @ParameterizedTest
    @ValueSource(strings = {"join", "inner join", "left join", "right outer join", "full join"})
    void readsAllJoinedTablesInEachScopeAndKeepsTheLeftmostOuterTable(String join) {
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql("""
                select c.id from customer c %s branch b on c.branch_id=b.id
                where exists (select 1 from fee f join product p using (product_id) where f.account_id=c.id)
                and not exists (select * from exception_log e, branch b where e.branch_id=b.id and e.account_id=c.id)
                """.formatted(join));
        assertThat(parsed.sourceTableName()).isEqualTo("customer");
        assertThat(parsed.referencedTableNames()).containsExactly("customer", "branch", "fee", "product", "exception_log");
    }

    @Test
    void preservesJoinGroupingAndQuotedLiteralWhenPreparingSqlAndItsHistoricalLimit() {
        String body = """
                select a.id, 'over;due' as tag from accounts a cross join (flags f right join details d on f.code=d.flag)""";
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(body + " order by d.amount; -- end");
        assertThat(parsed.sql()).contains("(flags f right join details d on f.code=d.flag)", "'over;due'").doesNotContain("; -- end");
        var analyzer = new ReplayDatabaseComparisonCustomSqlAnalyzer(null, null, null);
        var request = new ReplayDbCompareCustomSqlDraftRequest(parsed.sql(), 10L, List.of("id"),
                List.of(new ReplayDbCompareSqlColumn("id", "id", "int", 1)));
        assertThat(analyzer.prepareDraft(request).sql()).contains("(flags f right join details d on f.code=d.flag)", "'over;due'", "ORDER BY \"id\"", "LIMIT 10")
                .doesNotContain("order by d.amount");
    }

    @Test
    void groupedOuterJoinKeepsAllRowsWhenAnalyzedAndExportedAsASubquery() throws Exception {
        String query = "select a.i, c.k from a cross join (b right join c on b.j=c.k)";
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(query);
        try (var conn = DriverManager.getConnection("jdbc:h2:mem:joined_sql_group;MODE=PostgreSQL");
             var stmt = conn.createStatement()) {
            stmt.execute("create table a(i int)");
            stmt.execute("create table b(j int)");
            stmt.execute("create table c(k int)");
            stmt.execute("insert into a values(1),(2)");
            stmt.execute("insert into b values(1)");
            stmt.execute("insert into c values(1),(3)");
            List<String> results = new ArrayList<>();
            try (var rs = stmt.executeQuery("select i,k from (" + parsed.sql() + ") result_q order by i,k")) {
                while (rs.next()) results.add(rs.getInt(1) + "/" + rs.getInt(2));
            }
            assertThat(results).containsExactly("1/1", "1/3", "2/1", "2/3");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"natural join", "natural inner join", "natural left join", "natural right join", "natural full join"})
    void recognizesTheNaturalKeywordAsPartOfTheJoinInsteadOfATableAlias(String join) {
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql("select a.id from a " + join + " b");
        var ast = (SQLJoinTableSource) parsed.query().getFrom();
        assertThat(ast.isNatural()).isTrue();
        assertThat(parsed.outerTables().get(0).qualifier()).isEqualTo("a");
        assertThat(parsed.sql()).contains(join);
    }

    @Test
    void leavesQuotedNaturalAliasAttachedToItsTable() {
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(
                "select \"NATURAL\".id from a \"NATURAL\" right join b using (id)");
        assertThat(((SQLJoinTableSource) parsed.query().getFrom()).isNatural()).isFalse();
        assertThat(parsed.outerTables().get(0).qualifier()).isEqualTo("NATURAL");
    }

    @Test
    void preservesExistingSingleTableColumnAliasLists() {
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql("select k.id from acct k(id, amount)");
        assertThat(parsed.sourceTableName()).isEqualTo("acct");
        assertThat(parsed.containsJoin()).isFalse();
    }

    @Test
    void handlesSelfJoinAndCrossJoinAlongsideCommaSyntax() {
        var parsed = ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql("""
                select "C".id from customer "C" cross join customer parent, countries x
                where "C".parent_id=parent.id and x.code=parent.country_code
                """);
        assertThat(parsed.referencedTableNames()).containsExactly("customer", "countries");
        assertThat(parsed.outerTables()).extracting(ReplayDatabaseComparisonCustomSqlAnalyzer.TableBinding::qualifier)
                .containsExactly("C", "parent", "x");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select x.id from acct x(id, amount) where exists (select 1 from f join g using (fee_id))",
            "select a.id from accounts a join (select id from t) q on q.id=a.id",
            "select a.id from accounts a join public.fees f on f.id=a.id",
            "select a.id from accounts a join get_fees() f on f.id=a.id",
            "select a.id from accounts a join fees f on exists (select 1 from log)",
            "select a.id from accounts a join fees f on f.dt=current_date",
            "select a.id from accounts a join fees f on f.id=?",
            "select a.id from accounts a where exists (select 1 from fees f join public.rules r on r.id=f.id)",
            "select a.id from accounts a where exists (select 1 from fees f join rules r on r.id=f.id where exists (select 1 from t))",
            "select a.id from accounts a where exists (select 1 from fees f join rules r on r.id=f.id order by f.id)",
            "select a.id from accounts a where exists (select 1 from fees f join rules r on r.id=f.id limit 1)"
    })
    void appliesExistingSourceAndReadOnlyRestrictionsAcrossAllJoins(String sql) {
        assertThatThrownBy(() -> ReplayDatabaseComparisonCustomSqlAnalyzer.parseSql(sql))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
