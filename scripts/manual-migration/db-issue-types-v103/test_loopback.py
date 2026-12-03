#!/usr/bin/env python3
"""Execute the actual manual migration only in a random, disposable loopback MySQL schema."""
import argparse
import collections
import copy
import datetime
import json
import pathlib
import subprocess
import time
import uuid

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parents[2]
MIGRATION = HERE / "02_migrate.sql"
if not MIGRATION.exists():
    MIGRATION = REPO / "src/main/resources/db/daoindex/V103__rename_replay_database_issue_peripheral_type.sql"
V101_MIGRATION = HERE / "prerequisites/V101__rename_replay_database_issue_types.sql"
if not V101_MIGRATION.exists():
    V101_MIGRATION = REPO / "src/main/resources/db/daoindex/V101__rename_replay_database_issue_types.sql"
V102_MIGRATION = HERE / "prerequisites/V102__merge_replay_database_issue_design_difference_types.sql"
if not V102_MIGRATION.exists():
    V102_MIGRATION = REPO / "src/main/resources/db/daoindex/V102__merge_replay_database_issue_design_difference_types.sql"
MAPPING = {"外围问题": "非核心问题"}
RETAINED = ["联机代码问题", "批量代码问题", "迁移数据问题", "前序交易问题", "批量执行问题", "基础参数问题", "设计差异问题", "非核心问题", "比对主键问题", "其他问题", "未登记的历史类型", ""]
BASE_SCHEMA = """
CREATE TABLE dii_replay_database_issue (
 id BIGINT PRIMARY KEY,issue_id VARCHAR(600) NOT NULL,table_name VARCHAR(256) NOT NULL,
 table_comment VARCHAR(1000),domain_name VARCHAR(128) NOT NULL,owner_display VARCHAR(256),
 issue_level VARCHAR(32) NOT NULL,field_name VARCHAR(256),difference_count BIGINT NOT NULL,
 batch_no VARCHAR(128) NOT NULL,batch_date DATE NOT NULL,issue_status VARCHAR(32) NOT NULL,
 issue_type VARCHAR(128),version BIGINT NOT NULL DEFAULT 0,data_snapshot LONGTEXT NOT NULL,
 review_status VARCHAR(32) NOT NULL DEFAULT '',review_reason VARCHAR(500) NOT NULL DEFAULT '',
 defect_repair_date VARCHAR(32) NOT NULL DEFAULT '',cooperation_person_display VARCHAR(256) NOT NULL DEFAULT '',
 total_528 BIGINT NOT NULL DEFAULT 0,total_ccbs BIGINT NOT NULL DEFAULT 0,planned_completion_date DATE NULL,
 deployment_extra VARCHAR(64) DEFAULT 'deployment-specific',UNIQUE KEY(issue_id)) ENGINE=InnoDB;
CREATE TABLE dii_replay_database_issue_history (
 id BIGINT PRIMARY KEY,issue_id BIGINT NOT NULL,batch_no VARCHAR(128) NOT NULL,operation_type VARCHAR(64) NOT NULL,
 operation_at DATETIME(3) NOT NULL,operator_username VARCHAR(128),operator_name VARCHAR(128),
 import_event TINYINT(1) NOT NULL DEFAULT 0,before_snapshot LONGTEXT,after_snapshot LONGTEXT NOT NULL,
 incoming_snapshot LONGTEXT,deployment_extra VARCHAR(64) DEFAULT 'history-extra') ENGINE=InnoDB;
CREATE TABLE dii_replay_database_issue_write_lock(id INT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO dii_replay_database_issue_write_lock VALUES(1);
"""


def quote(value):
    if value is None:
        return "NULL"
    return "CONVERT(0x" + str(value).encode("utf-8").hex() + " USING utf8mb4)" if value != "" else "''"


