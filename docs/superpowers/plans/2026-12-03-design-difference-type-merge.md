# 所有状态归并设计差异问题实施计划

> **For agentic workers:** Use superpowers:executing-plans and superpowers:test-driven-development. Frontend, backend and migration files have separate owners.

**Goal:** 将数据库问题全部状态的“修改比对规则”“合理差异”“不参与比对”三类统一归并“设计差异问题”，当前和历史数据同步改名。

**Architecture:** 继续由后端统一目录和状态校验，前端按同一规则展示；新增手工V102迁移，仅修改这三个分类值。既有已交付V101保持原字节。

**Tech Stack:** Java17/Spring JDBC、Vue/Vitest、MySQL8.0+手工SQL。

**Spec:** `/Users/java/obsidian/01 Engineering/axon-link-server/回放数据库问题清单-系统设计.md` 及同名数据模型/API三件套的“所有状态归并设计差异问题（2026-12-03）”补充。

## Constraints

- ALL按原顺序去除修改比对规则、合理差异、不参与比对，共10类；设计差异问题只出现一次。
- 无需处理只允许设计差异问题；其他可编辑状态允许全部10类。
- “不参与比对”作为issueStatus的既有隐藏/不可编辑规则不变；此处归并的是issueType。
- 已修复编辑锁、审核/状态/缺陷修复日期/邮件和权限规则保持；分类不决定修复状态。
- V102所有状态不加状态过滤；仅当前SQL分类、current根issueType和history三根issueType改名，受影响current version++。
- V101不可修改；未执行V101的旧版本先执行V101，再V102；已执行V101只执行V102。
- 迁移沿用V101事务、行锁、首次全行备份、数值精度保护和幂等规则；保留其他字段语义。
- 报表仍按当前修复日期空与批次交集口径，类型归并不能改变问题总数。
- 不改交易问题/BD、不连接内网、不启停8123服务、不提交node_modules。

## Review Focus

- 无需处理不能残留旧选项，后端不能继续接受旧名。
- 新建/重新打开等自动状态也必须能保留设计差异，已修复存量由SQL迁移。
- 用户人工分析和备注不能在清除不合法旧分类时丢失。
- 当前SQL/JSON与历史必须一致改名；重复执行version不再增加，首份备份不覆盖。
- 已发V101字节不能变化；源码ZIP必须带新前端及V102，不能沿用上次ZIP。

## Tasks

- [x] 设计三件套先更新，确认设计gate；同步两个origin/main并保留未知修改。
- [x] 后端TypeRules先RED：10类目录、全状态拒绝三个旧名、无需处理仅设计差异及保存/历史/筛选；改Types最小实现后GREEN。
- [x] 前端Page先RED：全部状态选项去三旧名、无需处理仅设计差异、旧值重选保留人工字段、设计差异跨状态保存；实现后专项与全套GREEN。
- [x] 新增V102和v102预检/核验/README/测试/打包脚本；本机隔离MySQL验证状态矩阵、历史、幂等、备份、坏数据拒绝及总数守恒。
- [x] 后端dbissue整组回归与独立审查；按既有授权提交两main并核对远端。
- [x] 构建最新前端到实际后端static，生成新后端源码ZIP及独立V102迁移ZIP；核验CRC、文件一致性、V101原hash与V102hash。
- [x] 整理10类结果、无需处理仅设计差异、人工升级顺序及未执行内网迁移事实，随交付包提供说明；Obsidian实施收尾由文档协作任务记录。

## Ledger

- Baseline: backend `612dee2f89d32f79e9733334625449b3d31a46c7`, frontend `92073ebab9dcb4af784a1e153950241be76cf95d`; fetch+ff-only确认最新。
- 原V101 SHA256必须保持`ecf71711ac6a397d97a5b7fcac47dfdf1cde10e53f7deb2187165e6e89014fbb`。
- 用户追加明确“不参与比对”问题类型也归并；映射与目录数同步调整为三类→设计差异/总10类，不改同名问题状态。
- TypeRules先RED：81项中23项按预期失败，0错误，证明旧目录仍返回13类/接受退休名/无需处理仍展示三项。日志`/tmp/axon-design-difference-merge-red-20261203.log`；实现仅修改Types目录与状态集合。
- 后端GREEN：dbissue整包26类278项，277通过、1项既有专用MySQL环境门禁跳过、无失败/错误；TypeRules81项全执行。日志`/tmp/axon-design-difference-merge-green-20261203.log`。
- 前端RED25项预期失败→GREEN Page162/162、全量44文件1065/1065及独立构建通过；实现/测试本地提交`15b50b544304c7fc5ce1b3b2d07556d70381a2c7`，保留原node_modules未跟踪软链接。
- V102隔离MySQL回归31/31、无失败，所有随机schema已删除；覆盖三类型×九状态27行、当前/历史三根同步、version/备份/幂等/精度保护/拒绝/回滚/锁和V101→V102执行次序。报表问题数8→8，类型合计守恒。root核对结果与清理标记`/tmp/db-issue-types-v102-test.json`及全部源码SHA清单。
- V102 SQL SHA256为`02650c26651a9ad55bacc209b882f32b824407b4067297663feb3482e459e648`。V101原SQL及5个支持文件6/6原字节保持，V102保护逻辑除版本与映射外相同。
- 新鲜只读独立审查未发现明确P1/P2；核对全状态/无需处理单类/退休值重选保人工字段/状态锁定/V101冻结及迁移保护。未连接现场或启停服务。
- 远程main已由`git ls-remote`核对：后端实现`4f612cb9669ec85a63613a60536442d9a39e2a0a`、前端`15b50b544304c7fc5ce1b3b2d07556d70381a2c7`，正常fast-forward推送、未force。
- 前端最终生产构建已写入实际后端static，与独立测试构建237个文件逐字节一致；源码包1377文件与工作区逐一相同，index的8个本地资源存在，CRC/UTF8/安全唯一路径通过。交付目录`/Users/wangshanhe/.codex/visualizations/2026/11/26/01a2169f-b70f-70d1-a13f-9d9a23034f77/axon-design-difference-merge-20261203-gohiggdo/`，包含后端源码ZIP、独立V102迁移ZIP及外置verification/SHA。最终交付记录提交后重生成并核验源码ZIP，避免包内计划与实际源码不一致。
- V102独立包CRC、7项内嵌SHA、canonical V102和prerequisite V101均一致；SHA256`4bce23fb91129e12a830cfa60c50a98b1ee64d09be4ba7b3b11d1b1f1558d6d9`。已执行V101只运行V102，未执行V101先101再102；均在维护窗口的Axon结果库手工运行，现场尚未刷数。
