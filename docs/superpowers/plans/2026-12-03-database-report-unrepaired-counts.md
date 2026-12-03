# 数据库问题报表未修复统计实施计划

> **For agentic workers:** Use superpowers:executing-plans and superpowers:test-driven-development to implement the steps in order.

**Goal:** 问题总数、未处理、各问题类型及排查进度，仅统计当前缺陷修复日期为空的问题；上一批遗留采用相同未修复口径。

**Spec:** `/Users/java/obsidian/01 Engineering/axon-link-server/回放数据库问题清单-系统设计.md` 及现有数据模型/API接口追加《导出报表按未修复问题统计（2026-12-03）》。

**Architecture:** 在现有逐条原批次输入汇总中，仅为问题分类统计增加当前日期判空条件；原批交易量、表/字段差异与登记指标继续按原事实统计。

## Constraints

- 保留所选批次实际成员、最后导入正差异和排除不参与比对的既有范围。
- 日期取当前 SQL 投影，NULL、空串及去首尾空白后为空均计；不得根据状态或类型额外排除。
- `问题总数 = 未处理 + 各非空问题类型计数之和`，各领域和合计都满足。
- 上一批遗留仍为两批都正差异且当前日期空的交集，不把本批缺失ID算入。
- 不修改原始数据、不新增DDL、不更改交易日报周报或慢SQL报表，不承诺与未对齐范围的页面435相等。
- 保留刚同步的后端0543764、前端f57a917中的其他变更。

## Steps

- [x] 在MetricsTest先增加当前日期、状态/类型组合、原指标不变、类型总和与XLSX进度测试，运行并观察RED。
- [x] 在ReportService增加问题计数的日期条件，更新统计口径说明；前端仅补导出帮助文案。
- [x] 运行报表与数据库问题整组回归；验证新计数、遗留交集、零问题进度及原始指标不变。
- [x] 前端既有Page测试及独立构建；完成独立代码审查。
- [x] 按授权提交两仓库main并核对远端。

## Verification focus

- 无需处理/合理差异但日期为空仍计；有日期但状态打开也不计。
- 历史快照日期不能覆盖当前日期，历史批次重新导出使用当前日期。
- 不得通过提前return让已修复问题的原始表/字段事实消失。
- 未分类必须留在未处理，不能为了类型求和而丢弃。

## Ledger

- canonical设计gate已落盘；用户进一步明确遗留同口径、类型总和对账。
- 两仓库已pull --ff-only远程main：后端0543764，前端f57a917。
- RED：新增两项测试分别得到7而应5、1而应0，2失败0错误；日志 `/tmp/axon-db-report-unrepaired-red-20261203.log`。
- GREEN：报表8类57项，56通过、1专用MySQL门禁跳过；数据库问题全组26类239项，238通过、同1项跳过，无失败/错误，新增测试全部执行。日志 `/tmp/axon-db-report-unrepaired-{green,regression}-20261203.log`。
- 前端既有Page测试116/116通过，独立构建 `/tmp/axon-db-issue-report-frontend.679iOQ` 成功；仅改导出说明，未写后端static。
- 独立只读审查无缺陷；验证范围包括当前日期优先、未分类守恒、遗留交集及Excel80%进度、原始表/字段事实保留。无需DDL，未执行内网部署。
- 已推送main：后端功能提交 `78ccb30`、前端配套说明 `ebc9c8b`；保留同步所得的其他慢SQL变更。
