package com.axonlink.ai.daoindex.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DAO 索引巡检模块配置。
 *
 * <p>绑定 application.yml 中 {@code dao-index-analysis.*} 节点。
 * <p>模块默认开启（不再有 enabled 总开关），需要：
 * <ul>
 *     <li>{@code scan.*} 控制从哪些工程哪些目录抽取 @Statement SQL；</li>
 *     <li>{@code targets.*} 配置被巡检的目标库（支持多环境，按 env 选择）；</li>
 *     <li>{@code result-datasource.*} 配置结果库，建议与 sunline-benchmark 共库；</li>
 *     <li>{@code concurrency.*}、{@code skip-if-analyzed-within-hours}、{@code export.*}
 *         控制编排行为、幂等窗口和报告落盘策略。</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "dao-index-analysis")
public class DaoIndexAnalysisProperties {

    private Scan scan = new Scan();
    private Map<String, Target> targets = new LinkedHashMap<>();
    private String defaultEnv = "dev";
    private ResultDatasource resultDatasource = new ResultDatasource();
    private Concurrency concurrency = new Concurrency();
    private int skipIfAnalyzedWithinHours = 24;
    /**
     * 并发幂等窗口（分钟）。
     * <p>同一 {@code sql_hash + env} 在该窗口内若已有 {@code status='DONE'} 的记录，
     * 新分析请求直接复用旧结果，避免并发下重复分析。
     * <p>应用层在 inspect 入口 SELECT 判断，命中即返回旧 itemId；未命中才走规则引擎 + 落库。
     */
    private int concurrentReuseMinutes = 5;
    private Export export = new Export();
    private BatchTrigger batchTrigger = new BatchTrigger();
    private Rating rating = new Rating();
    private Whitelist whitelist = new Whitelist();
    private Er er = new Er();

    public Scan getScan() { return scan; }
    public void setScan(Scan scan) { this.scan = scan; }

    public Map<String, Target> getTargets() { return targets; }
    public void setTargets(Map<String, Target> targets) { this.targets = targets; }

    public String getDefaultEnv() { return defaultEnv; }
    public void setDefaultEnv(String defaultEnv) { this.defaultEnv = defaultEnv; }

    public ResultDatasource getResultDatasource() { return resultDatasource; }
    public void setResultDatasource(ResultDatasource resultDatasource) { this.resultDatasource = resultDatasource; }

    public Concurrency getConcurrency() { return concurrency; }
    public void setConcurrency(Concurrency concurrency) { this.concurrency = concurrency; }

    public int getSkipIfAnalyzedWithinHours() { return skipIfAnalyzedWithinHours; }
    public void setSkipIfAnalyzedWithinHours(int skipIfAnalyzedWithinHours) {
        this.skipIfAnalyzedWithinHours = skipIfAnalyzedWithinHours;
    }

    public int getConcurrentReuseMinutes() { return concurrentReuseMinutes; }
    public void setConcurrentReuseMinutes(int concurrentReuseMinutes) {
        this.concurrentReuseMinutes = concurrentReuseMinutes;
    }

    public Export getExport() { return export; }
    public void setExport(Export export) { this.export = export; }

    public BatchTrigger getBatchTrigger() { return batchTrigger; }
    public void setBatchTrigger(BatchTrigger batchTrigger) { this.batchTrigger = batchTrigger; }

    public Rating getRating() { return rating; }
    public void setRating(Rating rating) { this.rating = rating; }

    public Whitelist getWhitelist() { return whitelist; }
    public void setWhitelist(Whitelist whitelist) { this.whitelist = whitelist; }

    public Er getEr() { return er; }
    public void setEr(Er er) { this.er = er; }

    /** SQL 池导入、慢 SQL 处置等已有业务共享的操作口令配置。 */
    public static class BatchTrigger {
        /** 与请求头 X-DII-Trigger-Token 比对，由部署环境覆盖。 */
        private String token = "";

        public String getToken() { return token; }
        public void setToken(String token) { this.token = token; }
    }

    /**
     * SQL 白名单审批工作流配置（V16）。
     *
     * <p>对应 yml：{@code dao-index-analysis.whitelist.*}
     * <p>v1 简化策略：审批人靠 yml 配置，不做 LDAP 角色校验——接口层信任前端传 username。
     */
    public static class Whitelist {
        /** 总开关；false 时所有审批接口返回 404。 */
        private boolean enabled = true;
        /** 一级审批人候选名单。 */
        private List<Approver> l1Approvers = new ArrayList<>();
        /** 二级审批人候选名单。 */
        private List<Approver> l2Approvers = new ArrayList<>();

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public List<Approver> getL1Approvers() { return l1Approvers; }
        public void setL1Approvers(List<Approver> v) { this.l1Approvers = v; }
        public List<Approver> getL2Approvers() { return l2Approvers; }
        public void setL2Approvers(List<Approver> v) { this.l2Approvers = v; }
    }

