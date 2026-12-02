package com.axonlink.ai.replay.dbcompare.dto;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReplayDbCompareSampleFilterContractTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final List<Class<?>> queryTypes = List.of(ReplayDbCompareQuery.class,
            ReplayDbCompareVersionQuery.class, ReplayDbCompareHeaderFilterRequest.class);

    @Test
    void acceptsExactSampleIntegersAndTreatsMissingNullAndEmptyFiltersAsUnrestricted() throws Exception {
        for (Class<?> type : queryTypes) {
            var parsed = json.readValue("{\"sampleLimits\":[-1,0,100,10000]}", type);
            assertEquals("[-1,0,100,10000]", json.valueToTree(parsed).path("sampleLimits").toString());
            for (String payload : List.of("{}", "{\"sampleLimits\":null}", "{\"sampleLimits\":[]}")) {
                assertEquals("[]", json.valueToTree(json.readValue(payload, type)).path("sampleLimits").toString());
            }
        }
    }

    @Test
    void rejectsCoercibleNullAndOutOfRangeValuesAtEverySampleFilterBoundary() {
        for (Class<?> type : queryTypes) {
            for (String value : List.of("-2", "10001", "1.5", "100.0", "1e2", "\"100\"", "true", "null", "999999999999999999999999999")) {
                assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                        () -> json.readValue("{\"sampleLimits\":[" + value + "]}", type), type.getSimpleName() + ": " + value);
            }
        }
    }

    @Test
    void existingConstructorsKeepMaximumFiltersAndDefaultToUnrestrictedSampleCounts() {
        List<?> queries = List.of(
                new ReplayDbCompareQuery(null, null, List.of(), List.of(), List.of(), null, null,
                        0, 20, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(64)),
                new ReplayDbCompareVersionQuery(0, 20, null, null, List.of(), List.of(), List.of(), null, null,
                        List.of(), List.of(), List.of(), List.of(), List.of(64)),
                new ReplayDbCompareHeaderFilterRequest("tableName", null, 20, null, null,
                        List.of(), List.of(), List.of(), null, null, List.of(), List.of(), List.of(), List.of(), List.of(64)));
        for (Object query : queries) {
            assertEquals("[]", json.valueToTree(query).path("sampleLimits").toString());
            assertEquals("[64]", json.valueToTree(query).path("maxPartitionNums").toString());
        }
    }
}
