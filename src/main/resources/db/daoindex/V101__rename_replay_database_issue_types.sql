-- MANUAL MySQL migration. Read scripts/manual-migration/db-issue-types-v101/README.md.
-- Requires CREATE ROUTINE / ALTER ROUTINE / EXECUTE, CREATE and business-table DML privileges.
-- Run with the mysql client, selected result database, utf8mb4, and WITHOUT --force.
-- Backup DDL deliberately precedes the transaction; backups retain complete first before-images.
CREATE TABLE IF NOT EXISTS dii_replay_db_issue_type_v101_backup LIKE dii_replay_database_issue;
CREATE TABLE IF NOT EXISTS dii_replay_db_issue_hist_v101_backup LIKE dii_replay_database_issue_history;

DROP PROCEDURE IF EXISTS axon_rename_database_issue_types_v101;
DELIMITER $$
CREATE PROCEDURE axon_rename_database_issue_types_v101()
SQL SECURITY INVOKER
BEGIN
    DECLARE v_lock INT DEFAULT NULL;
    DECLARE v_current_count BIGINT DEFAULT 0;
    DECLARE v_history_count BIGINT DEFAULT 0;
    DECLARE v_done INT DEFAULT 0;
    DECLARE v_table VARCHAR(64);
    DECLARE v_column VARCHAR(64);
    DECLARE v_current_equal LONGTEXT DEFAULT '1=1';
    DECLARE v_history_equal LONGTEXT DEFAULT '1=1';
    DECLARE v_current_unchanged LONGTEXT DEFAULT '1=1';
    DECLARE v_history_unchanged LONGTEXT DEFAULT '1=1';
    DECLARE v_comparison LONGTEXT;
    DECLARE columns_cursor CURSOR FOR
        SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS
         WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME IN ('dii_replay_database_issue','dii_replay_database_issue_history')
         ORDER BY TABLE_NAME, ORDINAL_POSITION;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_done=1;
    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        DROP TEMPORARY TABLE IF EXISTS axon_v101_current_ids;
        DROP TEMPORARY TABLE IF EXISTS axon_v101_history_ids;
        DROP TEMPORARY TABLE IF EXISTS axon_v101_type_map;
        RESIGNAL;
    END;

    IF DATABASE() IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: select the intended result database first';
    END IF;
    IF (SELECT COUNT(*) FROM information_schema.TABLES
         WHERE TABLE_SCHEMA=DATABASE() AND ENGINE='InnoDB'
           AND TABLE_NAME IN ('dii_replay_database_issue','dii_replay_database_issue_history',
                              'dii_replay_database_issue_write_lock','dii_replay_db_issue_type_v101_backup',
                              'dii_replay_db_issue_hist_v101_backup'))<>5 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: current/history/write-lock and both backups must use InnoDB';
    END IF;
    -- An old, incompatible same-name backup must never be silently reused.
    IF EXISTS (
        SELECT 1 FROM information_schema.COLUMNS live
        LEFT JOIN information_schema.COLUMNS backup
          ON backup.TABLE_SCHEMA=live.TABLE_SCHEMA
         AND backup.TABLE_NAME=CASE live.TABLE_NAME
             WHEN 'dii_replay_database_issue' THEN 'dii_replay_db_issue_type_v101_backup'
             ELSE 'dii_replay_db_issue_hist_v101_backup' END
         AND backup.COLUMN_NAME=live.COLUMN_NAME
         AND backup.ORDINAL_POSITION=live.ORDINAL_POSITION
         AND backup.COLUMN_TYPE=live.COLUMN_TYPE
         AND backup.IS_NULLABLE=live.IS_NULLABLE
         AND (backup.COLLATION_NAME <=> live.COLLATION_NAME)
        WHERE live.TABLE_SCHEMA=DATABASE()
          AND live.TABLE_NAME IN ('dii_replay_database_issue','dii_replay_database_issue_history')
          AND backup.COLUMN_NAME IS NULL
    ) OR (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
          AND TABLE_NAME IN ('dii_replay_database_issue','dii_replay_database_issue_history'))
       <> (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
          AND TABLE_NAME IN ('dii_replay_db_issue_type_v101_backup','dii_replay_db_issue_hist_v101_backup')) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: backup schema differs; preserve it and investigate before retry';
    END IF;

    -- Compare every column, including any deployment-specific extra columns, without GROUP_CONCAT limits.
    OPEN columns_cursor;
    columns_loop: LOOP
        FETCH columns_cursor INTO v_table,v_column;
        IF v_done=1 THEN LEAVE columns_loop; END IF;
        SET v_comparison=CONCAT(' AND (CAST(i.`',REPLACE(v_column,'`','``'),
            '` AS BINARY) <=> CAST(b.`',REPLACE(v_column,'`','``'),'` AS BINARY))');
        IF v_table='dii_replay_database_issue' THEN
            SET v_current_equal=CONCAT(v_current_equal,v_comparison);
            IF v_column NOT IN ('issue_type','data_snapshot','version') THEN
                SET v_current_unchanged=CONCAT(v_current_unchanged,v_comparison);
            END IF;
        ELSE
            SET v_history_equal=CONCAT(v_history_equal,v_comparison);
            IF v_column NOT IN ('before_snapshot','after_snapshot','incoming_snapshot') THEN
                SET v_history_unchanged=CONCAT(v_history_unchanged,v_comparison);
            END IF;
        END IF;
    END LOOP;
    CLOSE columns_cursor;

    DROP TEMPORARY TABLE IF EXISTS axon_v101_type_map;
    DROP TEMPORARY TABLE IF EXISTS axon_v101_current_ids;
    DROP TEMPORARY TABLE IF EXISTS axon_v101_history_ids;
    CREATE TEMPORARY TABLE axon_v101_type_map (
        old_type VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
        new_type VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL
    ) ENGINE=InnoDB;
    INSERT INTO axon_v101_type_map VALUES
        ('修改代码','联机代码问题'),
        ('修改迁移规则','迁移数据问题'),('迁移问题','迁移数据问题'),('数据问题','迁移数据问题'),
        ('前后交易差异','前序交易问题'),('新老批量执行差异','批量执行问题'),
        ('参数问题','基础参数问题'),('规则差异','设计差异问题'),('规则性差异','设计差异问题'),
        ('528生产版本差异','外围问题');
    CREATE TEMPORARY TABLE axon_v101_current_ids (id BIGINT PRIMARY KEY,new_type VARCHAR(128) NOT NULL) ENGINE=InnoDB;
    CREATE TEMPORARY TABLE axon_v101_history_ids (id BIGINT PRIMARY KEY) ENGINE=InnoDB;

    START TRANSACTION;
    -- The first business read must lock: do not establish a REPEATABLE READ snapshot before waiting.
    SELECT id INTO v_lock FROM dii_replay_database_issue_write_lock WHERE id=1 FOR UPDATE;
    IF v_lock IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: required database-issue write-lock row id=1 is missing';
    END IF;

    -- Guard JSON functions with CASE so malformed input cannot be hidden by predicate evaluation order.
    IF EXISTS (
        SELECT 1 FROM (
            SELECT data_snapshot AS snapshot FROM dii_replay_database_issue
            UNION ALL SELECT before_snapshot FROM dii_replay_database_issue_history WHERE before_snapshot IS NOT NULL
            UNION ALL SELECT after_snapshot FROM dii_replay_database_issue_history
            UNION ALL SELECT incoming_snapshot FROM dii_replay_database_issue_history WHERE incoming_snapshot IS NOT NULL
        ) snapshots
        WHERE COALESCE(JSON_VALID(snapshot),0)<>1
           OR JSON_TYPE(CASE WHEN JSON_VALID(snapshot)=1 THEN snapshot ELSE '{}' END)<>'OBJECT'
           OR COALESCE(JSON_TYPE(JSON_EXTRACT(CASE WHEN JSON_VALID(snapshot)=1 THEN snapshot ELSE '{}' END,
                                             '$.issueType')),'NULL') NOT IN ('STRING','NULL')
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: invalid/non-object JSON or non-string issueType; run 01_precheck.sql';
    END IF;
    IF EXISTS (
        SELECT 1 FROM dii_replay_database_issue
        WHERE CAST(TRIM(COALESCE(issue_type,'')) AS BINARY)<>
              CAST(CASE WHEN JSON_TYPE(JSON_EXTRACT(data_snapshot,'$.issueType'))='STRING'
                        THEN TRIM(JSON_UNQUOTE(JSON_EXTRACT(data_snapshot,'$.issueType'))) ELSE '' END AS BINARY)
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: SQL/JSON issueType conflict; run 01_precheck.sql; no source is chosen';
    END IF;
    INSERT INTO axon_v101_current_ids
        SELECT i.id,m.new_type FROM dii_replay_database_issue i
        JOIN axon_v101_type_map m ON CAST(TRIM(i.issue_type) AS BINARY)=CAST(m.old_type AS BINARY);
    -- Reference the temporary mapping once; MySQL cannot reopen temporary tables within one statement.
    INSERT INTO axon_v101_history_ids
        SELECT DISTINCT roots.id FROM (
            SELECT id,JSON_UNQUOTE(JSON_EXTRACT(before_snapshot,'$.issueType')) AS issue_type FROM dii_replay_database_issue_history
            UNION ALL SELECT id,JSON_UNQUOTE(JSON_EXTRACT(after_snapshot,'$.issueType')) FROM dii_replay_database_issue_history
            UNION ALL SELECT id,JSON_UNQUOTE(JSON_EXTRACT(incoming_snapshot,'$.issueType')) FROM dii_replay_database_issue_history
        ) roots JOIN axon_v101_type_map m
          ON CAST(TRIM(roots.issue_type) AS BINARY)=CAST(m.old_type AS BINARY);
    SELECT COUNT(*) INTO v_current_count FROM axon_v101_current_ids;
    SELECT COUNT(*) INTO v_history_count FROM axon_v101_history_ids;
    IF EXISTS (SELECT 1 FROM dii_replay_database_issue i JOIN axon_v101_current_ids ids ON ids.id=i.id
               WHERE i.version>=9223372036854775807) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: current issue version would overflow; no rows changed';
    END IF;

    -- JSON_SET parses numeric literals; DOUBLE/oversized integers can silently lose precision.
    -- Only snapshots whose own root type will change need this conservative raw-text guard.
    -- Strip complete JSON strings (including escaped quotes/backslashes) with regex "([^"\\]|\\.)*".
    -- Hex keeps that regex independent of the session's NO_BACKSLASH_ESCAPES mode.
    -- Remaining numeric tokens may only be nonnegative <=19 digits or negative <=18 digits.
    IF EXISTS (
        SELECT 1 FROM (
            SELECT data_snapshot AS snapshot FROM dii_replay_database_issue
            UNION ALL SELECT before_snapshot FROM dii_replay_database_issue_history WHERE before_snapshot IS NOT NULL
            UNION ALL SELECT after_snapshot FROM dii_replay_database_issue_history
            UNION ALL SELECT incoming_snapshot FROM dii_replay_database_issue_history WHERE incoming_snapshot IS NOT NULL
        ) snapshots JOIN axon_v101_type_map m
          ON CAST(TRIM(JSON_UNQUOTE(JSON_EXTRACT(snapshots.snapshot,'$.issueType'))) AS BINARY)=CAST(m.old_type AS BINARY)
        WHERE REGEXP_LIKE(REGEXP_REPLACE(snapshots.snapshot,
                    CONVERT(0x22285b5e225c5c5d7c5c5c2e292a22 USING utf8mb4),''),
                          '[0-9][.eE]|-[0-9]{19,}|[0-9]{20,}')
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: unsafe numeric literal in rename candidate; run 01_precheck.sql; no rows changed';
    END IF;

    SET @axon_v101_sql=CONCAT('SELECT COUNT(*) INTO @axon_v101_conflicts FROM dii_replay_database_issue i ',
        'JOIN axon_v101_current_ids ids ON ids.id=i.id JOIN dii_replay_db_issue_type_v101_backup b ON b.id=i.id WHERE NOT (',v_current_equal,')');
    PREPARE axon_v101_stmt FROM @axon_v101_sql;
    EXECUTE axon_v101_stmt;
    DEALLOCATE PREPARE axon_v101_stmt;
    IF @axon_v101_conflicts<>0 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: current first-backup content conflict; backup was not overwritten';
    END IF;
    SET @axon_v101_sql=CONCAT('SELECT COUNT(*) INTO @axon_v101_conflicts FROM dii_replay_database_issue_history i ',
        'JOIN axon_v101_history_ids ids ON ids.id=i.id JOIN dii_replay_db_issue_hist_v101_backup b ON b.id=i.id WHERE NOT (',v_history_equal,')');
    PREPARE axon_v101_stmt FROM @axon_v101_sql;
    EXECUTE axon_v101_stmt;
    DEALLOCATE PREPARE axon_v101_stmt;
    IF @axon_v101_conflicts<>0 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: history first-backup content conflict; backup was not overwritten';
    END IF;
    INSERT INTO dii_replay_db_issue_type_v101_backup
        SELECT i.* FROM dii_replay_database_issue i JOIN axon_v101_current_ids ids ON ids.id=i.id
        LEFT JOIN dii_replay_db_issue_type_v101_backup b ON b.id=i.id WHERE b.id IS NULL;
    INSERT INTO dii_replay_db_issue_hist_v101_backup
        SELECT i.* FROM dii_replay_database_issue_history i JOIN axon_v101_history_ids ids ON ids.id=i.id
        LEFT JOIN dii_replay_db_issue_hist_v101_backup b ON b.id=i.id WHERE b.id IS NULL;

    UPDATE dii_replay_database_issue i JOIN axon_v101_current_ids ids ON ids.id=i.id
       SET i.issue_type=ids.new_type, i.data_snapshot=JSON_SET(i.data_snapshot,'$.issueType',ids.new_type),
           i.version=i.version+1;
    IF ROW_COUNT()<>v_current_count THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: current update count mismatch; rolled back';
    END IF;
    -- Separate updates avoid MySQL temporary-table reopen errors. Only each root issueType changes.
    UPDATE dii_replay_database_issue_history h JOIN axon_v101_type_map m
        ON CAST(TRIM(JSON_UNQUOTE(JSON_EXTRACT(h.before_snapshot,'$.issueType'))) AS BINARY)=CAST(m.old_type AS BINARY)
       SET h.before_snapshot=JSON_SET(h.before_snapshot,'$.issueType',m.new_type);
    UPDATE dii_replay_database_issue_history h JOIN axon_v101_type_map m
        ON CAST(TRIM(JSON_UNQUOTE(JSON_EXTRACT(h.after_snapshot,'$.issueType'))) AS BINARY)=CAST(m.old_type AS BINARY)
       SET h.after_snapshot=JSON_SET(h.after_snapshot,'$.issueType',m.new_type);
    UPDATE dii_replay_database_issue_history h JOIN axon_v101_type_map m
        ON CAST(TRIM(JSON_UNQUOTE(JSON_EXTRACT(h.incoming_snapshot,'$.issueType'))) AS BINARY)=CAST(m.old_type AS BINARY)
       SET h.incoming_snapshot=JSON_SET(h.incoming_snapshot,'$.issueType',m.new_type);

    SET @axon_v101_sql=CONCAT('SELECT COUNT(*) INTO @axon_v101_conflicts FROM dii_replay_database_issue i ',
        'JOIN axon_v101_current_ids ids ON ids.id=i.id JOIN dii_replay_db_issue_type_v101_backup b ON b.id=i.id WHERE NOT (',
        v_current_unchanged,' AND CAST(i.issue_type AS BINARY)=CAST(ids.new_type AS BINARY)',
        ' AND i.version=b.version+1 AND JSON_REMOVE(i.data_snapshot,''$.issueType'') <=> JSON_REMOVE(b.data_snapshot,''$.issueType'')',
        ' AND JSON_UNQUOTE(JSON_EXTRACT(i.data_snapshot,''$.issueType''))=ids.new_type)');
    PREPARE axon_v101_stmt FROM @axon_v101_sql;
    EXECUTE axon_v101_stmt;
    DEALLOCATE PREPARE axon_v101_stmt;
    IF @axon_v101_conflicts<>0 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: current preservation/version verification failed; rolled back';
    END IF;
    SET @axon_v101_sql=CONCAT('SELECT COUNT(*) INTO @axon_v101_conflicts FROM dii_replay_database_issue_history i ',
        'JOIN axon_v101_history_ids ids ON ids.id=i.id JOIN dii_replay_db_issue_hist_v101_backup b ON b.id=i.id WHERE NOT (',
        v_history_unchanged,
        ' AND (JSON_REMOVE(i.before_snapshot,''$.issueType'') <=> JSON_REMOVE(b.before_snapshot,''$.issueType''))',
        ' AND (JSON_REMOVE(i.after_snapshot,''$.issueType'') <=> JSON_REMOVE(b.after_snapshot,''$.issueType''))',
        ' AND (JSON_REMOVE(i.incoming_snapshot,''$.issueType'') <=> JSON_REMOVE(b.incoming_snapshot,''$.issueType'')))');
    PREPARE axon_v101_stmt FROM @axon_v101_sql;
    EXECUTE axon_v101_stmt;
    DEALLOCATE PREPARE axon_v101_stmt;
    IF @axon_v101_conflicts<>0 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: history non-classification preservation failed; rolled back';
    END IF;
    IF EXISTS (
        SELECT 1 FROM (
            SELECT issue_type AS issue_type FROM dii_replay_database_issue
            UNION ALL SELECT JSON_UNQUOTE(JSON_EXTRACT(before_snapshot,'$.issueType')) FROM dii_replay_database_issue_history
            UNION ALL SELECT JSON_UNQUOTE(JSON_EXTRACT(after_snapshot,'$.issueType')) FROM dii_replay_database_issue_history
            UNION ALL SELECT JSON_UNQUOTE(JSON_EXTRACT(incoming_snapshot,'$.issueType')) FROM dii_replay_database_issue_history
        ) remaining JOIN axon_v101_type_map m ON CAST(TRIM(remaining.issue_type) AS BINARY)=CAST(m.old_type AS BINARY)
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='V101: old root classification remains; rolled back';
    END IF;
    COMMIT;
    DROP TEMPORARY TABLE axon_v101_current_ids;
    DROP TEMPORARY TABLE axon_v101_history_ids;
    DROP TEMPORARY TABLE axon_v101_type_map;
    SELECT v_current_count AS current_rows_renamed,v_history_count AS history_rows_renamed;
END$$
DELIMITER ;
CALL axon_rename_database_issue_types_v101();
DROP PROCEDURE axon_rename_database_issue_types_v101;
