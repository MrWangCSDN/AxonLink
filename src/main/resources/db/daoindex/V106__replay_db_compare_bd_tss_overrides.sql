-- Nullable for all pre-backfill registrations and immutable version snapshots.
ALTER TABLE dii_replay_db_compare_registration ADD COLUMN bd_tss_overrides LONGTEXT NULL;
ALTER TABLE dii_replay_db_compare_version_table ADD COLUMN bd_tss_overrides LONGTEXT NULL;
