-- 在 diiResult 数据源对应的结果库中整段执行；MySQL 8.0+。
-- 只查询业务表。请填写完整批次号，序号的前导零不能省略。
-- 口径：两批次最后一次导入都实际有差异的同一问题，当前缺陷修复日期为空。
-- 第二批次没有出现的问题直接排除，不推断其是否修复。
-- 一条表级/字段级问题计 1，按问题主键去重，不累加差异数据笔数。
-- 领域优先取第一批次绑定登记版本；未绑定时取当前表人员清单。
-- 若出现“领域映射待核对”，需检查第一批次绑定的版本、缺表或跨 schema 同名配置。

SET @first_batch_no = '第一个批次号';
SET @second_batch_no = '第二个批次号';

-- 核对两个批次均存在，且第一批次早于第二批次。
SELECT batch_no, batch_date, registration_version_id
FROM dii_replay_database_issue_batch
WHERE batch_no IN (@first_batch_no, @second_batch_no)
ORDER BY batch_date, batch_no;

WITH ranked_imports AS (
    -- 同一个问题在同一个批次可能重复导入，必须先取最后一次事件。
    -- 不能先排除 incoming_snapshot=NULL，否则会把重导后消失的问题重新计入。
    SELECT h.issue_id, h.batch_no, h.incoming_snapshot,
           ROW_NUMBER() OVER (
               PARTITION BY h.issue_id, h.batch_no
               ORDER BY h.operation_at DESC, h.id DESC
           ) AS rn
    FROM dii_replay_database_issue_history h
    WHERE h.batch_no IN (@first_batch_no, @second_batch_no)
      AND h.import_event = 1
), batch_rows AS (
    SELECT h.issue_id AS issue_row_id, h.batch_no,
           h.incoming_snapshot AS raw_snapshot
    FROM ranked_imports h
    WHERE h.rn = 1 AND h.incoming_snapshot IS NOT NULL

    UNION ALL

    -- 兼容没有该批次导入历史的旧记录。
    SELECT i.id, i.batch_no, i.data_snapshot
    FROM dii_replay_database_issue i
    WHERE i.batch_no IN (@first_batch_no, @second_batch_no)
      AND NOT EXISTS (
          SELECT 1 FROM ranked_imports h
          WHERE h.issue_id = i.id AND h.batch_no = i.batch_no
      )
), batch_issues AS (
    -- 无差异表也会出现在导入文件中，不能算作问题。
    SELECT b.issue_row_id, b.batch_no
    FROM batch_rows b
    WHERE CAST(JSON_UNQUOTE(JSON_EXTRACT(
              b.raw_snapshot, '$.differenceCount'
          )) AS DECIMAL(20, 0)) > 0
), version_domains AS (
    -- 先聚合，防止同名多份登记配置使问题数量翻倍。
    SELECT LOWER(t.table_name) AS table_name,
           MIN(t.domain_name) AS domain_name,
           COUNT(*) AS matching_tables
    FROM dii_replay_db_compare_version_table t
    JOIN dii_replay_db_compare_version v ON v.id = t.version_id
    JOIN dii_replay_database_issue_batch b
      ON b.registration_version_id = t.version_id
     AND b.batch_no = @first_batch_no
    GROUP BY LOWER(t.table_name)
), unrepaired AS (
    SELECT i.id,
           CASE
               WHEN first_batch.registration_version_id IS NOT NULL
                AND COALESCE(vd.matching_tables, 0) <> 1
                   THEN '领域映射待核对'
               WHEN first_batch.registration_version_id IS NOT NULL
                   THEN COALESCE(NULLIF(TRIM(vd.domain_name), ''), '未分配领域')
               ELSE COALESCE(NULLIF(TRIM(p.domain_name), ''), '未分配领域')
           END AS domain_name
    FROM batch_issues first_issue
    JOIN batch_issues second_issue
      ON second_issue.issue_row_id = first_issue.issue_row_id
     AND second_issue.batch_no = @second_batch_no
    -- 历史表的 issue_id 是数字行主键，对应 i.id，不能连接字符串 i.issue_id。
    JOIN dii_replay_database_issue i ON i.id = first_issue.issue_row_id
    JOIN dii_replay_database_issue_batch first_batch
      ON first_batch.batch_no = @first_batch_no
    JOIN dii_replay_database_issue_batch second_batch
      ON second_batch.batch_no = @second_batch_no
    LEFT JOIN version_domains vd ON vd.table_name = LOWER(i.table_name)
    LEFT JOIN dii_replay_database_table_person p ON p.table_name = LOWER(i.table_name)
    WHERE first_issue.batch_no = @first_batch_no
      AND NULLIF(TRIM(i.defect_repair_date), '') IS NULL
)
-- 用 UNION ALL 单独生成合计，再在外层排序，兼容不支持 ROLLUP 与 ORDER BY 同层使用的数据库。
SELECT stats.domain_name AS `领域`,
       stats.issue_count AS `第二批次仍未修复问题数`
FROM (
    SELECT domain_name, COUNT(DISTINCT id) AS issue_count, 0 AS sort_order
    FROM unrepaired
    GROUP BY domain_name

    UNION ALL

    SELECT '合计' AS domain_name, COUNT(DISTINCT id) AS issue_count, 1 AS sort_order
    FROM unrepaired
) stats
ORDER BY stats.sort_order, stats.domain_name;