    /**
     * 表关系 ER 推断配置（V19）。
     * <p>对应 yml：{@code dao-index-analysis.er.*}
     */
    public static class Er {
        /** 总开关；false 时 ER 接口返回禁用。 */
        private boolean enabled = true;
        /** 单列键「独特性」阈值：列出现表数 ≤ 此值才算独特 → MEDIUM，否则 LOW。默认 5。 */
        private int distinctColumnMaxTables = 5;
        /** 通用列黑名单：在此名单的单列键强制 LOW。<b>默认空列表</b>（预留，DBA 按需填）。 */
        private List<String> commonColumns = new ArrayList<>();
        /** 聚焦画布默认跳数（中心表 + N 跳邻居）。默认 1。 */
        private int defaultHops = 1;
        /** 子图规模上限（节点/表数）。BFS 累计到该值即停止扩展并标记 truncated，
         *  防止 2 跳枢纽表炸成整库导致前端 SVG 卡死。默认 400。≤0 表示不限制。 */
        private int maxSubgraphNodes = 400;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getDistinctColumnMaxTables() { return distinctColumnMaxTables; }
        public void setDistinctColumnMaxTables(int v) { this.distinctColumnMaxTables = v; }
        public List<String> getCommonColumns() { return commonColumns; }
        public void setCommonColumns(List<String> v) { this.commonColumns = v; }
        public int getDefaultHops() { return defaultHops; }
        public void setDefaultHops(int v) { this.defaultHops = v; }
        public int getMaxSubgraphNodes() { return maxSubgraphNodes; }
        public void setMaxSubgraphNodes(int v) { this.maxSubgraphNodes = v; }
    }

    /** 审批人条目：{@code {username, display}}。 */
    public static class Approver {
        private String username;
        private String display;

        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getDisplay() { return display; }
        public void setDisplay(String display) { this.display = display; }
    }

    /**
     * EXPLAIN 派生评级阈值配置（增强 v6）。
     * <p>对应 yml：{@code dao-index-analysis.rating.seq-scan-cost-min}
     */
    public static class Rating {
        /** Seq Scan 判"需整改候选"的最小 EXPLAIN 估算成本（topCost）。
         *  低于此值视为便宜小表全扫——优化器最优选择、非问题，判无需整改不送 LLM。
         *  默认 50.0（依 PG/GaussDB 成本模型，cost<50≈小表数十页内）。 */
        private double seqScanCostMin = 50.0;
        public double getSeqScanCostMin() { return seqScanCostMin; }
        public void setSeqScanCostMin(double v) { this.seqScanCostMin = v; }
    }

    /** 源码扫描配置。 */
    public static class Scan {
        /** 每个工程根目录绝对路径。 */
        private List<String> projectRoots = new ArrayList<>();
        /** 模块目录 glob，例如 *-bcc。 */
        private String modulePattern = "*-bcc";
        /** 模块内生成源相对路径。 */
        private String sourceRootRelative = "target/gen";
        /** 文件回溯路径中必须存在的父目录名。 */
        private String requiredParentDir = "tables";
        /** 文件名 glob。 */
        private String filePattern = "**/*.java";
        /** 注解全限定名白名单。 */
        private List<String> annotationFqns = new ArrayList<>();
        /** 承载 SQL 的注解属性名。 */
        private String sqlAttributeName = "sql";

        public List<String> getProjectRoots() { return projectRoots; }
        public void setProjectRoots(List<String> projectRoots) { this.projectRoots = projectRoots; }

        public String getModulePattern() { return modulePattern; }
        public void setModulePattern(String modulePattern) { this.modulePattern = modulePattern; }

        public String getSourceRootRelative() { return sourceRootRelative; }
        public void setSourceRootRelative(String sourceRootRelative) { this.sourceRootRelative = sourceRootRelative; }

        public String getRequiredParentDir() { return requiredParentDir; }
        public void setRequiredParentDir(String requiredParentDir) { this.requiredParentDir = requiredParentDir; }

        public String getFilePattern() { return filePattern; }
        public void setFilePattern(String filePattern) { this.filePattern = filePattern; }

        public List<String> getAnnotationFqns() { return annotationFqns; }
        public void setAnnotationFqns(List<String> annotationFqns) { this.annotationFqns = annotationFqns; }

        public String getSqlAttributeName() { return sqlAttributeName; }
        public void setSqlAttributeName(String sqlAttributeName) { this.sqlAttributeName = sqlAttributeName; }
    }

