-- Read only. Re-run 01_precheck.sql too. The migration itself already checks these before COMMIT.
-- Counts are cumulative first before-images, not an audit timestamp or a substitute for migration output.
SELECT 'current_backup' AS source,COUNT(*) AS rows_backed_up FROM dii_replay_db_issue_type_v101_backup
UNION ALL SELECT 'history_backup',COUNT(*) FROM dii_replay_db_issue_hist_v101_backup;

-- This result MUST be empty immediately after migration, before normal editing resumes.
WITH roots AS (
    SELECT 'current.issue_type' AS source,id,issue_type FROM dii_replay_database_issue
    UNION ALL SELECT 'current.data_snapshot',id,JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(data_snapshot)=1 THEN data_snapshot ELSE '{}' END,'$.issueType')) FROM dii_replay_database_issue
    UNION ALL SELECT 'history.before_snapshot',id,JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(before_snapshot)=1 THEN before_snapshot ELSE '{}' END,'$.issueType')) FROM dii_replay_database_issue_history
    UNION ALL SELECT 'history.after_snapshot',id,JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(after_snapshot)=1 THEN after_snapshot ELSE '{}' END,'$.issueType')) FROM dii_replay_database_issue_history
    UNION ALL SELECT 'history.incoming_snapshot',id,JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(incoming_snapshot)=1 THEN incoming_snapshot ELSE '{}' END,'$.issueType')) FROM dii_replay_database_issue_history
)
SELECT source,id,issue_type AS remaining_old_type FROM roots
WHERE CAST(TRIM(issue_type) AS BINARY) IN
    (CAST('修改代码' AS BINARY),CAST('修改迁移规则' AS BINARY),CAST('迁移问题' AS BINARY),CAST('数据问题' AS BINARY),
     CAST('前后交易差异' AS BINARY),CAST('新老批量执行差异' AS BINARY),CAST('参数问题' AS BINARY),
     CAST('规则差异' AS BINARY),CAST('规则性差异' AS BINARY),CAST('528生产版本差异' AS BINARY));

-- These results MUST be empty. Future authorized editing can legitimately diverge from these before-images.
SELECT i.id,'CURRENT_VERSION_OR_NON_CLASSIFICATION_CHANGED' AS blocking_reason
FROM dii_replay_database_issue i JOIN dii_replay_db_issue_type_v101_backup b ON b.id=i.id
WHERE i.version<>b.version+1 OR NOT (i.issue_status <=> b.issue_status)
   OR NOT (i.review_status <=> b.review_status) OR NOT (i.review_reason <=> b.review_reason)
   OR NOT (i.defect_repair_date <=> b.defect_repair_date)
   OR NOT (i.planned_completion_date <=> b.planned_completion_date)
   OR NOT (JSON_REMOVE(i.data_snapshot,'$.issueType') <=> JSON_REMOVE(b.data_snapshot,'$.issueType'));
SELECT i.id,'HISTORY_NON_CLASSIFICATION_CHANGED' AS blocking_reason
FROM dii_replay_database_issue_history i JOIN dii_replay_db_issue_hist_v101_backup b ON b.id=i.id
WHERE NOT (i.issue_id <=> b.issue_id) OR NOT (i.batch_no <=> b.batch_no)
   OR NOT (i.operation_type <=> b.operation_type) OR NOT (i.operation_at <=> b.operation_at)
   OR NOT (i.operator_username <=> b.operator_username) OR NOT (i.operator_name <=> b.operator_name)
   OR NOT (i.import_event <=> b.import_event)
   OR NOT (JSON_REMOVE(i.before_snapshot,'$.issueType') <=> JSON_REMOVE(b.before_snapshot,'$.issueType'))
   OR NOT (JSON_REMOVE(i.after_snapshot,'$.issueType') <=> JSON_REMOVE(b.after_snapshot,'$.issueType'))
   OR NOT (JSON_REMOVE(i.incoming_snapshot,'$.issueType') <=> JSON_REMOVE(b.incoming_snapshot,'$.issueType'));
SELECT issue_type,COUNT(*) AS rows_by_type FROM dii_replay_database_issue GROUP BY issue_type ORDER BY issue_type;
