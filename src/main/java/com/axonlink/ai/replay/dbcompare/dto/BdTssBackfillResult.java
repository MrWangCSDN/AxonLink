package com.axonlink.ai.replay.dbcompare.dto;

import java.util.List;

public record BdTssBackfillResult(int updated, int unchanged, int skipped, List<Item> items) {
    public record Item(String sourceTableName, String comparisonCode, Status status, String message) {}
    public enum Status { UPDATED, UNCHANGED, SKIPPED }

    public static BdTssBackfillResult from(List<Item> items) {
        int updated = 0, unchanged = 0, skipped = 0;
        for (Item item : items) {
            switch (item.status()) {
                case UPDATED -> updated++;
                case UNCHANGED -> unchanged++;
                case SKIPPED -> skipped++;
            }
        }
        return new BdTssBackfillResult(updated, unchanged, skipped, List.copyOf(items));
    }
}