class Fixture:
    def __init__(self, port):
        self.name = "codex_test_db_types_v103_" + uuid.uuid4().hex
        self.command = ["mysql", "--no-defaults", "--protocol=TCP", "--host=127.0.0.1", f"--port={port}",
                        "--user=root", "--default-character-set=utf8mb4", "--batch", "--raw", "--skip-column-names"]
        self.run(f"CREATE DATABASE `{self.name}` CHARACTER SET utf8mb4", database=False)
        try:
            self.run(BASE_SCHEMA)
        except BaseException:
            self.close()
            raise

    def run(self, sql, expected_success=True, database=True):
        result = subprocess.run(self.command + ([self.name] if database else []), input=sql,
                                text=True, capture_output=True, timeout=45)
        if expected_success:
            assert result.returncode == 0, result.stderr
        else:
            assert result.returncode != 0, "Expected the migration to reject fixture data"
        return result

    def close(self):
        self.run(f"DROP DATABASE IF EXISTS `{self.name}`", database=False)

    def migrate(self, expected_success=True):
        return self.run(MIGRATION.read_text(), expected_success)

    def rows(self, table):
        columns = self.run(f"SHOW COLUMNS FROM `{table}`").stdout.splitlines()
        names = [line.split("\t")[0] for line in columns]
        args = ",".join(quote(name) + ",`" + name + "`" for name in names)
        return [json.loads(line) for line in self.run(f"SELECT JSON_OBJECT({args}) FROM `{table}` ORDER BY id").stdout.splitlines()]

    def seed(self):
        all_types = list(MAPPING) + RETAINED
        for index, issue_type in enumerate(all_types, 1):
            # Whitespace, descriptions, nested types and arbitrary fields exercise root-only replacement.
            snapshot_type = " " + issue_type + " " if index == 1 else issue_type
            snapshot = {"issueType": snapshot_type, "issueStatus": "无需处理", "version": 3, "differenceCount": 17,
                        "remark": "外围问题和规则差异不能改备注", "nested": {"issueType": "外围问题"},
                        "reviewStatus": "已审核", "reviewReason": "规则差异说明", "defectRepairDate": "2026-11-30",
                        "plannedCompletionDate": "2026-12-31", "numbers": [9007199254740993, 125], "extra": None}
            status = ["打开", "无需处理", "修复待验证", "已修复", "不参与比对"][index % 5]
            repair_date = "2026-11-30" if index % 3 == 0 else ""
            self.run("INSERT INTO dii_replay_database_issue(id,issue_id,table_name,table_comment,domain_name,owner_display,"
                     "issue_level,field_name,difference_count,batch_no,batch_date,issue_status,issue_type,version,data_snapshot,"
                     "review_status,review_reason,defect_repair_date,cooperation_person_display,total_528,total_ccbs,planned_completion_date) VALUES("
                     f"{index},{quote('issue-'+str(index))},'test_table','表','领域','甲','字段级','amount',17,'DB20261203-01','2026-12-03',"
                     f"{quote(status)},{quote(issue_type)},{100+index},{quote(json.dumps(snapshot, ensure_ascii=False, indent=1))},"
                     f"'已审核','原审核原因',{quote(repair_date)},'乙',100,117,'2026-12-31')")
            before = copy.deepcopy(snapshot)
            after = copy.deepcopy(snapshot)
            incoming = copy.deepcopy(snapshot)
            if index <= len(MAPPING):
                before["issueType"] = list(MAPPING)[(index + 1) % len(MAPPING)]
                after["issueType"] = list(MAPPING)[(index + 2) % len(MAPPING)]
                incoming["issueType"] = list(MAPPING)[(index + 3) % len(MAPPING)]
            self.run("INSERT INTO dii_replay_database_issue_history(id,issue_id,batch_no,operation_type,operation_at,operator_username,"
                     "operator_name,import_event,before_snapshot,after_snapshot,incoming_snapshot) VALUES("
                     f"{index},{index},'DB20261203-01','原导入','2026-12-03 10:11:12.345','old-user','原操作人',1,"
                     + ",".join(quote(json.dumps(item, ensure_ascii=False)) for item in (before, after, incoming)) + ")")
        # Missing/null roots and optional snapshots are retained, not synthesized.
        for index, snapshot in [(100, {}), (101, {"issueType": None})]:
            self.run("INSERT INTO dii_replay_database_issue(id,issue_id,table_name,domain_name,issue_level,difference_count,batch_no,batch_date,"
                     f"issue_status,issue_type,data_snapshot) VALUES({index},'empty-{index}','test','','字段级',0,'DB20261203-01','2026-12-03',"
                     f"'新建',NULL,{quote(json.dumps(snapshot))})")
            self.run("INSERT INTO dii_replay_database_issue_history(id,issue_id,batch_no,operation_type,operation_at,after_snapshot) VALUES("
                     f"{index},{index},'DB20261203-01','空类型历史','2026-12-03 10:11:12.345',{quote(json.dumps(snapshot))})")
        self.run("INSERT INTO dii_replay_database_issue_history(id,issue_id,batch_no,operation_type,operation_at,after_snapshot) VALUES("
                 "200,100,'DB20261203-01','仅历史有旧分类','2026-12-03 10:11:12.345',"
                 + quote('{"issueType":" 外围问题 ","remark":"历史独立于当前"}') + ")")


