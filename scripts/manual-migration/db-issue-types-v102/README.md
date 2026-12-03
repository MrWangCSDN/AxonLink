# 数据库问题分类 V102 人工迁移

本包将**当前问题与全部历史快照的根问题类型一起改名**。仅连接应用 `dao-index-analysis.result-datasource` 对应的 AxonLink 结果库；不对上传文件来源库、登记目标库或 GaussDB 执行。应用不会自动执行本脚本。

| 原类型（TRIM 后精确匹配） | 新类型 |
| --- | --- |
| 修改比对规则、合理差异、不参与比对 | 设计差异问题 |

三种旧**问题类型**在所有状态下统一归并，包含无需处理、已修复、不参与比对及其他自动或手工状态；不增加状态条件。`issue_status='不参与比对'` 是另一字段，其隐藏和不可编辑规则保持，脚本不改状态。其余全部非映射类型保持原值，最终应用目录为 10 类；无需处理的可选类型仅为“设计差异问题”。

**执行前置：未执行 V101 的部署必须先执行原版 V101，再执行 V102；已经成功执行 V101 的部署只执行 V102。** V102 不补做 V101 的十种旧名归并。此前交付的 V101 SQL 与支持脚本全部冻结。本 ZIP 的 `prerequisites/V101__rename_replay_database_issue_types.sql` 是原版 SQL 的逐字节副本，仅供尚未执行 V101 的部署按顺序使用，不会被 V102 自动调用。

## 执行顺序

1. 进入维护窗口，暂停数据库问题导入、编辑、审核及其他直接写表工具；核对所选数据库并另做可恢复的常规备份。确认相关既有结构和 V101 已安装（未执行则先按原 V101 执行说明完成并验收），使用 MySQL 8.0+、InnoDB、mysql 命令行客户端。
2. 用 `--default-character-set=utf8mb4`、显式数据库名运行 `01_precheck.sql` 并保存输出。三个阻断结果集必须为空，三张业务/锁表必须为 InnoDB，锁行 `id=1` 必须存在。检查类型数量和最大 version 行。不要输出或传播原始敏感快照。
3. 使用同一数据库执行完整 `V102__merge_replay_database_issue_design_difference_types.sql`（ZIP 中位于 `02_migrate.sql`）。**不要使用 `--force`，不要逐段挑选执行，也不要在其他未提交业务事务内执行。** 当前库内会先创建两个备份表，然后建立一次性存储过程、调用并删除。必须具备 **CREATE ROUTINE、ALTER ROUTINE、EXECUTE、CREATE** 以及业务表/备份表的 SELECT、INSERT、UPDATE、事务和临时表权限。`DELIMITER` 是 mysql 客户端指令；普通 JDBC/通用 SQL 执行器不能直接整文件发送。
4. 保存最后的 `current_rows_renamed / history_rows_renamed` 数量，执行 `01_precheck.sql` 与 `03_verify.sql`，阻断结果必须为空。历史数量按历史行去重，一行最多三个根字段改名。完成核验后发布配套后端/前端并恢复写入，避免旧版本继续提交旧分类。

示例（主机、用户和库名请替换为已核对的结果库，密码交由客户端交互输入）：

```sh
mysql --default-character-set=utf8mb4 --host=RESULT_HOST --user=MIGRATION_USER --password RESULT_DATABASE < 01_precheck.sql
mysql --default-character-set=utf8mb4 --host=RESULT_HOST --user=MIGRATION_USER --password RESULT_DATABASE < 02_migrate.sql
mysql --default-character-set=utf8mb4 --host=RESULT_HOST --user=MIGRATION_USER --password RESULT_DATABASE < 03_verify.sql
```

## 变更与保护范围

