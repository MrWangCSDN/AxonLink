package com.axonlink.ai.replay.dbcompare.service;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.*;

class BdTssBackfillScriptTest {
    private static final String HEADER = "-- BD TSS BACKFILL V1\n";
    private static final String ENTRY = """
            {"sourceTableName":"acct_1","comparisonCode":"acct_1_2","configurationName":"场景二",
             "partitionNum":1,"sampleLimit":-1,"maxPartitionNum":64,
             "origSql":"(select id, '中文' from acct_1) orig","destSql":"(select id from acct_1) dest",
             "fields":[{"name":"id","type":"2","memo":null,"oldIndex":1,"newIndex":2,"key":true}]}
            """;

    @Test void acceptsExplicitTableAndCodeAndKeepsTheFieldAttributes() {
        var entries = BdTssBackfillScript.read(file("\uFEFF" + HEADER + line(ENTRY)));
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).sourceTableName()).isEqualTo("acct_1");
        assertThat(entries.get(0).comparisonCode()).isEqualTo("acct_1_2");
        assertThat(entries.get(0).origSql()).contains("'中文'");
        assertThat(entries.get(0).fields().get(0)).isEqualTo(
                new BdTssBackfillScript.Field("id", "2", null, 1L, 2L, true));
    }

    @Test void rejectsDuplicateIdentityAndExtraStatementsBeforeReturningAnyEntries() {
        var valid = HEADER + line(ENTRY);
        assertThat(BdTssBackfillScript.read(file(valid + line(ENTRY.replace("acct_1", "ACCT_1"))))).hasSize(2);
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(file(valid + line(ENTRY))))
                .withMessageContaining("重复");
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(file(valid + "SELECT 1;")))
                .withMessageContaining("第 3 行");
    }

    @Test void rejectsCoercedPositionsAndMissingKeyFlags() {
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(
                file(HEADER + line(ENTRY.replace("\"oldIndex\":1", "\"oldIndex\":1.5")))));
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(
                file(HEADER + line(ENTRY.replace(",\"key\":true", "")))));
    }

    @Test void acceptsUnsetPositionsForNameBasedConfigurationsAndRejectsUnknownTypes() {
        var entry = BdTssBackfillScript.read(file(HEADER + line(ENTRY.replace("\"oldIndex\":1", "\"oldIndex\":null"))));
        assertThat(entry.get(0).fields().get(0).oldIndex()).isNull();
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(file(
                HEADER + line(ENTRY.replace("\"type\":\"2\"", "\"type\":\"9\""))))).withMessageContaining("字段类型");
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(file(
                HEADER + line(ENTRY.replace("场景二", "场景\\u0000二"))))).withMessageContaining("NUL");
    }

    private static String line(String json) {
        return "SELECT '" + Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8)) + "' AS bd_tss_config;\n";
    }

    private static MockMultipartFile file(String text) {
        return new MockMultipartFile("file", "bd.sql", "application/sql", text.getBytes(StandardCharsets.UTF_8));
    }
}
