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
        assertThat(entries.get(0).entry().sourceTableName()).isEqualTo("acct_1");
        assertThat(entries.get(0).entry().comparisonCode()).isEqualTo("acct_1_2");
        assertThat(entries.get(0).entry().origSql()).contains("'中文'");
        assertThat(entries.get(0).entry().fields().get(0)).isEqualTo(
                new BdTssBackfillScript.Field("id", "2", null, 1L, 2L, true));
    }

    @Test void keepsPhysicalLineNumbersAndRejectsEveryDuplicateWhileRetainingIndependentRows() {
        var rows = BdTssBackfillScript.read(file(HEADER + line(ENTRY) + "\nSELECT 1;\n" +
                line(ENTRY.replace("acct_1", "ACCT_1")) + line(ENTRY)));
        assertThat(rows).extracting("lineNumber").containsExactly(2, 4, 5, 6);
        assertThat(rows.get(0).error()).contains("重复");
        assertThat(rows.get(1).error()).contains("格式").doesNotContain("SELECT 1");
        assertThat(rows.get(1).entry()).isNull();
        assertThat(rows.get(2).error()).isNull();
        assertThat(rows.get(2).entry().comparisonCode()).isEqualTo("ACCT_1_2");
        assertThat(rows.get(3).error()).contains("重复");
    }

    @Test void rejectsInvalidFilesBeforeAnyRowsAreReturned() {
        for (String invalid : new String[]{"", "bad header\n" + line(ENTRY), HEADER + "\n  "}) {
            assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(file(invalid)));
        }
        byte[] data = (HEADER + line(ENTRY) + "x").getBytes(StandardCharsets.UTF_8);
        data[data.length - 1] = (byte) 0xff;
        assertThatIllegalArgumentException().isThrownBy(() -> BdTssBackfillScript.read(new MockMultipartFile("file", data)))
                .withMessageContaining("UTF-8");
    }

    @Test void marksInvalidPayloadsAsFailedAndKeepsAvailableIdentitiesWithoutEchoingRawValues() {
        for (String bad : new String[]{ENTRY.replace("\"oldIndex\":1", "\"oldIndex\":1.5"),
                ENTRY.replace(",\"key\":true", ""), ENTRY.replace("\"key\":true", "\"key\":true,\"extra\":1")}) {
            var row = BdTssBackfillScript.read(file(HEADER + line(bad))).get(0);
            assertThat(row.error()).contains("配置").doesNotContain("中文");
            assertThat(row.identity().comparisonCode()).isEqualTo("acct_1_2");
        }
        for (String bad : new String[]{"SELECT ' AS bd_tss_config;", "SELECT '' AS bd_tss_config;",
                "SELECT '%%' AS bd_tss_config;", line("not-json"), line(ENTRY + ENTRY),
                line(ENTRY.replace("\"key\":true", "\"key\":true,\"key\":false"))}) {
            var rows = BdTssBackfillScript.read(file(HEADER + bad + "\n" + line(ENTRY)));
            assertThat(rows.get(0).error()).isNotBlank();
            assertThat(rows.get(1).error()).isNull();
        }
    }

    @Test void acceptsUnsetPositionsForNameBasedConfigurationsAndRejectsUnknownTypes() {
        var row = BdTssBackfillScript.read(file(HEADER + line(ENTRY.replace("\"oldIndex\":1", "\"oldIndex\":null")))).get(0);
        assertThat(row.entry().fields().get(0).oldIndex()).isNull();
        var badType = BdTssBackfillScript.read(file(HEADER + line(ENTRY.replace("\"type\":\"2\"", "\"type\":\"9\"")))).get(0);
        assertThat(badType.error()).contains("字段类型");
        assertThat(badType.identity().sourceTableName()).isEqualTo("acct_1");
        var nul = BdTssBackfillScript.read(file(HEADER + line(ENTRY.replace("场景二", "场景\\u0000二")))).get(0);
        assertThat(nul.error()).contains("NUL");
    }

    @Test void identifiesTheInvalidFieldInsteadOfReturningAllPossibleMissingProperties() {
        var invalid = ENTRY.replace("\"oldIndex\":1", "\"oldIndex\":1.5");
        var wrongType = BdTssBackfillScript.read(file(HEADER + line(invalid))).get(0);
        assertThat(wrongType.error()).contains("fields[0].oldIndex").doesNotContain("中文");
        var missing = BdTssBackfillScript.read(file(HEADER + line(ENTRY.replace("(select id from acct_1) dest", "")))).get(0);
        assertThat(missing.error()).contains("目标库 SQL");
    }

    private static String line(String json) {
        return "SELECT '" + Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8)) + "' AS bd_tss_config;\n";
    }

    private static MockMultipartFile file(String text) {
        return new MockMultipartFile("file", "bd.sql", "application/sql", text.getBytes(StandardCharsets.UTF_8));
    }
}