def remap_snapshot(raw):
    if raw is None:
        return None
    parsed = json.loads(raw)
    value = parsed.get("issueType")
    if isinstance(value, str) and value.strip() in MAPPING:
        parsed["issueType"] = MAPPING[value.strip()]
    return parsed


def success_and_idempotency(fixture):
    fixture.seed()
    current_before = fixture.rows("dii_replay_database_issue")
    history_before = fixture.rows("dii_replay_database_issue_history")
    metrics_before = report_classification_metrics(current_before, history_before)
    result = fixture.migrate()
    assert result.stdout.strip() == "1\t2", result.stdout
    current_after = fixture.rows("dii_replay_database_issue")
    history_after = fixture.rows("dii_replay_database_issue_history")
    metrics_after = report_classification_metrics(current_after, history_after)
    expected_counts = collections.Counter()
    for issue_type, count in metrics_before["type_counts"].items():
        expected_counts[MAPPING.get(issue_type, issue_type)] += count
    assert metrics_before["issue_count"] > 0
    assert metrics_after["issue_count"] == metrics_before["issue_count"]
    assert metrics_after["unprocessed_count"] == metrics_before["unprocessed_count"]
    assert metrics_after["type_counts"] == dict(expected_counts)
    assert sum(metrics_after["type_counts"].values()) + metrics_after["unprocessed_count"] == metrics_after["issue_count"]
    current_candidates = []
    history_candidates = []
    for before, after in zip(current_before, current_after):
        expected = copy.deepcopy(before)
        if (before["issue_type"] or "").strip() in MAPPING:
            current_candidates.append(before)
            expected["issue_type"] = MAPPING[before["issue_type"].strip()]
            expected["version"] += 1
            expected["data_snapshot"] = remap_snapshot(before["data_snapshot"])
            observed = copy.deepcopy(after)
            observed["data_snapshot"] = json.loads(after["data_snapshot"])
            assert expected == observed, (expected, observed)
        else:
            assert before == after, (before, after)
    for before, after in zip(history_before, history_after):
        expected = copy.deepcopy(before)
        observed = copy.deepcopy(after)
        changed = False
        for field in ("before_snapshot", "after_snapshot", "incoming_snapshot"):
            expected[field] = remap_snapshot(before[field])
            observed[field] = None if after[field] is None else json.loads(after[field])
            if expected[field] != (None if before[field] is None else json.loads(before[field])):
                changed = True
            else:
                assert before[field] == after[field], "Unchanged snapshot bytes must be preserved"
        assert expected == observed, (expected, observed)
        if changed:
            history_candidates.append(before)
    assert current_candidates == fixture.rows("dii_replay_db_issue_type_v103_backup")
    assert history_candidates == fixture.rows("dii_replay_db_issue_hist_v103_backup")
    # An old editing session cannot overwrite a renamed row using the old optimistic-lock version.
    assert fixture.run("UPDATE dii_replay_database_issue SET issue_type='stale' WHERE id=1 AND version=101; SELECT ROW_COUNT();").stdout.strip() == "0"
    assert fixture.migrate().stdout.strip() == "0\t0"
    assert current_after == fixture.rows("dii_replay_database_issue")
    assert history_after == fixture.rows("dii_replay_database_issue_history")
    assert current_candidates == fixture.rows("dii_replay_db_issue_type_v103_backup")
    assert history_candidates == fixture.rows("dii_replay_db_issue_hist_v103_backup")
    fixture.run((HERE / "01_precheck.sql").read_text())
    fixture.run((HERE / "03_verify.sql").read_text())
    return {"report_before": metrics_before, "report_after": metrics_after}


