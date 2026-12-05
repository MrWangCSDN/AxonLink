package com.axonlink.ai.replay.dbcompare.service;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareCustomSql;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareSqlColumn;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplayDatabaseComparisonCustomSqlCodecTest {
    private static final String SOURCE = "SELECT id FROM acct";
    private static final List<ReplayDbCompareSqlColumn> COLUMNS =
            List.of(new ReplayDbCompareSqlColumn("id", "ID", "int", 1));
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void preservesLegacyArrayAndApiShape() throws Exception {
        String legacy = """
                [{"columnName":"id","columnLabel":"ID","dataType":"int","ordinalPosition":1}]""";
        var shared = new ReplayDbCompareCustomSql(SOURCE, "acct", COLUMNS);
        assertEquals(legacy, ReplayDatabaseComparisonCustomSqlCodec.encodeColumns(shared));
        assertEquals(shared, decode(legacy));
        assertEquals(3, json.readTree(json.writeValueAsString(shared)).size());
        assertEquals(shared, json.readValue(json.writeValueAsBytes(shared), ReplayDbCompareCustomSql.class));
    }

    @Test
    void preservesEachSideIncludingQuotesAndUnicode() throws Exception {
        var pair = new ReplayDbCompareCustomSql(SOURCE, "acct", COLUMNS,
                "SELECT old_id AS id FROM ledger WHERE label='有效'\nORDER BY id", "ledger",
                List.of(new ReplayDbCompareSqlColumn("id", "id", "bigint", 1)));
        String encoded = ReplayDatabaseComparisonCustomSqlCodec.encodeColumns(pair);
        assertEquals(2, json.readTree(encoded).get("formatVersion").intValue());
        assertEquals(pair, decode(encoded));
        assertEquals(pair, json.readValue(json.writeValueAsBytes(pair), ReplayDbCompareCustomSql.class));
    }

    @Test
    void rejectsUnknownOrIncompletePairedSnapshots() {
        for (String snapshot : List.of("null", "{}", "{\"formatVersion\":3}", "{\"formatVersion\":2}",
                "{\"formatVersion\":2,\"targetSql\":\"select id from ledger\",\"targetTableName\":\"ledger\"}")) {
            assertThrows(IllegalStateException.class, () -> decode(snapshot), snapshot);
        }
    }

    private ReplayDbCompareCustomSql decode(String snapshot) {
        return ReplayDatabaseComparisonCustomSqlCodec.decode("CUSTOM_SQL", "acct", SOURCE, snapshot);
    }
}
