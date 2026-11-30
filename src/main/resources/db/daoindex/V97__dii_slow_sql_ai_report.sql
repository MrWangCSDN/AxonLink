-- 在 Axon 结果库执行。存量轮次的输入版本为 0，首次导入或建任务时登记归属。
CREATE TABLE IF NOT EXISTS dii_slow_sql_ai_round (
    round_name VARCHAR(20) NOT NULL PRIMARY KEY,
    environment VARCHAR(64) NULL COMMENT '导入环境；存量缺失时由已核对来源的 Agent 登记',
    week_start DATE NULL COMMENT '首次创建任务时确定的报告周一，重导及重分析沿用',
    source_version BIGINT NOT NULL DEFAULT 0 COMMENT '每次成功覆盖该轮次加一',
    imported_at DATETIME NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS dii_slow_sql_ai_run (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    round_name VARCHAR(20) NOT NULL,
    environment VARCHAR(64) NOT NULL,
    week_start DATE NOT NULL,
    source_version BIGINT NOT NULL,
    skill_version VARCHAR(120) NOT NULL,
    analysis_revision INT NOT NULL,
    target_count INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ai_run_revision (round_name, source_version, skill_version, analysis_revision),
    INDEX idx_ai_report_week (week_start, round_name, id),
    FOREIGN KEY (round_name) REFERENCES dii_slow_sql_ai_round(round_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS dii_slow_sql_ai_target (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    run_id BIGINT NOT NULL,
    service_name VARCHAR(128) NOT NULL,
    abstract_hash CHAR(64) NOT NULL,
    abstract_sql MEDIUMTEXT NOT NULL,
    domain VARCHAR(16) NOT NULL,
    biz_type VARCHAR(16) NOT NULL,
    max_time_ms BIGINT NOT NULL,
    exec_count INT NOT NULL,
    exec_params TEXT NULL,
    source_location VARCHAR(512) NULL,
    repeat_rounds TEXT NULL,
    observed_imported_at DATETIME NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    summary MEDIUMTEXT NULL,
    evidence MEDIUMTEXT NULL,
    recommendation MEDIUMTEXT NULL,
    acceptance MEDIUMTEXT NULL,
    weekly_note MEDIUMTEXT NULL,
    analyzed_at DATETIME NULL,
    UNIQUE KEY uk_ai_target (run_id, service_name, abstract_hash),
    INDEX idx_ai_target_page (run_id, id),
    FOREIGN KEY (run_id) REFERENCES dii_slow_sql_ai_run(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
