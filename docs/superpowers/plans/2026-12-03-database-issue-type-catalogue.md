# 数据库问题分类归并实施计划

> **For agentic workers:** Use superpowers:executing-plans and superpowers:test-driven-development. Frontend and migration work use independent files.

**Goal:** 按用户映射提供13种数据库问题分类，并交付当前和历史分类刷数脚本。

**Spec:** `/Users/java/obsidian/01 Engineering/axon-link-server/回放数据库问题清单-系统设计.md` 及数据模型/API接口的《问题分类归并与13类目录（2026-12-03）》与历史范围确认段。

## Constraints

- 仅数据库问题清单，不改交易问题清单或慢SQL分类。
- 外围问题只保留一个；设计差异问题保留原两类状态适用范围的并集。
- 合理差异仍仅无需处理/打开；不参与比对仍仅无需处理；编辑、审核权限原样。
- 分类总数、未处理、各类型和上一批遗留继续使用已完成的当前修复日期空口径。
- 迁移同时更新当前SQL列、当前JSON根issueType以及历史before/after/incoming根issueType。
- 只改分类；保留其它字段语义、问题ID及所有状态日期。当前受影响记录version加一，历史不改版本字段。
- 手工执行迁移，备份DDL在事务外，写锁串行、异常回滚、备份不覆盖、幂等；不添加运行时DDL或迁移API。
- 保留所有未知用户修改；前端node_modules软链接不提交；不用旧源码ZIP覆盖新交付。

## Steps

- [x] 基线同步并跑现有TypeRules；先补合法新分类保存/状态矩阵和旧名拒绝测试并观察RED。
- [x] 更新后端Types与必要现有合法fixture；按原API验证options、保存、历史及筛选。
- [x] 前端TDD更新共享设计差异的选项过滤及合法fixture，跑专项/完整前端与独立构建。
- [x] 提供V101及预检/备份/验证说明，在本机随机MySQL schema验证当前+历史刷数、幂等及失败保护。
- [x] 后端数据库问题整组回归、独立审查；按既有授权推送两个main并核对。
- [x] 将迁移脚本与说明打成独立ZIP，核对内容与校验和，交付升级执行顺序。

## Verification focus

- 设计差异在无需处理和可处理状态均可保存，合理差异与不参与比对边界不放开。
- 每个旧名称映射正确；保留项、新增项、未知类型和空值不被乱改。
- 当前SQL/JSON同步；历史只替换根issueType，备注及嵌套文本不受影响。
- 坏JSON、投影冲突、版本溢出或备份不一致不得导致部分刷数；重复执行不再增版本。
- 新旧分类迁移不能改变未修复问题总数，只合并类型数量且分类守恒。

## Ledger

- 已同步远程main：前端ebc9c8b、后端861660f，均Already up to date。
- 目录设计gate已落盘；用户明确选择当前与历史分类一起改名。
- 后端RED：旧目录对新类型/状态矩阵和旧名退役共55项预期不满足；GREEN数据库问题26类268项，267通过、1项既有专用MySQL报表门禁跳过，无失败/错误。
- 前端RED：154项中21项预期不满足；GREEN专项154/154、完整44文件1057/1057、独立构建 `/tmp/axon-db-issue-types-ui-20261203-1631` 通过。
- 目录和前端独立审查无发现；迁移审查发现高精度JSON数值会被JSON_SET舍入的P2，已复现RED并通过迁移前拒绝不稳定数值修复，GREEN及完整29/29隔离测试通过，全部随机schema已清理。未命中改名的快照保留原字节。
- 最终V101 SHA256：`ecf71711ac6a397d97a5b7fcac47dfdf1cde10e53f7deb2187165e6e89014fbb`；本机结果 `/tmp/db-issue-types-v101-test.json`。报表口径前后问题数10→10，类型归并计数守恒。
- 交付ZIP：`/Users/wangshanhe/.codex/visualizations/2026/11/26/01a2169f-b70f-70d1-a13f-9d9a23034f77/axon-db-issue-types-v101-20261203-7ojn5Y/axon-db-issue-types-v101-migration-20261203.zip`；SHA256 `a65ff2c6d85b1198271eca39fb5999d11ae7d902a65d5e3e33aeb24d17377675`。CRC、6项内嵌文件hash及02_migrate与仓库V101逐字节一致已核对。
- README明确结果库、MySQL8.0+、存储过程权限及维护窗口；执行顺序为01预检→02迁移自动备份→03验证→发布配套前后端并恢复写入。未在现场结果库执行迁移。
- 远程main经`git ls-remote`核对：后端实现`86a21947d4b95d723e710d25274d78283b30d389`，前端`92073ebab9dcb4af784a1e153950241be76cf95d`。重新fetch确认无远程新增后常规fast-forward推送，未force；前端原node_modules软链接保留未提交。
