-- Read only. Run in the intended result database with the mysql client and utf8mb4.
SELECT DATABASE() AS selected_database,VERSION() AS mysql_version;
SELECT TABLE_NAME,ENGINE FROM information_schema.TABLES
 WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN
 ('dii_replay_database_issue','dii_replay_database_issue_history','dii_replay_database_issue_write_lock');
SELECT id AS required_write_lock FROM dii_replay_database_issue_write_lock WHERE id=1;

-- This result MUST be empty. Null optional historical snapshots are absent, not malformed JSON.
WITH snapshots AS (
    SELECT 'current.data_snapshot' AS source,id,data_snapshot AS snapshot FROM dii_replay_database_issue
    UNION ALL SELECT 'history.before_snapshot',id,before_snapshot FROM dii_replay_database_issue_history WHERE before_snapshot IS NOT NULL
    UNION ALL SELECT 'history.after_snapshot',id,after_snapshot FROM dii_replay_database_issue_history
    UNION ALL SELECT 'history.incoming_snapshot',id,incoming_snapshot FROM dii_replay_database_issue_history WHERE incoming_snapshot IS NOT NULL
), inspected AS (
    SELECT source,id,COALESCE(JSON_VALID(snapshot),0) AS valid_json,
           JSON_TYPE(CASE WHEN JSON_VALID(snapshot)=1 THEN snapshot ELSE '{}' END) AS root_type,
           JSON_TYPE(JSON_EXTRACT(CASE WHEN JSON_VALID(snapshot)=1 THEN snapshot ELSE '{}' END,'$.issueType')) AS issue_type_kind
    FROM snapshots
)
SELECT source,id,CASE WHEN valid_json<>1 THEN 'INVALID_JSON'
                     WHEN root_type<>'OBJECT' THEN 'ROOT_NOT_OBJECT'
                     ELSE 'ISSUE_TYPE_NOT_STRING' END AS blocking_reason
FROM inspected WHERE valid_json<>1 OR root_type<>'OBJECT' OR COALESCE(issue_type_kind,'NULL') NOT IN ('STRING','NULL');

-- This result MUST be empty. Missing/null JSON issueType is compatible only with an empty SQL type.
WITH inspected AS (
    SELECT id,issue_type AS sql_issue_type,
           CASE WHEN JSON_TYPE(JSON_EXTRACT(CASE WHEN JSON_VALID(data_snapshot)=1 THEN data_snapshot ELSE '{}' END,'$.issueType'))='STRING'
                THEN JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(data_snapshot)=1 THEN data_snapshot ELSE '{}' END,'$.issueType')) ELSE '' END AS json_issue_type
    FROM dii_replay_database_issue
)
SELECT id,sql_issue_type,json_issue_type,'SQL_JSON_ISSUE_TYPE_CONFLICT' AS blocking_reason FROM inspected
WHERE CAST(TRIM(COALESCE(sql_issue_type,'')) AS BINARY)<>CAST(TRIM(json_issue_type) AS BINARY);

-- This result MUST be empty. JSON_SET must not round non-classification numeric literals.
-- Only actual root-rename candidates are checked; untouched decimal snapshots remain byte-for-byte intact.
WITH old_types AS (
    SELECT '修改代码' AS old_type UNION ALL SELECT '修改迁移规则' UNION ALL SELECT '迁移问题'
    UNION ALL SELECT '数据问题' UNION ALL SELECT '前后交易差异' UNION ALL SELECT '新老批量执行差异'
    UNION ALL SELECT '参数问题' UNION ALL SELECT '规则差异' UNION ALL SELECT '规则性差异' UNION ALL SELECT '528生产版本差异'
), snapshots AS (
    SELECT 'current.data_snapshot' AS source,id,data_snapshot AS snapshot FROM dii_replay_database_issue
    UNION ALL SELECT 'history.before_snapshot',id,before_snapshot FROM dii_replay_database_issue_history WHERE before_snapshot IS NOT NULL
    UNION ALL SELECT 'history.after_snapshot',id,after_snapshot FROM dii_replay_database_issue_history
    UNION ALL SELECT 'history.incoming_snapshot',id,incoming_snapshot FROM dii_replay_database_issue_history WHERE incoming_snapshot IS NOT NULL
)
SELECT source,id,'UNSAFE_NUMERIC_LITERAL' AS blocking_reason FROM snapshots
JOIN old_types ON CAST(TRIM(JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(snapshot)=1 THEN snapshot ELSE '{}' END,'$.issueType'))) AS BINARY)=CAST(old_type AS BINARY)
WHERE REGEXP_LIKE(REGEXP_REPLACE(snapshot,CONVERT(0x22285b5e225c5c5d7c5c5c2e292a22 USING utf8mb4),''),
                  '[0-9][.eE]|-[0-9]{19,}|[0-9]{20,}');

-- Inspect counts; only the ten explicit old names are renamed. Unknown and retained names survive.
SELECT TRIM(issue_type) AS current_issue_type,COUNT(*) AS rows_by_type,
       SUM(version>=9223372036854775807) AS maximum_version_rows
FROM dii_replay_database_issue GROUP BY TRIM(issue_type) ORDER BY current_issue_type;
SELECT 'current' AS source,COUNT(*) AS total_rows FROM dii_replay_database_issue
UNION ALL SELECT 'history',COUNT(*) FROM dii_replay_database_issue_history;
