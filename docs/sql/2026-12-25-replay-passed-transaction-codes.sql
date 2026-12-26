-- MariaDB / MySQL。所有 DZ 动账批次合并查询，无需填写批次号。
-- 仅统计实际参与比对的交易码。跨批次去重，保留前导零。
SELECT d.code_trimmed AS transaction_code
FROM (
    SELECT CONVERT(TRIM(c.transaction_code) USING utf8mb4) COLLATE utf8mb4_bin AS code_trimmed
    FROM dii_replay_interface_comparison c
    WHERE c.batch_no LIKE 'DZ%'
      AND c.row_type = 'DETAIL'
      AND TRIM(c.transaction_code) <> ''
    GROUP BY code_trimmed
    HAVING SUM(c.sent_transaction_count - COALESCE(c.code_ignored, 0)) > 0
) d
LEFT JOIN (
    -- 按出现批次确定问题范围，按问题清单当前的缺陷修复日期判断。
    -- 任一 DZ 批次有未填日期的交易级或字段级问题，整个交易码都排除。
    SELECT DISTINCT CONVERT(TRIM(i.transaction_code) USING utf8mb4) COLLATE utf8mb4_bin AS code_trimmed
    FROM dii_replay_issue i
    WHERE i.defect_repair_date IS NULL
      AND EXISTS (
          SELECT 1
          FROM dii_replay_issue_occurrence_batch ob
          WHERE ob.replay_issue_id = i.id AND ob.batch_name LIKE 'DZ%'
      )
) missing ON missing.code_trimmed = d.code_trimmed
WHERE missing.code_trimmed IS NULL
ORDER BY d.code_trimmed;