def report_classification_metrics(current, history):
    """Report predicate: original positive difference, current non-excluded status and current empty repair date."""
    originals = {row["issue_id"]: row["incoming_snapshot"] for row in history if row["import_event"] == 1}
    types = collections.Counter()
    total = unprocessed = 0
    for row in current:
        raw = originals.get(row["id"], row["data_snapshot"])
        if raw is None or row["issue_status"] == "不参与比对":
            continue
        if json.loads(raw).get("differenceCount", 0) <= 0 or (row["defect_repair_date"] or "").strip():
            continue
        total += 1
        issue_type = (row["issue_type"] or "").strip()
        if issue_type:
            types[issue_type] += 1
        else:
            unprocessed += 1
    return {"issue_count": total, "unprocessed_count": unprocessed, "type_counts": dict(types)}


def rejection(fixture, mutation, expected_error):
    fixture.seed()
    fixture.run(mutation)
    before_current = fixture.rows("dii_replay_database_issue")
    before_history = fixture.rows("dii_replay_database_issue_history")
    before_backups = {}
    for name in ("dii_replay_db_issue_type_v103_backup", "dii_replay_db_issue_hist_v103_backup"):
        exists = fixture.run("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=" + quote(name)).stdout.strip()
        before_backups[name] = fixture.rows(name) if exists == "1" else []
    result = fixture.migrate(expected_success=False)
    assert expected_error in result.stderr, result.stderr
    assert before_current == fixture.rows("dii_replay_database_issue")
    assert before_history == fixture.rows("dii_replay_database_issue_history")
    for name, before in before_backups.items():
        assert before == fixture.rows(name), "Failed transaction must not create/overwrite backup rows"


def write_lock_is_honored(fixture, concurrent_conflict=False):
    fixture.seed()
    # Hold the same application lock; migration must wait, then succeed after its release.
    locker = subprocess.Popen(fixture.command + [fixture.name], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True)
    locker.stdin.write("START TRANSACTION; SELECT id FROM dii_replay_database_issue_write_lock WHERE id=1 FOR UPDATE; SELECT 'LOCKED';\n")
    if concurrent_conflict:
        locker.stdin.write("UPDATE dii_replay_database_issue SET data_snapshot=JSON_SET(data_snapshot,'$.issueType','其他问题') WHERE id=1;\n")
    locker.stdin.flush()
    # mysql buffers pipe output; a second connection's short lock timeout proves the first holds it.
    for _ in range(20):
        probe = fixture.run("SET SESSION innodb_lock_wait_timeout=1; START TRANSACTION; SELECT id FROM dii_replay_database_issue_write_lock WHERE id=1 FOR UPDATE; ROLLBACK;", expected_success=False)
        if "Lock wait timeout" in probe.stderr:
            break
        time.sleep(0.05)
    else:
        raise AssertionError("Could not establish fixture lock")
    migration = subprocess.Popen(fixture.command + [fixture.name], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, text=True)
    migration.stdin.write(MIGRATION.read_text())
    migration.stdin.close()
    time.sleep(0.5)
    try:
        assert migration.poll() is None, "Migration bypassed the application write lock"
    finally:
        locker.stdin.write("COMMIT;\n")
        locker.stdin.close()
        locker.wait(timeout=10)
    migration.wait(timeout=20)
    if concurrent_conflict:
        assert migration.returncode != 0, "Migration used a stale snapshot and overwrote a newly committed SQL/JSON conflict"
        assert "SQL/JSON issueType conflict" in migration.stderr.read()
        current = fixture.rows("dii_replay_database_issue")
        assert current[0]["issue_type"] == "外围问题"
        assert json.loads(current[0]["data_snapshot"])["issueType"] == "其他问题"
        assert current[0]["version"] == 101
        assert fixture.rows("dii_replay_db_issue_type_v103_backup") == []
        assert fixture.rows("dii_replay_db_issue_hist_v103_backup") == []
    else:
        assert migration.returncode == 0, migration.stderr.read()
        assert migration.stdout.read().strip() == "1\t2"


