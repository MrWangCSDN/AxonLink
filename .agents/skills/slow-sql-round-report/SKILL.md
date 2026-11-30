---
name: slow-sql-round-report
description: 按指定 CCBS 慢 SQL 导入轮次领取观测，调用 slow-sql-optimizer 逐条诊断，通过 AxonLink Agent API 回传优化意见及与其一一对应的周报内容，并续作中断的轮次。
---

# CCBS 慢 SQL 轮次回传

用户指定要分析并回传的平台和轮次时使用。宿主需要能访问该平台，同时安装本 Skill 和 `slow-sql-optimizer`。下列命令从本 Skill 目录运行。

## 选择平台与凭据

本机已配好时，可直接运行 `python scripts/round_api.py rounds`。用户需要查看本机签发的口令时，可在自己的编辑器中打开 Skill 根目录的 JSON，查看 `token` 字段。脚本负责读取并发送凭据，命令、报告和聊天都无需包含其值。[打开本机 Agent 配置](agent.local.json)

- **本地配置。** 两个宿主环境变量均未设置时，脚本从自身所属的 Skill 目录读取 `agent.local.json`。其中 `baseUrl` 填平台根地址，本机预置为 `http://127.0.0.1:8123`；`token` 填与该平台匹配的 Agent 口令。
- **环境变量。** 宿主同时提供非空的 `AXONLINK_BASE_URL` 和 `DII_SLOW_SQL_AGENT_TOKEN` 时，脚本优先使用这对地址和口令。若只设置一项，或任一已设变量的值为空，脚本会在发出网络请求前报错。补齐二者，或清除两项后使用完整本地配置。
- **迁移。** 将本 Skill 完整目录和 `slow-sql-optimizer` 安装到目标宿主。本地 JSON 由 Git 忽略，使用克隆或打包交付时需单独配置。访问同一平台时，可通过受控渠道复制该 JSON，并按新宿主实际可达的平台地址调整 `baseUrl`；切换平台时同时更换地址和对应口令。跨主机使用可信 HTTPS 入口。

## 取得本轮目标

1. 用 `python scripts/round_api.py rounds` 查询平台已导入的轮次，按返回的总数继续翻页。使用用户指定的轮次及其来源环境。报告周使用观测所属周的周一，优先沿用平台已绑定的周。历史来源和归属周都无法从平台或任务材料确定时，向发起人核实缺失项。
2. 用实际值运行 `python scripts/round_api.py open --round ROUND --environment ENV --week-start YYYY-MM-DD --skill-version VERSION --source-version N`。VERSION 取实际诊断 Skill 入口标明的版本，N 取上一步该轮的 sourceVersion。若平台提示已重导，重新读取并核对输入。保存返回的 `runId` 和 `sourceVersion`。同一输入和版本续作时沿用已有 run；明确要求重新分析或改正已提交的结论时才使用新的 `--revision`。
3. 用 `python scripts/round_api.py targets RUN_ID --page 1 --size 50` 读取冻结清单。后续页沿用相同分页大小，逐条处理 `PENDING`。轮次列表、慢 SQL 页面及其 Excel 导出的显示条件均不参与任务计数。

## 一条观测提交一份结果

把目标的原 SQL、代表参数、来源、次数和最大耗时交给 `slow-sql-optimizer`。按该 Skill 绑定已授权的数据源或使用已有材料取证。这里的一条目标代表同轮聚合观测，参数属于最大耗时代表行。历史锁等待、历史计划与量化收益需要各自的证据。保留具体 SQL 片段和可追溯的脱敏观察。

在一个 UTF-8 JSON 对象中填写以下字段；`runId` 和 `targetId` 必须来自当前目标，禁止按行号、排序或相似 SQL 猜测。

| 字段 | 写入内容 |
| --- | --- |
| `runId`、`targetId` | 平台给出的分析版本编号和目标编号。两个编号与内容一起保留，便于重试。 |
| `status` | `ANALYZED` 已有依据给出改法或维持现状；`NEEDS_EVIDENCE` 仍需具体取证；`UNUSABLE` 输入无法支撑分析。 |
| `summary`、`evidence` | 对本条 SQL 的判断，支撑判断的观察、材料来源与适用范围。输入不足时写清现有材料与缺口。 |
| `recommendation`、`acceptance` | 可实施的改动与效果判据，或具体补证动作及如何据此作决定。 |
| `weeklyNote` | 给管理端周报的一段话，说明本条的影响、判断和下一步。与该条证据、结论、实际实施进度一致。 |

用 `python scripts/round_api.py submit ENTRY.json` 提交这条记录，也可用 `submit -` 从标准输入传入 UTF-8 JSON。脚本核对成功回执的 runId、targetId 和 status 后输出 JSON；标准输出重定向到文件或管道时采用 UTF-8。网络中断可重传完全相同的内容。平台提示已存在不同结果时，读取目标核对已有回执；更正走新修订。每次提交即更新本轮管理页面和所属周报，无须人工再上传工作簿。

处理完全部页后再读取该 run 的目标状态，按清单报告各状态数量、剩余未处理及实际限制。发现该轮已重导时，向用户标出本次分析所用版本；分析新版时重新打开该轮，旧版的结果留在原 run。
