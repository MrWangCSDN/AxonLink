-- 结果库。启用新版回放问题清单前，在已执行 V52 的库中执行一次。
-- 旧记录保留并归入原轮次，下一次「已修复 → 新建」开始记录新一轮。
ALTER TABLE dii_replay_issue_domain_transfer
    ADD COLUMN starts_new_cycle TINYINT NOT NULL DEFAULT 0 COMMENT '1 表示系统恢复原领域并开始新一轮转组计数';

CREATE INDEX idx_replay_domain_transfer_cycle
    ON dii_replay_issue_domain_transfer (replay_issue_id, starts_new_cycle, id);
CREATE INDEX idx_replay_domain_transfer_issue_id
    ON dii_replay_issue_domain_transfer (replay_issue_id, id);