def identical_first_backups_are_reused(fixture):
    fixture.seed()
    fixture.run("CREATE TABLE dii_replay_db_issue_type_v103_backup LIKE dii_replay_database_issue; "
                "INSERT INTO dii_replay_db_issue_type_v103_backup SELECT * FROM dii_replay_database_issue WHERE id<=1; "
                "CREATE TABLE dii_replay_db_issue_hist_v103_backup LIKE dii_replay_database_issue_history; "
                "INSERT INTO dii_replay_db_issue_hist_v103_backup SELECT * FROM dii_replay_database_issue_history WHERE id<=1 OR id=200")
    current_backup = fixture.rows("dii_replay_db_issue_type_v103_backup")
    history_backup = fixture.rows("dii_replay_db_issue_hist_v103_backup")
    assert fixture.migrate().stdout.strip() == "1\t2"
    assert current_backup == fixture.rows("dii_replay_db_issue_type_v103_backup")
    assert history_backup == fixture.rows("dii_replay_db_issue_hist_v103_backup")


def supported_integers_strings_and_non_candidates_are_preserved(fixture):
    fixture.seed()
    snapshot = {"issueType": "外围问题", "longMax": 9223372036854775807, "positive19": 9999999999999999999,
                "negative18": -999999999999999999, "nested": {"value": 42}, "null": None, "true": True, "false": False,
                "quoted": 'escaped "number": 0.12345678901234567890123456789, 1e99, -1234567890123456789; backslash \\ end',
                "quoted_key_1.23e99": "123456789012345678901234567890"}
    raw = json.dumps(snapshot, ensure_ascii=False)
    non_candidate = '{"issueType":"联机代码问题","n":0.12345678901234567890123456789}'
    fixture.run("UPDATE dii_replay_database_issue SET data_snapshot=" + quote(raw) + " WHERE id=1; "
                "UPDATE dii_replay_database_issue SET data_snapshot=" + quote(non_candidate) + " WHERE id=2; "
                "UPDATE dii_replay_database_issue_history SET before_snapshot=" + quote(non_candidate) + " WHERE id=2")
    precheck = fixture.run((HERE / "01_precheck.sql").read_text())
    assert "UNSAFE_NUMERIC_LITERAL" not in precheck.stdout
    assert fixture.migrate().stdout.strip() == "1\t2"
    current = fixture.rows("dii_replay_database_issue")
    expected = copy.deepcopy(snapshot)
    expected["issueType"] = "非核心问题"
    assert json.loads(current[0]["data_snapshot"]) == expected
    assert current[1]["data_snapshot"] == non_candidate
    assert fixture.rows("dii_replay_database_issue_history")[1]["before_snapshot"] == non_candidate


