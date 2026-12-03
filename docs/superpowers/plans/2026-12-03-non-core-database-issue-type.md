# 数据库外围问题更名非核心问题实施计划

> **For agentic workers:** Use TDD and completion verification; backend, frontend and migration files have separate owners.

**Goal:** 数据库问题清单的“外围问题”在全部状态、当前数据与历史快照中统一更名“非核心问题”。

**Architecture:** 后端10类目录更名一项，前端继续使用服务端目录并退休旧选项；新增V103人工迁移，不修改已交付V101/V102。

**Spec:** Obsidian `01 Engineering/axon-link-server/回放数据库问题清单-{系统设计,数据模型,API接口}.md` 最新《外围问题统一改为非核心问题（V103，2026-12-03）》补充。

## Constraints

- 用户已明确仅数据库问题；交易回放的问题目录、逻辑、报表、数据均不改。
- 全目录仍10类、位置保持，只替换外围问题→非核心问题；无需处理仍仅设计差异问题。
- 所有原可编辑的其他状态可选择非核心问题；不参与比对/已修复状态隐藏及编辑锁、审核、修复日期规则不改。
- V103仅此一项映射，覆盖所有状态、current SQL/data_snapshot根issueType与history三根，实际受影响current version++。
- V101/V102及全部支持脚本冻结原字节；未完成按V101→V102→V103顺序，已完成V102只执行V103。
- V103沿用现有事务、写锁、首份全行备份、坏数据拒绝、JSON数值精度保护、幂等；状态/审核/日期/ID/其他业务语义保持。
- 不连接内网、不启停8123、不覆盖既有交付，不提交node_modules；代码常规推送两个main。

## Review focus

- 新目录及编辑候选不保留外围，非核心在所有原可编辑状态可保存；无需处理仅设计。
- 旧外围编辑要求重选且保留人工字段；历史展示不靠前端别名掩盖未刷数。
- 当前/历史归并不改状态、日期或问题数；报告动态类型列随数据更名。
- 迁移保护与冻结V102仅版本和映射不同，原V101/V102任何字节不变。
- 交易回放仍保留其原外围问题，源码ZIP中的新静态前端与测试构建一致。

## Tasks

- [x] 先落盘设计gate，确认两main基线最新。
- [x] 后端TypeRules先RED：新10类、非核心各状态保存/历史/筛选、外围退休；Types最小更名后数据库问题整包GREEN。
- [x] 前端Page先RED后GREEN：新目录、非核心保存与旧值重选保人工字段；专项/全套及独立构建。
- [x] V103与v103脚本先RED旧脚本不满足→隔离MySQL完整GREEN，含全状态矩阵、历史、顺序、保护及守恒；核对两旧迁移12文件冻结。
- [x] 一轮新鲜只读审查，提交两main并核对远端。
- [x] 集成前端至实际后端static，交付新后端源码ZIP及独立V103迁移ZIP；核对CRC、hash、源文件与构建文件一致性，记录人工升级步骤与未内网执行。

## Ledger

- 用户异步确认范围为“仅数据库问题清单，含所有状态和历史”；交易问题保持。
- 基线：BE `1489657a51e8bdc6fe5ccabf98ac0debf7e4491c`，FE `15b50b544304c7fc5ce1b3b2d07556d70381a2c7`；fetch+ff-only确认最新。
- 后端TypeRules先RED：91项中7项断言失败（旧目录/旧名仍可用）、6项业务校验拒绝新名称，均符合预期，非编译或环境错误。日志`/tmp/axon-non-core-type-red-20261203.log`；生产改动仅数据库Types一项更名。
- 后端GREEN：dbissue整包26类288项，287通过、1项既有MySQL环境门禁跳过、0失败/错误；日志`/tmp/axon-non-core-type-green-20261203.log`。
- 前端RED20项预期失败→GREEN Page173/173、全量44文件1076/1076及独立生产构建`/tmp/axon-db-noncore-ui-build-20261203`通过，本地提交`ec0c3979cc63fbf1030b12d7b4c1108d58a6d865`。交易前后端相关文件相对基线无diff，原node_modules软链接保留未跟踪。
- V103本机隔离MySQL完整31/31、所有随机schema已删除；1类型×10状态的当前/历史三根、状态/审核/日期/元数据保留、版本、幂等、guard/备份/引擎/锁/回滚及101→102→103顺序均通过。报表问题数8→8、未处理1→1、分类数量守恒。root核对`/tmp/db-issue-types-v103-test.json`及源码SHA清单。
- V103 SQL SHA256：`59c1836fb09ce456993efc7ab2d70eeb7df3036affca458e0c28fbc594759aa1`；原V101/V102及支持12文件原字节保持，保护SQL仅版本与映射改变。
- 新鲜只读独立审查未发现可操作P1/P2，已确认交易隔离、旧迁移冻结、状态约束及迁移保护。
- 两main已常规fast-forward推送并经`git ls-remote`核对：后端实现`49f210bb6afd6ff96dc20dca1b684b15421e32f9`、前端`ec0c3979cc63fbf1030b12d7b4c1108d58a6d865`，未force。
- 最终前端已构建至实际后端static，237文件与测试独立构建逐字节一致；源码包1384文件与源工作区全相等，index8个本地资源存在，CRC/UTF8/安全唯一路径通过。交付目录`/Users/wangshanhe/.codex/visualizations/2026/11/26/01a2169f-b70f-70d1-a13f-9d9a23034f77/axon-noncore-20261203-sfz8bhdp/`，含新源码ZIP、V103迁移ZIP及外置verification/SHA；交付记录提交后再生成最终源码ZIP并重验。
- 独立V103包CRC、8个内嵌hash、V103 canonical及V101/V102 prerequisite原字节核对通过，SHA256为`a27238b82b602f2d04ba2e4541b3dd318b120a612d6c8d6aef01aba67574a0d7`。已完成V102仅运行V103；其他按101→102→103完成缺失项后发布新包，全部在结果库人工执行，尚未内网部署或刷数。
