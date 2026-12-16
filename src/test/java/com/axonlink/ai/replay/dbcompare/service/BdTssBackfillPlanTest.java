package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlAnalysis;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BdTssBackfillPlanTest {
    @Test
    void readsForwardedColumnsFromBdEvenWhenAxonStillHasAnOrdinaryRegistration() {
        String source = """
                (select result_q."lby_acnum" as "lby_acnum",result_q."sn" as "sn" from (
                SELECT lby_acnum, sn
                FROM kdpa_acct_int_rate_set
                WHERE deal_ind = '1'
                ) result_q) orig""";
        var query = BdTssBackfillPlan.query(source, "", "", null, null);
        assertThat(query.sql()).contains("FROM kdpa_acct_int_rate_set", "WHERE deal_ind = '1'")
                .doesNotContain("result_q");
        assertThat(query.limit()).isNull();
    }

    @Test
    void keepsTheInnerJoinAndLiteralWhenTheOldWrapperHadDifferentColumnsAndLineBreaks() {
        String body = "select a.id, a.note from acct a left join (flags b right join active c on b.id=c.id) "
                + "on a.id=b.id where a.note=') result_q) dest'";
        String target = "(SELECT result_q.note, result_q.id FROM (\r\n" + body + "\r\n) result_q) dest";
        String previous = "(select result_q.\"id\" as \"id\" from (\nSELECT id\nFROM acct\n) result_q) dest";
        assertThat(BdTssBackfillPlan.query(target, previous, previous, "select id from acct", null).sql())
                .isEqualTo(body);
    }

    @Test
    void retainsTheGeneratedDeterministicRowLimitSeparatelyFromTheBusinessQuery() {
        var query = BdTssBackfillPlan.query("""
                (select result_q."id" as "id" from (
                select id from acct where id > 0
                ) result_q order by "id" limit 75) dest""", "", "", null, null);
        assertThat(query.limit()).isEqualTo(75L);
        assertThat(query.sql()).contains("WHERE id > 0").doesNotContain("LIMIT", "ORDER BY");
    }

    @Test
    void checksFieldSetCaseSensitiveLabelsAndLimitOrderAgainstThePreparedRegistration() {
        var query = BdTssBackfillPlan.query("""
                (select result_q."ID" as "id",result_q."note" as "note" from (
                select id as "ID", note from acct
                ) result_q order by "id" limit 5) dest""", "", "", null, null);
        var names = List.of("id", "note");
        var keys = List.of("id");
        var fields = List.of(new ReplayDbCompareSqlColumn("id", "ID", "int", 1),
                new ReplayDbCompareSqlColumn("note", "note", "text", 2));
        var actual = new ReplayDbCompareSqlAnalysis(query.sql(), "base_schema", "acct", null, fields, keys);
        query.verifyProjection("目标库", List.of("note", "id"), keys, actual);
        assertThatIllegalArgumentException().isThrownBy(() -> query.verifyProjection("目标库", keys, keys, actual))
                .withMessageContaining("字段清单");
        assertThatIllegalArgumentException().isThrownBy(() -> query.verifyProjection("目标库", names, names, actual))
                .withMessageContaining("排序");
        var wrongCase = new ReplayDbCompareSqlAnalysis(query.sql(), "base_schema", "acct", null,
                List.of(new ReplayDbCompareSqlColumn("id", "id", "int", 1), fields.get(1)), keys);
        assertThatIllegalArgumentException().isThrownBy(() -> query.verifyProjection("目标库", names, keys, wrongCase))
                .withMessageContaining("大小写");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "select result_q.id + 1 as id from (select id from acct) result_q",
            "select result_q.other as id from (select id, other from acct) result_q",
            "select result_q.id from (select id from acct) result_q where id > 10",
            "select result_q.id from (select id from acct) result_q join b on result_q.id = b.id",
            "select distinct result_q.id from (select id from acct) result_q",
            "select result_q.id from (select id from acct) result_q limit 5",
            "select result_q.id from (select id from acct) result_q order by id desc limit 5",
            "select result_q.id from (select id from outside_schema.acct) result_q",
            "select result_q.id from (select id from (select id from acct) nested) result_q",
            "select result_q.id from (select id from acct;) result_q",
            "select result_q.id from (select id from acct) result_q order by id limit 0",
            "select result_q.id from (select id from acct) result_q order by id limit 10000001",
            "select result_q.id from (select id from acct) result_q order by id limit 12345678901234567890123456789",
            "select x.id from (select id from acct) x"
    })
    void neverDropsAChangedOuterQueryOrBypassesInnerValidation(String sql) {
        assertThatIllegalArgumentException().isThrownBy(() ->
                BdTssBackfillPlan.query("(" + sql + ") orig", "", "", null, null));
    }
}