def every_status_is_renamed_without_changing_workflow(fixture):
    fixture.seed()
    statuses = ["新建", "打开", "无需处理", "延后修复", "修复待验证", "重新打开", "已修复", "不参与比对", "分析中", "未知历史状态"]
    for offset, (issue_type, status) in enumerate((kind, state) for kind in MAPPING for state in statuses):
        row_id = 1000 + offset
        raw = json.dumps({"issueType": issue_type, "issueStatus": status, "differenceCount": 7,
                          "nested": {"issueType": issue_type}, "remark": issue_type + "为原始说明", "number": 123}, ensure_ascii=False)
        operation = "人工保存" if offset % 2 else "问题自动修复"
        fixture.run("INSERT INTO dii_replay_database_issue(id,issue_id,table_name,domain_name,issue_level,difference_count,batch_no,batch_date,"
                    "issue_status,issue_type,version,data_snapshot,review_status,review_reason,defect_repair_date,planned_completion_date) VALUES("
                    f"{row_id},'status-{row_id}','status_table','领域','字段级',7,'DB20261203-01','2026-12-03',"
                    + ",".join(quote(v) for v in (status, issue_type)) + ",7," + quote(raw)
                    + ",'已审核','原审核原因','2026-11-30','2026-12-31')")
        fixture.run("INSERT INTO dii_replay_database_issue_history(id,issue_id,batch_no,operation_type,operation_at,operator_username,operator_name,"
                    f"import_event,before_snapshot,after_snapshot,incoming_snapshot) VALUES({row_id},{row_id},'DB20261203-01',"
                    + quote(operation) + ",'2026-12-03 10:11:12.345','old-user','原操作人',1,"
                    + ",".join(quote(raw) for _ in range(3)) + ")")
    before_current = [row for row in fixture.rows("dii_replay_database_issue") if row["id"] >= 1000]
    before_history = [row for row in fixture.rows("dii_replay_database_issue_history") if row["id"] >= 1000]
    assert fixture.migrate().stdout.strip() == "11\t12"
    after_current = [row for row in fixture.rows("dii_replay_database_issue") if row["id"] >= 1000]
    after_history = [row for row in fixture.rows("dii_replay_database_issue_history") if row["id"] >= 1000]
    for before, after in zip(before_current, after_current):
        expected = copy.deepcopy(before)
        expected["issue_type"] = "非核心问题"
        expected["version"] += 1
        expected["data_snapshot"] = remap_snapshot(before["data_snapshot"])
        actual = copy.deepcopy(after)
        actual["data_snapshot"] = json.loads(after["data_snapshot"])
        assert expected == actual
    for before, after in zip(before_history, after_history):
        expected = copy.deepcopy(before)
        actual = copy.deepcopy(after)
        for field in ("before_snapshot", "after_snapshot", "incoming_snapshot"):
            expected[field] = remap_snapshot(before[field])
            actual[field] = json.loads(after[field])
        assert expected == actual
    assert fixture.migrate().stdout.strip() == "0\t0"
    return {"old_types": list(MAPPING), "statuses": statuses, "matrix_rows_verified": 10,
            "status_review_dates_and_operation_metadata_preserved": True}