- 当前仅修改 `dii_replay_database_issue.issue_type`、`data_snapshot` 根 `$.issueType`，以及实际改名行的 SQL `version + 1`。JSON 内既有 version 等其他字段保留。旧编辑请求带旧 SQL version 时会被现有乐观锁拒绝。
- 历史仅修改 `dii_replay_database_issue_history.before_snapshot / after_snapshot / incoming_snapshot` 各自的根 `$.issueType`；不新增历史事件，不改问题 ID、操作人、操作时间、导入标志等元数据。
- 仅根分类值匹配旧名才更新。备注里的同名文字、嵌套 `issueType`、分析、方案、状态、审核、修复/计划日期及其他 JSON 值保持原语义。**MySQL JSON_SET 可能重新排版 JSON，不能按字节比较已改名快照。** 未命中改名的快照按原字符串保留，缺失/null 根字段保留。当前 SQL 非空而根字段缺失/null 属于冲突，必须人工核查。
- 所有当前与历史非空快照统一预检：坏 JSON、根非对象、根分类不是字符串/null，以及当前 SQL/JSON 分类（TRIM 后）不一致时，整批拒绝；不自动选定真源或改正冲突。version 溢出也拒绝。预检输出只包含来源、行 ID 和类型，不打印完整快照。
- 为避免 MySQL `JSON_SET` 解析数值时舍入，**自动迁移只支持数值为标准整数字面量的候选快照**：非负整数最多 19 位（包含 Java long 最大值），负整数最多 18 位。实际根分类待改名的快照中，只要任何层级包含小数、科学计数法、20 位及以上整数或负号后 19 位及以上整数，即以 `UNSAFE_NUMERIC_LITERAL` 整批拒绝；由 DBA 在保留原始文本及数值精度的前提下另行处理，不自动转换数值。检查先剥离完整 JSON 字符串，字符串/备注/字段名中的数字和转义引号不触发阻断，null/boolean 也不触发。根分类不命中改名的快照即使有小数也不受此项阻断，按原字节保留。
- 事务开始后取得现有 `dii_replay_database_issue_write_lock(id=1)` 行锁，与应用写流程串行化。直接 SQL 工具必须遵守维护窗口；行锁不会阻止所有绕过应用的任意写法。

## 备份、失败与重跑

备份表为 `dii_replay_db_issue_type_v102_backup` 和 `dii_replay_db_issue_hist_v102_backup`，用 `CREATE TABLE ... LIKE` 在事务**之前**建立，不让 MySQL DDL 隐式提交破坏迁移原子性。事务中只备份本次实际改名候选的完整原始行，包含部署自行增加的列。备份行按原 ID 首次写入；已有同 ID 候选的**每列原值**必须一致，任何不同都会拒绝，绝不覆盖首份备份。备份表结构不兼容或业务/备份表不是 InnoDB 也会拒绝。

当前与历史备份插入、分类更新和验证在**同一事务**内，错误由 `EXIT HANDLER` 自动 ROLLBACK 并抛出。失败时可能保留空备份表和已创建的单次过程；这不是已完成迁移，先看错误和预检结果。重跑完整文件会重新创建同名过程并重新核查备份；不要为了让脚本通过而删掉已有备份。成功重跑若没有新旧名数据应输出 `0 / 0`，version 不再增加、首份备份不变。

成功后保留两张备份表直到现场验收和备份留存周期结束。紧急恢复应在停止写入后由 DBA 根据备份逐行审查：当前迁移后可能已发生人工编辑，不应直接整表覆盖，也不应把 SQL version 倒退使旧编辑请求重新有效。本包不提供会覆盖后续业务编辑的盲目回滚脚本。

## 本机隔离验证与打包

`test_loopback.py` 只允许本机 TCP `127.0.0.1`，使用 `mysql --no-defaults`、随机 `codex_test_db_types_v102_*` schema，最终删除该 schema；不会使用项目数据库配置或连接现场。默认本机 root 无密码。它直接执行交付 SQL，沿用 V101 的数据保护用例，并验证三旧类型 × 九状态矩阵、历史三根字段、报表数量守恒及 V101→V102 连续执行。已改名行只增加一次 SQL version；状态、审核、修复和计划日期保持。

```sh
python3 test_loopback.py --output /tmp/db-issue-types-v102-test.json
python3 package.py --output /tmp/db-issue-types-v102.zip
```

ZIP 包中的 `02_migrate.sql` 必须与仓库 V102 逐字节相同；`package.py` 从仓库唯一源生成该文件与 SHA256 清单。本 README 是执行说明，工程设计的唯一来源仍在 Obsidian。
