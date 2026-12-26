-- 单码核查。默认检查 BCW1-SOP 在所有 DZ 动账批次的情况，只需按需修改交易码。
-- 同一问题在多批出现只计一次。问题数包含所有在 DZ 批次出现过的交易级和字段级问题。
SELECT p.code AS `交易码`,
       COALESCE(d.batch_count, 0) AS `有明细的动账批次数`,
       COALESCE(d.base_count, 0) AS `参与比对笔数`,
       COALESCE(q.issue_count, 0) AS `动账问题数`,
       COALESCE(q.missing_count, 0) AS `缺陷修复日期为空的问题数`,
       q.missing_batches AS `缺修复日期的问题出现批次`,
       q.missing_ids AS `缺修复日期的问题主键`,
       CASE WHEN d.batch_count IS NULL THEN '排除：动账批次无接口比对明细'
            WHEN COALESCE(d.base_count, 0) <= 0 THEN '排除：没有可确认的参与笔数'
            WHEN q.missing_count > 0 THEN '排除：动账批次存在缺陷修复日期为空的问题'
            WHEN q.issue_count IS NULL THEN '纳入：动账批次无关联问题'
            ELSE '纳入：所有动账问题均有缺陷修复日期' END AS `结果`
FROM (SELECT CONVERT('BCW1-SOP' USING utf8mb4) COLLATE utf8mb4_bin AS code) p
LEFT JOIN (
    SELECT CONVERT(TRIM(c.transaction_code) USING utf8mb4) COLLATE utf8mb4_bin AS code_trimmed,
           COUNT(DISTINCT c.batch_no) AS batch_count,
           SUM(c.sent_transaction_count - COALESCE(c.code_ignored, 0)) AS base_count
    FROM dii_replay_interface_comparison c
    WHERE c.batch_no LIKE 'DZ%' AND c.row_type = 'DETAIL' AND TRIM(c.transaction_code) <> ''
    GROUP BY code_trimmed
) d ON d.code_trimmed = p.code
LEFT JOIN (
    SELECT CONVERT(TRIM(i.transaction_code) USING utf8mb4) COLLATE utf8mb4_bin AS code_trimmed,
           COUNT(DISTINCT i.id) AS issue_count,
           COUNT(DISTINCT CASE WHEN i.defect_repair_date IS NULL THEN i.id END) AS missing_count,
           GROUP_CONCAT(DISTINCT CASE WHEN i.defect_repair_date IS NULL THEN ob.batch_name END
                        ORDER BY ob.batch_name SEPARATOR '、') AS missing_batches,
           GROUP_CONCAT(DISTINCT CASE WHEN i.defect_repair_date IS NULL THEN i.id END
                        ORDER BY i.id) AS missing_ids
    FROM dii_replay_issue_occurrence_batch ob
    JOIN dii_replay_issue i ON i.id = ob.replay_issue_id
    WHERE ob.batch_name LIKE 'DZ%'
    GROUP BY code_trimmed
) q ON q.code_trimmed = p.code;