def v101_v102_then_v103_preserves_all_migration_boundaries(fixture):
    fixture.seed()
    for row_id, issue_type in [(300, "528生产版本差异"), (301, "合理差异")]:
        raw = json.dumps({"issueType": issue_type, "differenceCount": 9, "remark": "各轮原始说明"}, ensure_ascii=False)
        fixture.run("INSERT INTO dii_replay_database_issue(id,issue_id,table_name,domain_name,issue_level,difference_count,batch_no,batch_date,"
                    "issue_status,issue_type,version,data_snapshot) VALUES("
                    f"{row_id},'legacy-{row_id}','legacy_table','领域','字段级',9,'DB20261203-01','2026-12-03','打开',"
                    + quote(issue_type) + ",0," + quote(raw) + ")")
        fixture.run("INSERT INTO dii_replay_database_issue_history(id,issue_id,batch_no,operation_type,operation_at,before_snapshot,after_snapshot,incoming_snapshot) "
                    f"VALUES({row_id},{row_id},'DB20261203-01','旧导入','2026-12-03 10:11:12.345',"
                    + ",".join(quote(raw) for _ in range(3)) + ")")
    assert fixture.run(V101_MIGRATION.read_text()).stdout.strip() == "1\t1"
    current_after_v101 = next(row for row in fixture.rows("dii_replay_database_issue") if row["id"] == 300)
    assert current_after_v101["issue_type"] == "外围问题" and current_after_v101["version"] == 1
    v101_current_backup = fixture.rows("dii_replay_db_issue_type_v101_backup")
    v101_history_backup = fixture.rows("dii_replay_db_issue_hist_v101_backup")
    assert fixture.run(V102_MIGRATION.read_text()).stdout.strip() == "1\t1"
    current_after_v102 = next(row for row in fixture.rows("dii_replay_database_issue") if row["id"] == 301)
    history_after_v102 = next(row for row in fixture.rows("dii_replay_database_issue_history") if row["id"] == 301)
    assert current_after_v102["issue_type"] == "设计差异问题" and current_after_v102["version"] == 1
    v102_current_backup = fixture.rows("dii_replay_db_issue_type_v102_backup")
    v102_history_backup = fixture.rows("dii_replay_db_issue_hist_v102_backup")
    assert fixture.migrate().stdout.strip() == "2\t3"
    final_300 = next(row for row in fixture.rows("dii_replay_database_issue") if row["id"] == 300)
    expected_300 = copy.deepcopy(current_after_v101)
    expected_300["issue_type"] = "非核心问题"
    expected_300["version"] = 2
    expected_300["data_snapshot"] = remap_snapshot(expected_300["data_snapshot"])
    final_300["data_snapshot"] = json.loads(final_300["data_snapshot"])
    assert expected_300 == final_300
    assert current_after_v102 == next(row for row in fixture.rows("dii_replay_database_issue") if row["id"] == 301)
    assert history_after_v102 == next(row for row in fixture.rows("dii_replay_database_issue_history") if row["id"] == 301)
    assert v101_current_backup == fixture.rows("dii_replay_db_issue_type_v101_backup")
    assert v101_history_backup == fixture.rows("dii_replay_db_issue_hist_v101_backup")
    assert v102_current_backup == fixture.rows("dii_replay_db_issue_type_v102_backup")
    assert v102_history_backup == fixture.rows("dii_replay_db_issue_hist_v102_backup")
    assert fixture.migrate().stdout.strip() == "0\t0"
    return {"v101_current_history_rows": [1, 1], "v102_current_history_rows": [1, 1],
            "v103_current_history_rows": [2, 3], "v101_v102_backups_unchanged": True}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    tests = [("all_current_and_history_mappings_preserve_other_values_and_repeat_safely", success_and_idempotency)]
    invalid_json = "UPDATE dii_replay_database_issue SET data_snapshot='invalid JSON' WHERE id=1"
    scenarios = [
        ("bad_current_json", invalid_json, "invalid/non-object JSON"),
        ("bad_history_json", "UPDATE dii_replay_database_issue_history SET incoming_snapshot='broken' WHERE id=1", "invalid/non-object JSON"),
        ("array_snapshot", "UPDATE dii_replay_database_issue_history SET before_snapshot='[]' WHERE id=1", "invalid/non-object JSON"),
        ("numeric_root_type", "UPDATE dii_replay_database_issue SET data_snapshot=JSON_SET(data_snapshot,'$.issueType',42) WHERE id=1", "non-string issueType"),
        ("sql_json_conflict", "UPDATE dii_replay_database_issue SET issue_type='其他问题' WHERE id=1", "SQL/JSON issueType conflict"),
        ("sql_with_missing_json_type", "UPDATE dii_replay_database_issue SET data_snapshot='{}' WHERE id=1", "SQL/JSON issueType conflict"),
        ("version_overflow", "UPDATE dii_replay_database_issue SET version=9223372036854775807 WHERE id=1", "version would overflow"),
        ("missing_lock_row", "DELETE FROM dii_replay_database_issue_write_lock WHERE id=1", "write-lock row id=1 is missing"),
        ("current_backup_conflict", "CREATE TABLE dii_replay_db_issue_type_v103_backup LIKE dii_replay_database_issue; INSERT INTO dii_replay_db_issue_type_v103_backup SELECT * FROM dii_replay_database_issue WHERE id=1; UPDATE dii_replay_db_issue_type_v103_backup SET deployment_extra='different' WHERE id=1", "current first-backup content conflict"),
        ("history_backup_conflict", "CREATE TABLE dii_replay_db_issue_hist_v103_backup LIKE dii_replay_database_issue_history; INSERT INTO dii_replay_db_issue_hist_v103_backup SELECT * FROM dii_replay_database_issue_history WHERE id=1; UPDATE dii_replay_db_issue_hist_v103_backup SET operator_name='different' WHERE id=1", "history first-backup content conflict"),
        ("backup_schema_conflict", "CREATE TABLE dii_replay_db_issue_type_v103_backup LIKE dii_replay_database_issue; ALTER TABLE dii_replay_db_issue_type_v103_backup ADD COLUMN incompatible INT", "backup schema differs"),
        ("history_update_failure_rolls_back_current_and_backups", "CREATE TRIGGER fail_history_update BEFORE UPDATE ON dii_replay_database_issue_history FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture history update failure'", "fixture history update failure"),
        ("non_transactional_current_table", "ALTER TABLE dii_replay_database_issue DROP INDEX issue_id,ENGINE=MyISAM", "must use InnoDB"),
        ("non_transactional_history_table", "ALTER TABLE dii_replay_database_issue_history ENGINE=MyISAM", "must use InnoDB"),
        ("non_transactional_write_lock", "ALTER TABLE dii_replay_database_issue_write_lock ENGINE=MyISAM", "must use InnoDB"),
        ("non_transactional_backup", "CREATE TABLE dii_replay_db_issue_type_v103_backup LIKE dii_replay_database_issue; ALTER TABLE dii_replay_db_issue_type_v103_backup DROP INDEX issue_id,ENGINE=MyISAM", "must use InnoDB"),
    ]
    for label, literal in [("high_precision_decimal", "0.12345678901234567890123456789"),
                           ("exponent", "1e3"), ("beyond_uint64", "18446744073709551616"),
                           ("negative_19_digits", "-1234567890123456789"), ("nested_decimal", '[{"n":0.1}]')]:
        raw = '{"issueType":"外围问题","n":' + literal + '}'
        scenarios.append((label, "UPDATE dii_replay_database_issue SET data_snapshot=" + quote(raw) + " WHERE id=1", "unsafe numeric literal"))
    for field in ("before_snapshot", "after_snapshot", "incoming_snapshot"):
        raw = '{"issueType":"外围问题","n":0.12345678901234567890123456789}'
        scenarios.append(("numeric_history_" + field, "UPDATE dii_replay_database_issue_history SET " + field + "=" + quote(raw) + " WHERE id=1", "unsafe numeric literal"))
    for name, mutation, message in scenarios:
        tests.append((name, lambda fixture, sql=mutation, expected=message: rejection(fixture, sql, expected)))
    tests.append(("application_write_lock_serializes_migration", write_lock_is_honored))
    tests.append(("write_lock_reads_latest_committed_conflicts", lambda fixture: write_lock_is_honored(fixture, True)))
    tests.append(("identical_first_backups_are_reused_without_overwrite", identical_first_backups_are_reused))
    tests.append(("supported_integers_escaped_strings_and_untouched_decimals", supported_integers_strings_and_non_candidates_are_preserved))
    tests.append(("peripheral_type_times_ten_statuses_preserve_workflow", every_status_is_renamed_without_changing_workflow))
    tests.append(("v101_v102_then_v103_sequence_and_backup_boundaries", v101_v102_then_v103_preserves_all_migration_boundaries))
    results = []
    failures = 0
    for name, test in tests:
        fixture = Fixture(args.port)
        started = time.monotonic()
        entry = {"test": name, "schema": fixture.name}
        try:
            evidence = test(fixture)
            entry["passed"] = True
            if evidence is not None:
                entry["evidence"] = evidence
        except BaseException as error:
            failures += 1
            entry.update(passed=False, error=str(error))
        finally:
            fixture.close()
            entry.update(schema_removed=True, seconds=round(time.monotonic() - started, 3))
        results.append(entry)
        print(json.dumps(entry, ensure_ascii=False), flush=True)
    report = {"utc": datetime.datetime.now(datetime.timezone.utc).isoformat(), "server": "127.0.0.1:" + str(args.port),
              "migration": str(MIGRATION), "tests": results, "passed": len(results)-failures, "failed": failures}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    raise SystemExit(1 if failures else 0)


if __name__ == "__main__":
    main()
