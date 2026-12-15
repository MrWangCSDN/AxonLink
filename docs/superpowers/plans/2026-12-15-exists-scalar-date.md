# EXISTS 内单值日期查询实施计划

本次改动覆盖 Axon 登记、脚本往返和 BD 的查询执行。

**目标**　在登记、脚本导出、BD 核对和变更回补中保留业务日期前 90 天和 91 天的两个排除条件。
**实现方式**　Axon 逐个识别已校验的取值节点。BD 沿用现有只读解析器和 Spark JDBC。
**技术栈**　Java 17、Druid、Vue、JSQLParser、PostgreSQL、Spark。
**设计**　Obsidian 的 `01 Engineering/axon-link-server/回放数据库比对字段登记-系统设计.md` 和 `01 Engineering/bd/数据库比对管理台-系统设计.md`。

## Global Constraints

保持同一 BASE schema、完整主键或唯一索引、两侧结果字段和现有 SQL 安全检查。保留原始比较语义和配置格式。无需新增数据库对象。

## Review Focus

- 两个相邻的 NOT EXISTS 保留独立日期偏移。
- 日期表不能影响外层字段及主键，必须检查表的可见性和取值列归属，避免同名列误用外层值。
- 不能放开投影、IN、深层嵌套、跨 schema 及写入语句。
- 取日期为零行、空值或多行时保留数据库行为。
- Axon 脚本包装、BD 回补和 Spark 分区读取保留相同字段顺序与过滤结果。

### Task 1: Axon 登记与脚本

- [x] 在 `src/test/java/com/axonlink/ai/replay/dbcompare/service/ReplayDatabaseComparisonCustomSqlAnalyzerTest.java` 覆盖两个取值、唯一可见表、越界查询和双侧配置。在同目录脚本生成测试中覆盖日期 SQL 导出。
- [x] 运行 `mvn -o -Dtest=ReplayDatabaseComparisonCustomSqlAnalyzerTest,ReplayDatabaseComparisonConfigScriptGeneratorTest test`，确认原报错。
- [x] 在 `src/main/java/com/axonlink/ai/replay/dbcompare/service/ReplayDatabaseComparisonCustomSqlAnalyzer.java` 中按节点位置校验日期查询，原有只读、表和键校验继续生效。
- [x] 重跑上述测试，确认通过，提交相关源码和测试。

### Task 2: 前端说明与 BD 验证

- [x] 在前端 `src/components/replay/ReplayDatabaseComparisonCustomSqlEditor.spec.js` 验证单值提示和原文提交，先复现缺失提示，再更新同名 Vue 文件及 `public/feature-demos/database-comparison.html`。
- [x] 用 BD 的 `PostgresConfigurationSqlTest` 验证两侧 EXPLAIN 和 result_q 包装。用 Spark JDBC 验证读出的键、值与 PostgreSQL 一致。
- [x] 用 `npm test -- --maxWorkers=3 --testTimeout=16000` 和 `mvn -o package` 复核前后端，检查回补及脚本，分别提交改动。