    /** 单个目标库（被巡检库）配置。 */
    public static class Target {
        private String url;
        private String username;
        private String password;
        /**
         * JDBC 驱动类名。
         *
         * <p><b>建议留空</b>（默认）——HikariCP 会走 {@code DriverManager.getDriver(url)}
         * 自动按 URL 前缀匹配 JDBC 4.0 SPI 注册的驱动，与 sunline-benchmark 的
         * {@code DriverManager.getConnection(...)} 完全一致，兼容 CSI / GaussDB 定制版等
         * 类名非 {@code org.opengauss.Driver} 的驱动。
         *
         * <p>仅在需要强制指定类名时填写：
         * <ul>
         *   <li>openGauss 社区标准版：{@code org.opengauss.Driver}</li>
         *   <li>GaussDB 企业版：{@code com.huawei.gaussdb.jdbc.Driver}</li>
         *   <li>PostgreSQL 兼容：{@code org.postgresql.Driver}</li>
         * </ul>
         */
        private String driverClassName = "";
        private int maximumPoolSize = 4;
        private int minimumIdle = 1;
        private long connectionTimeoutMs = 10_000L;

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getDriverClassName() { return driverClassName; }
        public void setDriverClassName(String driverClassName) { this.driverClassName = driverClassName; }
        public int getMaximumPoolSize() { return maximumPoolSize; }
        public void setMaximumPoolSize(int maximumPoolSize) { this.maximumPoolSize = maximumPoolSize; }
        public int getMinimumIdle() { return minimumIdle; }
        public void setMinimumIdle(int minimumIdle) { this.minimumIdle = minimumIdle; }
        public long getConnectionTimeoutMs() { return connectionTimeoutMs; }
        public void setConnectionTimeoutMs(long connectionTimeoutMs) { this.connectionTimeoutMs = connectionTimeoutMs; }
    }

    /** 结果库配置（写入巡检结果的 MySQL 库）。 */
    public static class ResultDatasource {
        private String driverClassName = "com.mysql.cj.jdbc.Driver";
        private String url;
        private String username;
        private String password;
        private int maximumPoolSize = 8;
        private int minimumIdle = 2;
        private long connectionTimeoutMs = 10_000L;
        private String connectionTestQuery = "SELECT 1";

        public String getDriverClassName() { return driverClassName; }
        public void setDriverClassName(String driverClassName) { this.driverClassName = driverClassName; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public int getMaximumPoolSize() { return maximumPoolSize; }
        public void setMaximumPoolSize(int maximumPoolSize) { this.maximumPoolSize = maximumPoolSize; }
        public int getMinimumIdle() { return minimumIdle; }
        public void setMinimumIdle(int minimumIdle) { this.minimumIdle = minimumIdle; }
        public long getConnectionTimeoutMs() { return connectionTimeoutMs; }
        public void setConnectionTimeoutMs(long connectionTimeoutMs) { this.connectionTimeoutMs = connectionTimeoutMs; }
        public String getConnectionTestQuery() { return connectionTestQuery; }
        public void setConnectionTestQuery(String connectionTestQuery) { this.connectionTestQuery = connectionTestQuery; }
    }

    /** 并发与超时参数。 */
    public static class Concurrency {
        /** 工程并发度，默认为 1（禁止跨工程交叉）。 */
        private int projectParallel = 1;
        /** 单工程内 SQL 并发度。 */
        private int sqlParallelPerProject = 8;
        /** 单条 SQL 端到端超时时间（秒）。 */
        private int singleSqlTimeoutSeconds = 30;
        /** LLM 失败重试次数。 */
        private int llmRetry = 1;
        /** EXPLAIN 失败重试次数。 */
        private int explainRetry = 1;

        public int getProjectParallel() { return projectParallel; }
        public void setProjectParallel(int projectParallel) { this.projectParallel = projectParallel; }
        public int getSqlParallelPerProject() { return sqlParallelPerProject; }
        public void setSqlParallelPerProject(int sqlParallelPerProject) { this.sqlParallelPerProject = sqlParallelPerProject; }
        public int getSingleSqlTimeoutSeconds() { return singleSqlTimeoutSeconds; }
        public void setSingleSqlTimeoutSeconds(int singleSqlTimeoutSeconds) { this.singleSqlTimeoutSeconds = singleSqlTimeoutSeconds; }
        public int getLlmRetry() { return llmRetry; }
        public void setLlmRetry(int llmRetry) { this.llmRetry = llmRetry; }
        public int getExplainRetry() { return explainRetry; }
        public void setExplainRetry(int explainRetry) { this.explainRetry = explainRetry; }
    }

    /** Excel 报告导出配置。 */
    public static class Export {
        /** 报告落盘目录。 */
        private String outputDir;
        /** 报告保留天数，超过则清理。 */
        private int retainDays = 30;

        public String getOutputDir() { return outputDir; }
        public void setOutputDir(String outputDir) { this.outputDir = outputDir; }
        public int getRetainDays() { return retainDays; }
        public void setRetainDays(int retainDays) { this.retainDays = retainDays; }
    }
}
