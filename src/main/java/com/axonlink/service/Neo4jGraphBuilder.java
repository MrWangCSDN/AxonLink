package com.axonlink.service;

import com.axonlink.common.DomainKeyResolver;
import com.axonlink.config.Neo4jConfig;
import com.axonlink.service.impl.FlowtranImpactServiceImpl;
import com.axonlink.service.TableMetadataResolver.TableMeta;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.neo4j.driver.Values;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Neo4j AST 语法树图构建器。
 *
 * <p>基于 JavaParser AST 全量扫描 workspace-roots 下所有 Java 文件，
 * 构建类/接口/方法/调用关系图，写入 Neo4j 图数据库。
 *
 * <p>图数据模型：
 * <ul>
 *   <li>节点：Class, Interface, Method, Dao</li>
 *   <li>边：CALLS, SYS_UTIL_CALLS, DAO_CALLS, SELF_CALLS, IMPLEMENTS, EXTENDS</li>
 * </ul>
 *
 * <p>Dao 节点：name=KXxxDao, tableName=KXxx（去掉 Dao 后缀），是调用链的终端节点。
 * 通过 DAO_CALLS 边连接 Method 与 Dao，可从任意入口方法推导出所有涉及的数据库表。
 *
 * <p>同名类处理：以 FQN（全限定名）为唯一标识。
 * <br>接口多实现：一个 Interface 可有多条 IMPLEMENTED_BY 边。
 * <br>只扫描 src/main/java，排除 JAR/test。
 */
@Service
public class Neo4jGraphBuilder {

    private static final Logger log = LoggerFactory.getLogger(Neo4jGraphBuilder.class);
    private static final int DELETE_BATCH_SIZE = 1000;
    private static final int NODE_BATCH_SIZE = 1000;
    private static final int EDGE_BATCH_SIZE = 300;

    private final Driver driver;
    private final Neo4jConfig neo4jConfig;
    private final FlowtransMetaGraphBuilder flowtransMetaGraphBuilder;
    private final FlowtranImpactProjectionCache impactProjectionCache;
    private final FlowtranImpactExportService flowtranImpactExportService;
    private final FlowtranImpactServiceImpl flowtranImpactService;
    private final BenchmarkAsyncBuildReporter benchmarkAsyncBuildReporter;
    private final ProjectIndexer projectIndexer;
    private final ServiceNodeCache serviceNodeCache;
    private final SysUtilTargetRegistry sysUtilTargetRegistry;
    private final TableMetadataResolver tableMetadataResolver;
    private final ApplicationEventPublisher eventPublisher;

    @Value("${project.workspace-roots:}")
    private String workspaceRoots;

    @Value("${project.source-roots:}")
    private String sourceRoots;

    @Value("${project.max-file-kb:500}")
    private int maxFileKb;

    @Value("${callgraph.include-packages:cn.sunline.ltts.busi}")
    private String includePackages;

    // JavaParser 每线程独立
    private static final ThreadLocal<JavaParser> PARSER = ThreadLocal.withInitial(() -> {
        ParserConfiguration cfg = new ParserConfiguration();
        cfg.setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17);
        return new JavaParser(cfg);
    });

    // 阶段间共享
    private final Map<String, String> simpleToFqn   = new ConcurrentHashMap<>(10000);
    private final Map<String, String> fqnToModule   = new ConcurrentHashMap<>(10000);
    // 仅保留声明信息，避免在并行建图的两阶段之间持有整个源码 AST。
    private final Map<String, TypeMethods> methodsByType = new ConcurrentHashMap<>();

    // 进度
    private volatile String  phase    = "idle";
    private volatile boolean building = false;
    private final AtomicInteger totalFiles  = new AtomicInteger();
    private final AtomicInteger parsedFiles = new AtomicInteger();
    private volatile long startMs = 0;
    private volatile BuildRequestContext currentBuildContext = BuildRequestContext.empty();

    // 批量缓冲
    private final List<Map<String, Object>> classNodes     = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> interfaceNodes = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> methodNodes    = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> tableNodes     = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> daoMethodNodes = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> tableDaoEdges  = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> implementsEdges= Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> extendsEdges   = Collections.synchronizedList(new ArrayList<>());
    private final List<Map<String, Object>> callsEdges     = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger sysUtilChainDetectCount    = new AtomicInteger();
    private final AtomicInteger sysUtilVarAssignDetectCount= new AtomicInteger();
    private final AtomicInteger sysUtilVarInvokeCount      = new AtomicInteger();
    private final AtomicInteger sysUtilAcceptedCount       = new AtomicInteger();
    private final AtomicInteger sysUtilRejectedCount       = new AtomicInteger();
    private final AtomicInteger sysUtilBufferedEdgeCount   = new AtomicInteger();
    private final Map<String, AtomicInteger> sysUtilSeenTypes     = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sysUtilAcceptedTypes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sysUtilRejectedTypes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> sysUtilResolvedFqns  = new ConcurrentHashMap<>();

    public Neo4jGraphBuilder(Driver driver,
                             Neo4jConfig neo4jConfig,
                             FlowtransMetaGraphBuilder flowtransMetaGraphBuilder,
                             FlowtranImpactProjectionCache impactProjectionCache,
                             FlowtranImpactExportService flowtranImpactExportService,
                             FlowtranImpactServiceImpl flowtranImpactService,
                             BenchmarkAsyncBuildReporter benchmarkAsyncBuildReporter,
                             ProjectIndexer projectIndexer,
                             ServiceNodeCache serviceNodeCache,
                             SysUtilTargetRegistry sysUtilTargetRegistry,
                             TableMetadataResolver tableMetadataResolver,
                             ApplicationEventPublisher eventPublisher) {
        this.driver = driver;
        this.neo4jConfig = neo4jConfig;
        this.flowtransMetaGraphBuilder = flowtransMetaGraphBuilder;
        this.impactProjectionCache = impactProjectionCache;
        this.flowtranImpactExportService = flowtranImpactExportService;
        this.flowtranImpactService = flowtranImpactService;
        this.benchmarkAsyncBuildReporter = benchmarkAsyncBuildReporter;
        this.projectIndexer = projectIndexer;
        this.serviceNodeCache = serviceNodeCache;
        this.sysUtilTargetRegistry = sysUtilTargetRegistry;
        this.tableMetadataResolver = tableMetadataResolver;
        this.eventPublisher = eventPublisher;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 公开接口
    // ─────────────────────────────────────────────────────────────────────────

    public void startBuildAsync() {
        startBuildAsync(null, null);
    }

    public Map<String, Object> startBuildAsync(String operationId, String versionNo) {
        BuildRequestContext context = BuildRequestContext.of(operationId, versionNo);
        if (!neo4jConfig.isEnabled() || driver == null) {
            log.info("[Neo4j] neo4j.enabled=false 或 Driver 不可用，跳过构建");
            if (context.hasOperationId()) {
                benchmarkAsyncBuildReporter.reportFailure(context.operationId(), "Neo4j不可用");
            }
            return asyncStartResult(false, context, context.hasOperationId() ? "失败:Neo4j不可用" : "Neo4j 不可用，跳过构建");
        }
        if (building) {
            log.warn("[Neo4j] 构建正在进行中");
            if (context.hasOperationId()) {
                benchmarkAsyncBuildReporter.reportFailure(context.operationId(), "已有构建执行中");
            }
            return asyncStartResult(false, context,
                    context.hasOperationId() ? "失败:已有构建执行中" : "构建正在进行中");
        }
        currentBuildContext = context;
        flowtranImpactExportService.clearAllCache("async-build-start");
        if (context.hasOperationId()) {
            benchmarkAsyncBuildReporter.reportRunning(context.operationId());
        }
        Thread t = new Thread(() -> doBuild(context), "neo4j-graph-builder");
        t.setDaemon(true);
        t.start();
        return asyncStartResult(true, context, "异步构建中");
    }

    public Map<String, Object> buildSync() {
        if (!neo4jConfig.isEnabled() || driver == null)
            return Map.of("skipped", true, "reason", "neo4j.enabled=false");
        flowtranImpactExportService.clearAllCache("sync-build-start");
        return doBuild(BuildRequestContext.empty());
    }

    public Map<String, Object> getProgress() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("phase",       phase);
        m.put("building",    building);
        m.put("totalFiles",  totalFiles.get());
        m.put("parsedFiles", parsedFiles.get());
        m.put("elapsedMs",   building ? System.currentTimeMillis() - startMs : 0);
        if (currentBuildContext.hasOperationId()) {
            m.put("operationId", currentBuildContext.operationId());
        }
        if (currentBuildContext.hasVersionNo()) {
            m.put("versionNo", currentBuildContext.versionNo());
        }
        return m;
    }

    public Map<String, Object> getStats() {
        if (!neo4jConfig.isEnabled() || driver == null) return Map.of("enabled", false);
        try (Session session = driver.session()) {
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("enabled", true);
            stats.put("classCount", session.run("MATCH (n:Class) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("interfaceCount", session.run("MATCH (n:Interface) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("methodCount", session.run("MATCH (n:Method) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("tableNodeCount", session.run("MATCH (n:Table) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("daoNodeCount", session.run("MATCH (n:DaoMethod) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("callsEdgeCount", session.run("MATCH ()-[r:CALLS]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("sysUtilEdgeCount", session.run("MATCH ()-[r:SYS_UTIL_CALLS]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("daoEdgeCount", session.run("MATCH ()-[r:DAO_CALLS]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("tableDaoEdgeCount", session.run("MATCH ()-[r:EXPOSES_DAO]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("selfCallEdgeCount", session.run("MATCH ()-[r:SELF_CALLS]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("implementsCount", session.run("MATCH ()-[r:IMPLEMENTS]->() RETURN count(r) AS c").single().get("c").asLong());
            stats.put("transactionCount", session.run("MATCH (n:Transaction) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("flowMethodStepCount", session.run("MATCH (n:FlowMethodStep) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("flowServiceStepCount", session.run("MATCH (n:FlowServiceStep) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("serviceTypeCount", session.run("MATCH (n:ServiceType) RETURN count(n) AS c").single().get("c").asLong());
            stats.put("serviceOperationCount", session.run("MATCH (n:ServiceOperation) RETURN count(n) AS c").single().get("c").asLong());
            return stats;
        } catch (Exception e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 调用链查询：从指定类/方法出发，向下 N 层穿透。
     *
     * <p>路径模型：Method 沿 CALLS / SYS_UTIL_CALLS / SELF_CALLS / DAO_CALLS 直接向下穿透。
     * depth 表示最大方法调用跳数，建议按逻辑链路层数直接传入。
     */
    public Map<String, Object> queryCallChain(String fqn, int depth) {
        if (driver == null) return Map.of("error", "Neo4j 不可用");
        int hops = Math.min(depth, 12);
        try (Session session = driver.session()) {
            var result = session.run(
                "MATCH path = (m:Method)-[:CALLS|SYS_UTIL_CALLS|DAO_CALLS|SELF_CALLS*1.." + hops + "]->(target) " +
                "WHERE m.classFqn = $fqn " +
                "RETURN [n IN nodes(path) | {name: coalesce(n.name, n.simpleName, ''), " +
                "  fqn: coalesce(n.classFqn, n.fqn, n.name, ''), type: labels(n)[0]}] AS chain " +
                "LIMIT 200",
                Values.parameters("fqn", fqn)
            );
            List<Object> chains = new ArrayList<>();
            result.forEachRemaining(r -> chains.add(r.get("chain").asList()));
            return Map.of("fqn", fqn, "depth", depth, "chains", chains);
        }
    }

    /**
     * 表访问分析：从指定入口方法出发，穿透调用链，统计所有涉及的 DAO/表。
     *
     * @param sig   入口方法签名，如 com.xxx.A#a()
     * @param depth 最大穿透层数
     */
    public Map<String, Object> queryTables(String sig, int depth) {
        if (driver == null) return Map.of("error", "Neo4j 不可用");
        int hops = Math.min(depth, 15);
        try (Session session = driver.session()) {
            var result = session.run(
                "MATCH (start:Method {signature: $sig}) " +
                "MATCH p = (start)-[:CALLS|SYS_UTIL_CALLS|SELF_CALLS|DAO_CALLS*1.." + hops + "]->(dao:DaoMethod) " +
                "OPTIONAL MATCH (table:Table)-[:EXPOSES_DAO]->(dao) " +
                "UNWIND relationships(p) AS r " +
                "WITH dao, table, r WHERE type(r) = 'DAO_CALLS' " +
                "RETURN dao.daoClassName AS daoClass, " +
                "       dao.methodName AS daoMethod, " +
                "       coalesce(table.id, dao.tableId) AS tableName, " +
                "       coalesce(table.longname, dao.tableLongname) AS tableLongname, " +
                "       coalesce(table.domainKey, dao.domainKey) AS domainKey, " +
                "       collect(DISTINCT r.methodName) AS operations, count(r) AS callCount " +
                "ORDER BY callCount DESC",
                Values.parameters("sig", sig)
            );
            List<Map<String, Object>> tables = new ArrayList<>();
            result.forEachRemaining(r -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("daoClass",   stringValue(r, "daoClass"));
                row.put("daoMethod",  stringValue(r, "daoMethod"));
                row.put("tableName",  stringValue(r, "tableName"));
                row.put("tableLongname", stringValue(r, "tableLongname"));
                row.put("domainKey", stringValue(r, "domainKey"));
                row.put("operations", r.get("operations").asList());
                row.put("callCount",  r.get("callCount").asLong());
                tables.add(row);
            });
            return Map.of("sig", sig, "depth", depth, "tableCount", tables.size(), "tables", tables);
        } catch (Exception e) {
            return Map.of("error", e.getMessage());
        }
    }

    /**
     * 查询 Neo4j 中的全量数据表目录，可按表英文名/中文名模糊过滤。
     *
     * @param keyword 关键词，可为空
     */
    public Map<String, Object> listTableCatalog(String keyword) {
        if (driver == null) return Map.of("total", 0, "items", List.of());
        String normalizedKeyword = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        try (Session session = driver.session()) {
            var result = session.run(
                "MATCH (table:Table) " +
                "WHERE $keyword = '' " +
                "   OR toLower(coalesce(table.id, '')) CONTAINS $keyword " +
                "   OR toLower(coalesce(table.longname, '')) CONTAINS $keyword " +
                "RETURN DISTINCT table.id AS id, " +
                "       coalesce(table.longname, table.id) AS name, " +
                "       table.longname AS longname, " +
                "       table.domainKey AS domainKey, " +
                "       table.projectName AS projectName, " +
                "       table.daoClassName AS daoClassName " +
                "ORDER BY id",
                Values.parameters("keyword", normalizedKeyword)
            );

            List<Map<String, Object>> items = new ArrayList<>();
            result.forEachRemaining(record -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", stringValue(record, "id"));
                row.put("name", stringValue(record, "name"));
                row.put("longname", stringValue(record, "longname"));
                row.put("domainKey", stringValue(record, "domainKey"));
                row.put("projectName", stringValue(record, "projectName"));
                row.put("daoClassName", stringValue(record, "daoClassName"));
                items.add(row);
            });
            return Map.of("total", items.size(), "items", items);
        } catch (Exception e) {
            return Map.of("total", 0, "items", List.of(), "error", e.getMessage());
        }
    }

    /**
     * 反向影响面查询：谁调用了指定类的方法。
     */
    public Map<String, Object> queryImpact(String fqn, int depth) {
        if (driver == null) return Map.of("error", "Neo4j 不可用");
        int hops = Math.min(depth, 12);
        try (Session session = driver.session()) {
            var result = session.run(
                "MATCH path = (caller:Method)-[:CALLS|SYS_UTIL_CALLS|SELF_CALLS*1.." + hops + "]->(m:Method) " +
                "WHERE m.classFqn = $fqn " +
                "RETURN [n IN nodes(path) | {name: coalesce(n.name, n.simpleName, ''), " +
                "  fqn: coalesce(n.classFqn, n.fqn, n.name, ''), type: labels(n)[0]}] AS chain " +
                "LIMIT 200",
                Values.parameters("fqn", fqn)
            );
            List<Object> chains = new ArrayList<>();
            result.forEachRemaining(r -> chains.add(r.get("chain").asList()));
            return Map.of("fqn", fqn, "depth", depth, "callers", chains);
        }
    }

    public Map<String, Object> queryTransactionGraph(String txId, int depth) {
        return flowtransMetaGraphBuilder.queryTransactionGraph(txId, depth);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 核心构建流程
    // ─────────────────────────────────────────────────────────────────────────

    private Map<String, Object> doBuild(BuildRequestContext context) {
        building = true;
        startMs = System.currentTimeMillis();
        totalFiles.set(0);
        parsedFiles.set(0);
        clearBuffers();
        simpleToFqn.clear();
        fqnToModule.clear();
        log.info("[Neo4j] ===== AST 图构建开始 =====");

        try {
            setPhase(context, "phase0_bootstrap");
            Map<String, Object> bootstrapResult = new LinkedHashMap<>();
            bootstrapResult.put("projectIndex", projectIndexer.refresh());
            bootstrapResult.put("serviceNodeCache", serviceNodeCache.reload());

            tableMetadataResolver.warmUp();
            preloadTableNodes();

            // 收集文件
            setPhase(context, "collect");
            List<Path> allFiles = collectFiles();
            totalFiles.set(allFiles.size());
            log.info("[Neo4j] 共 {} 个 Java 文件", allFiles.size());

            int threads = Math.max(2, Runtime.getRuntime().availableProcessors() / 2);

            // Phase 1：类/接口/方法声明 + implements/extends
            setPhase(context, "phase1_declarations");
            log.info("[Neo4j] Phase1: 解析声明，线程数={}", threads);
            ForkJoinPool pool = new ForkJoinPool(threads);
            pool.submit(() -> allFiles.parallelStream().forEach(f -> {
                if (f.toFile().length() > (long) maxFileKb * 1024L) return;
                parseDeclarations(f);
                parsedFiles.incrementAndGet();
            })).get();

            log.info("[Neo4j] Phase1 完成: classes={} interfaces={} methods={} tables={} implements={} extends={}",
                     classNodes.size(), interfaceNodes.size(), methodNodes.size(), tableNodes.size(),
                     implementsEdges.size(), extendsEdges.size());

            // Phase 2：方法调用关系
            sysUtilTargetRegistry.warmUp();
            setPhase(context, "phase2_calls");
            parsedFiles.set(0);
            log.info("[Neo4j] Phase2: 解析调用关系");
            pool.submit(() -> allFiles.parallelStream().forEach(f -> {
                if (f.toFile().length() > (long) maxFileKb * 1024L) return;
                parseCalls(f);
                parsedFiles.incrementAndGet();
            })).get();
            pool.shutdown();

            log.info("[Neo4j] Phase2 完成: calls={}", callsEdges.size());
            logSysUtilSummary();

            // Phase 3：写入 Neo4j
            setPhase(context, "phase3_write");
            writeToNeo4j();

            // Phase 4：补充 flowtrans / serviceType 元数据图
            setPhase(context, "phase4_flowtrans");
            Map<String, Object> flowtransResult = flowtransMetaGraphBuilder.importMetadata();
            backfillInterfaceNodesFromServiceMetadata();
            backfillImplementsEdges();
            backfillServiceImplementationEdges();
            backfillSysUtilEdgesToServiceOperations();

            Map<String, Object> impactProjectionResult = impactProjectionCache.getStatus();
            if (impactProjectionCache.isProjectionEnabled()) {
                setPhase(context, "phase5_impact_projection");
                impactProjectionResult = impactProjectionCache.publish(flowtranImpactService.buildProjectionData());
                setPhase(context, "phase6_impact_export");
                Map<String, Object> exportProjectionResult = flowtranImpactExportService.rebuildAllCache();
                impactProjectionResult.put("allExport", exportProjectionResult);
            } else {
                log.info("[Neo4j] Phase5 跳过：impact projection cache disabled");
            }

            phase = "done";
            if (context.hasOperationId()) {
                benchmarkAsyncBuildReporter.reportSuccess(context.operationId());
            }
            long elapsed = System.currentTimeMillis() - startMs;
            log.info("[Neo4j] ===== 图构建完成，耗时 {}ms =====", elapsed);

            // 图（含交易→方法调用图）已就绪 → 发布完成事件，供下游索引（错误码交易维度物化等）
            // 在图就绪后联动重建，避免与本次构建（开头清空旧图 + 全程数分钟）的时序竞态。
            // try 包住：监听器异常不得影响构建结果（本项目监听器均 fire-and-forget 异步执行）。
            try {
                eventPublisher.publishEvent(new Neo4jGraphBuildCompletedEvent(
                        context.hasOperationId() ? context.operationId() : null));
            } catch (Exception evtEx) {
                log.warn("[Neo4j] 发布图构建完成事件失败（不影响构建结果）：{}", evtEx.getMessage());
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("classes",    classNodes.size());
            result.put("interfaces", interfaceNodes.size());
            result.put("methods",    methodNodes.size());
            result.put("tables",     tableNodes.size());
            result.put("daoMethods", daoMethodNodes.size());
            result.put("calls",      callsEdges.size());
            result.put("implements", implementsEdges.size());
            result.put("extends",    extendsEdges.size());
            result.put("bootstrap",  bootstrapResult);
            result.put("flowtrans",  flowtransResult);
            result.put("impactProjection", impactProjectionResult);
            result.put("elapsedMs",  elapsed);
            return result;

        } catch (Exception e) {
            log.error("[Neo4j] 构建异常", e);
            String failedPhase = phase;
            phase = "error";
            if (context.hasOperationId()) {
                benchmarkAsyncBuildReporter.reportFailure(context.operationId(),
                        isBlank(failedPhase) ? "error" : failedPhase);
            }
            return Map.of("error", e.getMessage());
        } finally {
            methodsByType.clear();
            building = false;
            currentBuildContext = BuildRequestContext.empty();
        }
    }

    private void setPhase(BuildRequestContext context, String nextPhase) {
        phase = nextPhase;
        if (context.hasOperationId()) {
            benchmarkAsyncBuildReporter.reportPhase(context.operationId(), nextPhase);
        }
    }

    private Map<String, Object> asyncStartResult(boolean accepted, BuildRequestContext context, String asyncBuildStatus) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", accepted);
        result.put("asyncBuildStatus", asyncBuildStatus);
        if (context.hasOperationId()) {
            result.put("operationId", context.operationId());
        }
        if (context.hasVersionNo()) {
            result.put("versionNo", context.versionNo());
        }
        result.put("message", accepted
                ? "Neo4j 图构建已启动，通过 GET /api/neo4j/build/progress 查看进度"
                : asyncBuildStatus);
        return result;
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record BuildRequestContext(String operationId, String versionNo, long startedAt) {
        static BuildRequestContext of(String operationId, String versionNo) {
            return new BuildRequestContext(blankToNull(operationId), blankToNull(versionNo), System.currentTimeMillis());
        }

        static BuildRequestContext empty() {
            return new BuildRequestContext(null, null, 0L);
        }

        boolean hasOperationId() {
            return operationId != null && !operationId.isBlank();
        }

        boolean hasVersionNo() {
            return versionNo != null && !versionNo.isBlank();
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 1：解析声明
    // ─────────────────────────────────────────────────────────────────────────

    private void parseDeclarations(Path file) {
        try {
            ParseResult<CompilationUnit> pr = PARSER.get().parse(Files.readString(file));
            if (!pr.isSuccessful() || pr.getResult().isEmpty()) return;
            CompilationUnit cu = pr.getResult().get();
            String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            if (!isIncluded(pkg)) return;
            Map<String, String> importMap = buildImportMap(cu);

            String module = detectModule(file);
            String parentProject = detectParentProject(file);

            cu.accept(new VoidVisitorAdapter<Void>() {
                @Override
                public void visit(ClassOrInterfaceDeclaration n, Void arg) {
                    String simpleName = n.getNameAsString();
                    String fqn = pkg.isEmpty() ? simpleName : pkg + "." + simpleName;
                    simpleToFqn.putIfAbsent(simpleName, fqn);
                    fqnToModule.put(fqn, module);

                    String domainKey = DomainKeyResolver.resolveByProjectOrPackage(parentProject, pkg);
                    String filePath  = file.toString();

                    List<String> parents = new ArrayList<>();
                    if (n.isInterface()) {
                        for (ClassOrInterfaceType ext : n.getExtendedTypes()) {
                            parents.add(resolveTypeName(ext, cu, importMap));
                        }
                        interfaceNodes.add(Map.of(
                            "fqn", fqn, "simpleName", simpleName, "module", module,
                            "domainKey", domainKey, "filePath", filePath));
                    } else {
                        String nodeKind = inferNodeKind(simpleName, filePath);
                        classNodes.add(Map.of(
                            "fqn", fqn, "simpleName", simpleName, "module", module,
                            "nodeKind", nodeKind, "domainKey", domainKey, "filePath", filePath));

                        // implements 边
                        for (ClassOrInterfaceType iface : n.getImplementedTypes()) {
                            String ifaceFqn = resolveTypeName(iface, cu, importMap);
                            parents.add(ifaceFqn);
                            implementsEdges.add(Map.of("classFqn", fqn, "interfaceFqn", ifaceFqn));
                        }
                        // extends 边
                        for (ClassOrInterfaceType ext : n.getExtendedTypes()) {
                            String parentFqn = resolveTypeName(ext, cu, importMap);
                            parents.add(parentFqn);
                            extendsEdges.add(Map.of("childFqn", fqn, "parentFqn", parentFqn));
                        }
                    }

                    // 方法声明。静态导入需要按完整类名和可见方法解析，不能只按方法名全局猜测。
                    List<StaticMethod> exported = new ArrayList<>();
                    List<String> inheritable = new ArrayList<>();
                    for (MethodDeclaration method : n.getMethods()) {
                        if (!method.isPrivate() && !(n.isInterface() && method.isStatic())) {
                            inheritable.add(method.getNameAsString());
                        }
                        if (method.isStatic() && !method.isPrivate()) {
                            int arity = method.getParameters().size();
                            exported.add(new StaticMethod(fqn, method.getNameAsString(), arity,
                                    arity > 0 && method.getParameter(arity - 1).isVarArgs(),
                                    n.isPublic() && (method.isPublic() || n.isInterface())));
                        }
                        String sig = fqn + "#" + method.getNameAsString() + "(" +
                            method.getParameters().stream()
                                .map(p -> p.getTypeAsString().replaceAll("<.*>", "").trim())
                                .collect(Collectors.joining(",")) + ")";
                        int lineNo = method.getBegin().map(p -> p.line).orElse(-1);
                        methodNodes.add(Map.of(
                            "signature", sig, "name", method.getNameAsString(),
                            "classFqn", fqn, "lineNo", lineNo));
                    }

                    if (n.isTopLevelType()) {
                        methodsByType.put(fqn, new TypeMethods(pkg, parents, inheritable, exported));
                    }
                    super.visit(n, arg);
                }
            }, null);
        } catch (Exception e) {
            log.debug("[Neo4j] Phase1 跳过: {}", file.getFileName());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 2：解析调用关系
    // ─────────────────────────────────────────────────────────────────────────

    private void parseCalls(Path file) {
        try {
            ParseResult<CompilationUnit> pr = PARSER.get().parse(Files.readString(file));
            if (!pr.isSuccessful() || pr.getResult().isEmpty()) return;
            CompilationUnit cu = pr.getResult().get();
            String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            if (!isIncluded(pkg)) return;

            Map<String, String> importMap = buildImportMap(cu);

            cu.accept(new VoidVisitorAdapter<Void>() {
                @Override
                public void visit(ClassOrInterfaceDeclaration clazz, Void arg) {
                    if (clazz.isInterface()) { super.visit(clazz, arg); return; }
                    String classFqn = pkg.isEmpty() ? clazz.getNameAsString() : pkg + "." + clazz.getNameAsString();
                    var importedMethods = staticImports(cu, pkg, classFqn, clazz);

                    // 收集类级字段类型表：fieldName → 字段类型简名
                    // 用于识别 @Autowired / 普通字段的 fieldName.method() 调用
                    Map<String, String> fieldTypeMap = new HashMap<>();
                    for (var field : clazz.getFields()) {
                        String typeName = field.getElementType().asString()
                            .replaceAll("<.*>", "").trim();
                        for (var v : field.getVariables()) {
                            fieldTypeMap.put(v.getNameAsString(), typeName);
                        }
                    }

                    for (MethodDeclaration method : clazz.getMethods()) {
                        String callerSig = classFqn + "#" + method.getNameAsString() + "(" +
                            method.getParameters().stream()
                                .map(p -> p.getTypeAsString().replaceAll("<.*>", "").trim())
                                .collect(Collectors.joining(",")) + ")";

                        // 先收集方法体内 SysUtil 变量赋值：varName → targetClass
                        // 处理两种形式：
                        //   IoDpAccLimitApsSvtp xxx = SysUtil.getInstance(IoDpAccLimitApsSvtp.class);
                        //   var xxx = SysUtil.getInstance(IoDpAccLimitApsSvtp.class);
                        Map<String, SysUtilResolvedTarget> sysUtilVarMap = new HashMap<>();
                        method.accept(new VoidVisitorAdapter<Void>() {
                            @Override
                            public void visit(com.github.javaparser.ast.expr.VariableDeclarationExpr vde, Void a) {
                                super.visit(vde, a);
                                for (var decl : vde.getVariables()) {
                                    decl.getInitializer().ifPresent(init -> {
                                        if (init instanceof MethodCallExpr mc && isSysUtilGetInstance(mc)) {
                                            String targetSimple = extractClassArg(mc);
                                            resolveSysUtilTarget(targetSimple, cu, importMap, "variable-assign")
                                                .ifPresent(target -> sysUtilVarMap.put(decl.getNameAsString(), target));
                                        }
                                    });
                                }
                            }
                            // 也处理赋值语句：xxx = SysUtil.getInstance(X.class);
                            @Override
                            public void visit(com.github.javaparser.ast.expr.AssignExpr ae, Void a) {
                                super.visit(ae, a);
                                Expression value = ae.getValue();
                                if (value instanceof MethodCallExpr mc && isSysUtilGetInstance(mc)) {
                                    String targetSimple = extractClassArg(mc);
                                    if (ae.getTarget() instanceof NameExpr ne) {
                                        resolveSysUtilTarget(targetSimple, cu, importMap, "variable-assign")
                                            .ifPresent(target -> sysUtilVarMap.put(ne.getNameAsString(), target));
                                    }
                                }
                            }
                        }, null);

                        // 再扫描方法调用，将变量方式调用也识别为 SYS_UTIL_CALLS
                        method.accept(new VoidVisitorAdapter<Void>() {
                            @Override
                            public void visit(MethodCallExpr call, Void a) {
                                super.visit(call, a);
                                processCall(call, callerSig, classFqn, cu, importMap, sysUtilVarMap, fieldTypeMap, importedMethods);
                            }
                        }, null);
                    }
                    super.visit(clazz, arg);
                }
            }, null);
        } catch (Exception e) {
            log.debug("[Neo4j] Phase2 跳过: {}", file.getFileName());
        }
    }

    private record StaticMethod(String owner, String name, int arity, boolean varargs, boolean publicAccess) {
        boolean accepts(int count) {
            return varargs ? count >= arity - 1 : count == arity;
        }
    }

    private record TypeMethods(String pkg, List<String> parents, List<String> inheritable,
                               List<StaticMethod> exported) {}

    private Map<String, List<StaticMethod>> staticImports(CompilationUnit cu, String pkg, String classFqn,
                                                          ClassOrInterfaceDeclaration caller) {
        Map<String, List<StaticMethod>> named = new HashMap<>();
        Map<String, List<StaticMethod>> wildcard = new HashMap<>();
        for (var imp : cu.getImports()) {
            if (!imp.isStatic()) continue;
            String name = imp.getNameAsString();
            int dot = name.lastIndexOf('.');
            if (dot < 0) continue;
            String owner = imp.isAsterisk() ? name : name.substring(0, dot);
            TypeMethods source = methodsByType.get(owner);
            if (source == null) {
                // 未纳入扫描的显式导入不能被通配符中的同名业务方法替代。
                if (!imp.isAsterisk()) named.computeIfAbsent(imp.getName().getIdentifier(), ignored -> new ArrayList<>());
                continue;
            }
            for (StaticMethod method : source.exported()) {
                if (!method.publicAccess() && !source.pkg().equals(pkg)) continue;
                if (!imp.isAsterisk() && !method.name().equals(imp.getName().getIdentifier())) continue;
                var candidates = imp.isAsterisk() ? wildcard : named;
                candidates.computeIfAbsent(method.name(), ignored -> new ArrayList<>()).add(method);
            }
        }
        // 类成员（含继承的方法）优先于单项导入，单项导入优先于通配符。
        wildcard.putAll(named);
        if (wildcard.isEmpty()) return Map.of();
        caller.getMethods().forEach(m -> wildcard.remove(m.getNameAsString()));
        TypeMethods type = methodsByType.get(classFqn);
        if (type == null || type.parents().isEmpty() || wildcard.isEmpty()) return wildcard;
        var pending = new ArrayDeque<>(type.parents());
        Set<String> seen = new HashSet<>();
        while (!pending.isEmpty() && !wildcard.isEmpty()) {
            String parent = pending.remove();
            if (!seen.add(parent)) continue;
            TypeMethods inherited = methodsByType.get(parent);
            if (inherited == null) continue;
            inherited.inheritable().forEach(wildcard::remove);
            pending.addAll(inherited.parents());
        }
        return wildcard;
    }

    private String uniqueOwner(List<StaticMethod> candidates, int argumentCount) {
        String owner = null;
        for (StaticMethod method : candidates) {
            if (!method.accepts(argumentCount)) continue;
            if (owner != null && !owner.equals(method.owner())) return null;
            owner = method.owner();
        }
        return owner;
    }

    private void processCall(MethodCallExpr call, String callerSig, String callerClassFqn,
                              CompilationUnit cu, Map<String, String> importMap,
                              Map<String, SysUtilResolvedTarget> sysUtilVarMap,
                              Map<String, String> fieldTypeMap,
                              Map<String, List<StaticMethod>> importedMethods) {
        Optional<Expression> scopeOpt = call.getScope();
        String methodName = call.getNameAsString();
        int lineNo = call.getBegin().map(p -> p.line).orElse(-1);

        // 形式0：没有类名前缀的调用可能来自 import static。候选不唯一时不跨类连边。
        if (scopeOpt.isEmpty()) {
            var candidates = importedMethods.get(methodName);
            if (candidates != null) {
                String owner = uniqueOwner(candidates, call.getArguments().size());
                if (owner != null) {
                    callsEdges.add(Map.of("callerSig", callerSig, "targetFqn", owner,
                            "methodName", methodName, "lineNo", lineNo, "type", "CALLS"));
                }
                return;
            }
            String excludedMethods = "toString|hashCode|equals|getClass|notify|notifyAll|wait";
            if (!methodName.matches(excludedMethods) && isIncluded(callerClassFqn)) {
                callsEdges.add(Map.of(
                    "callerSig",  callerSig,
                    "targetFqn",  callerClassFqn,  // 同类
                    "methodName", methodName,
                    "lineNo",     lineNo,
                    "type",       "SELF_CALLS"));
            }
            return;
        }

        Expression scope = scopeOpt.get();

        // 形式1：SysUtil.getInstance(X.class).method()  ← 链式调用
        if (isSysUtilGetInstance(scope)) {
            String targetSimple = extractClassArg((MethodCallExpr) scope);
            Optional<SysUtilResolvedTarget> resolvedTarget = resolveSysUtilTarget(targetSimple, cu, importMap, "chain-call");
            if (resolvedTarget.isEmpty()) return;
            String targetFqn = resolvedTarget.get().targetFqn();
            callsEdges.add(Map.of(
                "callerSig", callerSig, "targetFqn", targetFqn,
                "methodName", methodName, "lineNo", lineNo, "type", "SYS_UTIL_CALLS"));
            sysUtilBufferedEdgeCount.incrementAndGet();
            return;
        }

        if (scope instanceof NameExpr nameExpr) {
            String scopeName = nameExpr.getNameAsString();

            // 形式2：xxx = SysUtil.getInstance(X.class); xxx.method()  ← 变量调用
            if (sysUtilVarMap.containsKey(scopeName)) {
                SysUtilResolvedTarget resolvedTarget = sysUtilVarMap.get(scopeName);
                String targetFqn = resolvedTarget.targetFqn();
                callsEdges.add(Map.of(
                    "callerSig", callerSig, "targetFqn", targetFqn,
                    "methodName", methodName, "lineNo", lineNo, "type", "SYS_UTIL_CALLS"));
                sysUtilVarInvokeCount.incrementAndGet();
                sysUtilBufferedEdgeCount.incrementAndGet();
                return;
            }

            // 形式3：KxxxDao.method() / daoField.method()  ← DAO 调用，同时注册 Dao 节点
            Optional<DaoTarget> daoTarget = resolveDaoTarget(scope, fieldTypeMap);
            if (daoTarget.isPresent()) {
                registerDaoCall(callerSig, daoTarget.get(), methodName, lineNo);
                return;
            }

            // 形式4：fieldName.method()  ← @Autowired / 成员字段调用
            // 如：dpSetAccLimitBcs.setAccLimit(...)，dpSetAccLimitBcs 是类的字段
            if (fieldTypeMap.containsKey(scopeName)) {
                String fieldTypeName = fieldTypeMap.get(scopeName);
                String targetFqn = resolveSimpleName(fieldTypeName, cu, importMap);
                if (isIncluded(targetFqn)) {
                    callsEdges.add(Map.of(
                        "callerSig", callerSig, "targetFqn", targetFqn,
                        "methodName", methodName, "lineNo", lineNo, "type", "CALLS"));
                }
                return;
            }

            // 形式5：ClassName.staticMethod()  ← 普通静态调用
            if (!"SysUtil".equals(scopeName)) {
                String targetFqn = resolveSimpleName(scopeName, cu, importMap);
                if (isIncluded(targetFqn)) {
                    callsEdges.add(Map.of(
                        "callerSig", callerSig, "targetFqn", targetFqn,
                        "methodName", methodName, "lineNo", lineNo, "type", "CALLS"));
                }
            }
            return;
        }

        // 形式6：A.BDao.method()  ← 静态 DAO 字段/内部 Dao 挂载调用
        if (scope instanceof FieldAccessExpr) {
            Optional<DaoTarget> daoTarget = resolveDaoTarget(scope, fieldTypeMap);
            if (daoTarget.isPresent()) {
                registerDaoCall(callerSig, daoTarget.get(), methodName, lineNo);
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 3：写入 Neo4j
    // ─────────────────────────────────────────────────────────────────────────

    private void writeToNeo4j() {
        try (Session session = driver.session()) {
            // 清空旧图
            clearGraphInBatches(session);

            // 建索引
            session.run("CREATE INDEX IF NOT EXISTS FOR (c:Class) ON (c.fqn)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (i:Interface) ON (i.fqn)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (m:Method) ON (m.signature)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (m:Method) ON (m.classFqn, m.name)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (t:Table) ON (t.id)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (t:Table) ON (t.daoClassName)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (d:DaoMethod) ON (d.id)").consume();
            session.run("CREATE INDEX IF NOT EXISTS FOR (d:DaoMethod) ON (d.daoClassName, d.methodName)").consume();

            // 写入 Class 节点
            batchWrite(session, classNodes,
                "UNWIND $batch AS row " +
                "CREATE (c:Class {fqn: row.fqn, simpleName: row.simpleName, module: row.module, " +
                "nodeKind: row.nodeKind, domainKey: row.domainKey, filePath: row.filePath})",
                NODE_BATCH_SIZE);
            log.info("[Neo4j] 写入 Class 节点: {}", classNodes.size());

            // 写入 Interface 节点
            batchWrite(session, interfaceNodes,
                "UNWIND $batch AS row " +
                "CREATE (i:Interface {fqn: row.fqn, simpleName: row.simpleName, module: row.module, " +
                "domainKey: row.domainKey, filePath: row.filePath})",
                NODE_BATCH_SIZE);
            log.info("[Neo4j] 写入 Interface 节点: {}", interfaceNodes.size());

            // 写入 Method 节点
            batchWrite(session, methodNodes,
                "UNWIND $batch AS row " +
                "CREATE (m:Method {signature: row.signature, name: row.name, " +
                "classFqn: row.classFqn, lineNo: row.lineNo})",
                NODE_BATCH_SIZE);
            log.info("[Neo4j] 写入 Method 节点: {}", methodNodes.size());

            // 写入 Table 节点
            Map<String, Map<String, Object>> tableMap = new LinkedHashMap<>();
            for (Map<String, Object> table : tableNodes) {
                tableMap.putIfAbsent((String) table.get("id"), table);
            }
            List<Map<String, Object>> uniqueTableNodes = new ArrayList<>(tableMap.values());
            batchWrite(session, uniqueTableNodes,
                "UNWIND $batch AS row " +
                "MERGE (t:Table {id: row.id}) " +
                "SET t.longname = row.longname, " +
                "    t.domainKey = row.domainKey, " +
                "    t.projectName = row.projectName, " +
                "    t.xmlFilePath = row.xmlFilePath, " +
                "    t.packagePath = row.packagePath, " +
                "    t.schemaId = row.schemaId, " +
                "    t.outerClassName = row.outerClassName, " +
                "    t.outerClassFqn = row.outerClassFqn, " +
                "    t.daoClassName = row.daoClassName",
                NODE_BATCH_SIZE);
            log.info("[Neo4j] 写入 Table 节点: {}", uniqueTableNodes.size());

            // 写入 DaoMethod 节点（去重，同一个 DAO 方法可能被多处引用）
            Map<String, Map<String, Object>> daoMap = new LinkedHashMap<>();
            for (Map<String, Object> dao : daoMethodNodes) {
                daoMap.putIfAbsent((String) dao.get("id"), dao);
            }
            List<Map<String, Object>> uniqueDaoNodes = new ArrayList<>(daoMap.values());
            batchWrite(session, uniqueDaoNodes,
                "UNWIND $batch AS row " +
                "MERGE (d:DaoMethod {id: row.id}) " +
                "SET d.daoClassName = row.daoClassName, " +
                "    d.methodName = row.methodName, " +
                "    d.tableId = row.tableId, " +
                "    d.tableLongname = row.tableLongname, " +
                "    d.domainKey = row.domainKey, " +
                "    d.projectName = row.projectName, " +
                "    d.outerClassName = row.outerClassName, " +
                "    d.outerClassFqn = row.outerClassFqn",
                NODE_BATCH_SIZE);
            log.info("[Neo4j] 写入 DaoMethod 节点: {}", uniqueDaoNodes.size());

            // IMPLEMENTS 边
            batchWrite(session, implementsEdges,
                "UNWIND $batch AS row " +
                "MATCH (c:Class {fqn: row.classFqn}) " +
                "MATCH (i:Interface {fqn: row.interfaceFqn}) " +
                "CREATE (c)-[:IMPLEMENTS]->(i)",
                EDGE_BATCH_SIZE);
            log.info("[Neo4j] 写入 IMPLEMENTS 边: {}", implementsEdges.size());

            // EXTENDS 边
            batchWrite(session, extendsEdges,
                "UNWIND $batch AS row " +
                "MATCH (child:Class {fqn: row.childFqn}) " +
                "MATCH (parent:Class {fqn: row.parentFqn}) " +
                "CREATE (child)-[:EXTENDS]->(parent)",
                EDGE_BATCH_SIZE);
            log.info("[Neo4j] 写入 EXTENDS 边: {}", extendsEdges.size());

            // CALLS / SYS_UTIL_CALLS / SELF_CALLS 边
            // 优先连到目标 Method 节点（Method→Method），无法匹配时回退到 Class/Interface 节点
            for (String edgeType : List.of("CALLS", "SYS_UTIL_CALLS", "SELF_CALLS")) {
                List<Map<String, Object>> typed = callsEdges.stream()
                    .filter(e -> edgeType.equals(e.get("type")))
                    .collect(Collectors.toList());
                if (typed.isEmpty()) {
                    if ("SYS_UTIL_CALLS".equals(edgeType)) {
                        log.warn("[Neo4j] 写入 SYS_UTIL_CALLS 边: buffered=0 accepted={} rejected={} seenTypes={} rejectedTypes={}",
                            sysUtilAcceptedCount.get(),
                            sysUtilRejectedCount.get(),
                            summarizeTopCounts(sysUtilSeenTypes, 8),
                            summarizeTopCounts(sysUtilRejectedTypes, 8));
                    }
                    continue;
                }

                // Pass 1：Method → Method（callee 方法在图中存在时）
                long createdMethodEdges = batchWriteCount(session, typed,
                    "UNWIND $batch AS row " +
                    "MATCH (caller:Method {signature: row.callerSig}) " +
                    "MATCH (callee:Method {classFqn: row.targetFqn, name: row.methodName}) " +
                    "CREATE (caller)-[:" + edgeType + " {lineNo: row.lineNo}]->(callee) " +
                    "RETURN count(*) AS created",
                    EDGE_BATCH_SIZE);

                // Pass 2：Method → Class/Interface（callee 方法不在图中时的回退）
                long createdFallbackEdges = batchWriteCount(session, typed,
                    "UNWIND $batch AS row " +
                    "MATCH (caller:Method {signature: row.callerSig}) " +
                    "OPTIONAL MATCH (matched:Method {classFqn: row.targetFqn, name: row.methodName}) " +
                    "WITH caller, row, matched " +
                    "WHERE matched IS NULL " +
                    "OPTIONAL MATCH (targetC:Class {fqn: row.targetFqn}) " +
                    "OPTIONAL MATCH (targetI:Interface {fqn: row.targetFqn}) " +
                    "WITH caller, row, COALESCE(targetC, targetI) AS target " +
                    "WHERE target IS NOT NULL " +
                    "CREATE (caller)-[:" + edgeType + " {methodName: row.methodName, lineNo: row.lineNo}]->(target) " +
                    "RETURN count(*) AS created",
                    EDGE_BATCH_SIZE);

                long createdTotal = createdMethodEdges + createdFallbackEdges;
                log.info("[Neo4j] 写入 {} 边: buffered={} createdMethod={} createdFallback={} createdTotal={}",
                    edgeType, typed.size(), createdMethodEdges, createdFallbackEdges, createdTotal);
                if ("SYS_UTIL_CALLS".equals(edgeType) && createdTotal == 0L) {
                    log.warn("[Neo4j] SYS_UTIL_CALLS 已缓冲但未成功落库: acceptedTypes={} resolvedFqns={}",
                        summarizeTopCounts(sysUtilAcceptedTypes, 8),
                        summarizeTopCounts(sysUtilResolvedFqns, 8));
                }
            }

            // DAO_CALLS 边（目标为 Dao 节点）
            List<Map<String, Object>> daoCallEdges = callsEdges.stream()
                .filter(e -> "DAO_CALLS".equals(e.get("type")))
                .collect(Collectors.toList());
            if (!daoCallEdges.isEmpty()) {
                batchWrite(session, daoCallEdges,
                    "UNWIND $batch AS row " +
                    "MATCH (caller:Method {signature: row.callerSig}) " +
                    "MATCH (dao:DaoMethod {id: row.targetFqn}) " +
                    "CREATE (caller)-[:DAO_CALLS {methodName: row.methodName, lineNo: row.lineNo}]->(dao)",
                    EDGE_BATCH_SIZE);
                log.info("[Neo4j] 写入 DAO_CALLS 边: {}", daoCallEdges.size());
            }

            if (!tableDaoEdges.isEmpty()) {
                batchWrite(session, tableDaoEdges,
                    "UNWIND $batch AS row " +
                    "MATCH (table:Table {id: row.tableId}) " +
                    "MATCH (dao:DaoMethod {id: row.daoMethodId}) " +
                    "MERGE (table)-[:EXPOSES_DAO]->(dao)",
                    EDGE_BATCH_SIZE);
                log.info("[Neo4j] 写入 EXPOSES_DAO 边: {}", tableDaoEdges.size());
            }
        }
    }

    private void clearGraphInBatches(Session session) {
        long relationshipCount = countGraphEntities(session, "MATCH ()-[r]->() RETURN count(r) AS c");
        long nodeCount = countGraphEntities(session, "MATCH (n) RETURN count(n) AS c");
        if (relationshipCount == 0L && nodeCount == 0L) {
            log.info("[Neo4j] 已清空旧图数据: relationships=0 nodes=0");
            return;
        }

        log.info("[Neo4j] 开始清理旧图数据: relationships={} nodes={}", relationshipCount, nodeCount);

        try {
            clearGraphWithServerSideTransactions(session);
            long remainingRelationships = countGraphEntities(session, "MATCH ()-[r]->() RETURN count(r) AS c");
            long remainingNodes = countGraphEntities(session, "MATCH (n) RETURN count(n) AS c");
            if (remainingRelationships != 0L || remainingNodes != 0L) {
                log.warn("[Neo4j] 服务端分事务清理后仍有残留: relationships={} nodes={}，回退客户端补删",
                         remainingRelationships, remainingNodes);
                long deletedRelationships = deleteInBatches(
                    session,
                    "MATCH ()-[r]->() " +
                    "WITH r LIMIT $limit " +
                    "DELETE r " +
                    "RETURN count(r) AS deleted",
                    "relationships"
                );
                long deletedNodes = deleteInBatches(
                    session,
                    "MATCH (n) " +
                    "WITH n LIMIT $limit " +
                    "DELETE n " +
                    "RETURN count(n) AS deleted",
                    "nodes"
                );
                log.info("[Neo4j] 已清空旧图数据: relationships={} nodes={}",
                         relationshipCount - remainingRelationships + deletedRelationships,
                         nodeCount - remainingNodes + deletedNodes);
                return;
            }
            log.info("[Neo4j] 已清空旧图数据: relationships={} nodes={}", relationshipCount, nodeCount);
        } catch (Exception e) {
            log.warn("[Neo4j] 服务端分事务清理失败，回退客户端分批删除: {}", e.getMessage());
            long deletedRelationships = deleteInBatches(
                session,
                "MATCH ()-[r]->() " +
                "WITH r LIMIT $limit " +
                "DELETE r " +
                "RETURN count(r) AS deleted",
                "relationships"
            );
            long deletedNodes = deleteInBatches(
                session,
                "MATCH (n) " +
                "WITH n LIMIT $limit " +
                "DELETE n " +
                "RETURN count(n) AS deleted",
                "nodes"
            );
            log.info("[Neo4j] 已清空旧图数据: relationships={} nodes={}", deletedRelationships, deletedNodes);
        }
    }

    private long deleteInBatches(Session session, String cypher, String label) {
        long total = 0L;
        while (true) {
            var records = session.run(cypher, Values.parameters("limit", DELETE_BATCH_SIZE)).list();
            long deleted = records.isEmpty() ? 0L : records.get(0).get("deleted").asLong();
            if (deleted <= 0L) {
                return total;
            }
            total += deleted;
            if (total == deleted || total % (DELETE_BATCH_SIZE * 20L) == 0L) {
                log.info("[Neo4j] 清理旧图 {} 进度: {}", label, total);
            }
        }
    }

    private void clearGraphWithServerSideTransactions(Session session) {
        String deleteRelationships =
            "MATCH ()-[r]->() " +
            "CALL { " +
            "  WITH r " +
            "  DELETE r " +
            "} IN TRANSACTIONS OF " + DELETE_BATCH_SIZE + " ROWS";
        String deleteNodes =
            "MATCH (n) " +
            "CALL { " +
            "  WITH n " +
            "  DELETE n " +
            "} IN TRANSACTIONS OF " + DELETE_BATCH_SIZE + " ROWS";
        session.run(deleteRelationships).consume();
        session.run(deleteNodes).consume();
    }

    private long countGraphEntities(Session session, String cypher) {
        return session.run(cypher).single().get("c").asLong();
    }

    private void batchWrite(Session session, List<Map<String, Object>> data, String cypher) {
        batchWrite(session, data, cypher, NODE_BATCH_SIZE);
    }

    private void batchWrite(Session session, List<Map<String, Object>> data, String cypher, int batchSize) {
        for (int i = 0; i < data.size(); i += batchSize) {
            List<Map<String, Object>> batch = data.subList(i, Math.min(i + batchSize, data.size()));
            session.run(cypher, Values.parameters("batch", batch)).consume();
        }
    }

    private long batchWriteCount(Session session, List<Map<String, Object>> data, String cypher, int batchSize) {
        long total = 0L;
        for (int i = 0; i < data.size(); i += batchSize) {
            List<Map<String, Object>> batch = data.subList(i, Math.min(i + batchSize, data.size()));
            var result = session.run(cypher, Values.parameters("batch", batch)).single();
            total += result.get("created").asLong();
        }
        return total;
    }

    private void backfillSysUtilEdgesToServiceOperations() {
        List<Map<String, Object>> sysUtilEdges = callsEdges.stream()
            .filter(edge -> "SYS_UTIL_CALLS".equals(edge.get("type")))
            .collect(Collectors.toList());
        if (sysUtilEdges.isEmpty()) {
            log.info("[Neo4j] Phase4 后补 SYS_UTIL_CALLS -> ServiceOperation: buffered=0");
            return;
        }

        try (Session session = driver.session()) {
            long created = batchWriteCount(session, sysUtilEdges,
                "UNWIND $batch AS row " +
                "MATCH (caller:Method {signature: row.callerSig}) " +
                "MATCH (stype:ServiceType {interfaceFqn: row.targetFqn})-[:DECLARES_OPERATION]->(op:ServiceOperation {methodName: row.methodName}) " +
                "MERGE (caller)-[r:SYS_UTIL_CALLS]->(op) " +
                "ON CREATE SET r.methodName = row.methodName, r.lineNo = row.lineNo " +
                "RETURN count(*) AS created",
                EDGE_BATCH_SIZE);
            log.info("[Neo4j] Phase4 后补 SYS_UTIL_CALLS -> ServiceOperation: buffered={} created={}",
                sysUtilEdges.size(), created);
        } catch (Exception e) {
            log.warn("[Neo4j] Phase4 后补 SYS_UTIL_CALLS 失败: {}", e.getMessage());
        }
    }

    private void backfillInterfaceNodesFromServiceMetadata() {
        try (Session session = driver.session()) {
            long created = session.run(
                "MATCH (n) " +
                "WHERE (n:ServiceType OR n:ServiceOperation) AND n.interfaceFqn IS NOT NULL AND trim(n.interfaceFqn) <> '' " +
                "WITH DISTINCT n.interfaceFqn AS fqn " +
                "MERGE (i:Interface {fqn: fqn}) " +
                "ON CREATE SET i.simpleName = CASE WHEN fqn CONTAINS '.' THEN split(fqn, '.')[size(split(fqn, '.')) - 1] ELSE fqn END " +
                "RETURN count(i) AS created").single().get("created").asLong();
            log.info("[Neo4j] Phase4 后补 Interface 节点: created={}", created);
        } catch (Exception e) {
            log.warn("[Neo4j] Phase4 后补 Interface 节点失败: {}", e.getMessage());
        }
    }

    private void backfillImplementsEdges() {
        if (implementsEdges.isEmpty()) {
            log.info("[Neo4j] Phase4 后补 IMPLEMENTS 边: buffered=0");
            return;
        }
        try (Session session = driver.session()) {
            long created = batchWriteCount(session, implementsEdges,
                "UNWIND $batch AS row " +
                "MATCH (c:Class {fqn: row.classFqn}) " +
                "MATCH (i:Interface {fqn: row.interfaceFqn}) " +
                "MERGE (c)-[r:IMPLEMENTS]->(i) " +
                "RETURN count(r) AS created",
                EDGE_BATCH_SIZE);
            log.info("[Neo4j] Phase4 后补 IMPLEMENTS 边: buffered={} created={}", implementsEdges.size(), created);
        } catch (Exception e) {
            log.warn("[Neo4j] Phase4 后补 IMPLEMENTS 边失败: {}", e.getMessage());
        }
    }

    private void backfillServiceImplementationEdges() {
        try (Session session = driver.session()) {
            long created = session.run(
                "MATCH (op:ServiceOperation) " +
                "MATCH (iface:Interface {fqn: op.interfaceFqn}) " +
                "CALL { " +
                "  WITH op, iface " +
                "  MATCH (impl:Class)-[:IMPLEMENTS]->(iface) " +
                "  MATCH (m:Method {classFqn: impl.fqn, name: op.methodName}) " +
                "  RETURN DISTINCT m " +
                "  UNION " +
                "  WITH op, iface " +
                "  MATCH (base:Class)-[:IMPLEMENTS]->(iface) " +
                "  MATCH path = (impl:Class)-[:EXTENDS*1..6]->(base) " +
                "  UNWIND [node IN nodes(path) | node.fqn] AS ownerFqn " +
                "  MATCH (m:Method {classFqn: ownerFqn, name: op.methodName}) " +
                "  RETURN DISTINCT m " +
                "} " +
                "MERGE (op)-[r:IMPLEMENTS_BY]->(m) " +
                "RETURN count(r) AS created").single().get("created").asLong();
            log.info("[Neo4j] Phase4 后补 IMPLEMENTS_BY 边: created={}", created);
        } catch (Exception e) {
            log.warn("[Neo4j] Phase4 后补 IMPLEMENTS_BY 边失败: {}", e.getMessage());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 辅助方法
    // ─────────────────────────────────────────────────────────────────────────

    private record DaoTarget(String daoClassName) {}
    private record SysUtilResolvedTarget(String typeId, String targetFqn) {}

    private boolean isSysUtilGetInstance(Expression expr) {
        if (!(expr instanceof MethodCallExpr mc)) return false;
        String name = mc.getNameAsString();
        if (!name.equals("getInstance") && !name.equals("getRemoteInstance") && !name.equals("getInsance")) return false;
        return mc.getScope().filter(s -> s instanceof NameExpr ne && ne.getNameAsString().equals("SysUtil")).isPresent();
    }

    private String extractClassArg(MethodCallExpr sysUtilCall) {
        if (sysUtilCall.getArguments().isEmpty()) return null;
        Expression arg0 = sysUtilCall.getArguments().get(0);
        if (arg0 instanceof ClassExpr ce) return ce.getTypeAsString().replaceAll("<.*>", "").trim();
        return null;
    }

    private Optional<SysUtilResolvedTarget> resolveSysUtilTarget(String rawTypeId,
                                                                 CompilationUnit cu,
                                                                 Map<String, String> importMap,
                                                                 String sourceKind) {
        String normalized = normalizeSysUtilTypeId(rawTypeId);
        if (normalized == null) {
            return Optional.empty();
        }
        if ("chain-call".equals(sourceKind)) {
            sysUtilChainDetectCount.incrementAndGet();
        } else if ("variable-assign".equals(sourceKind)) {
            sysUtilVarAssignDetectCount.incrementAndGet();
        }
        incrementCounter(sysUtilSeenTypes, normalized);

        Optional<SysUtilTargetRegistry.TargetMeta> metaOpt = sysUtilTargetRegistry.findByTypeId(normalized);
        if (metaOpt.isEmpty()) {
            sysUtilRejectedCount.incrementAndGet();
            incrementCounter(sysUtilRejectedTypes, normalized);
            return Optional.empty();
        }

        SysUtilTargetRegistry.TargetMeta meta = metaOpt.get();
        String targetFqn = resolveSysUtilTargetFqn(meta, cu, importMap);
        sysUtilAcceptedCount.incrementAndGet();
        incrementCounter(sysUtilAcceptedTypes, meta.getTypeId());
        incrementCounter(sysUtilResolvedFqns, targetFqn);
        return Optional.of(new SysUtilResolvedTarget(meta.getTypeId(), targetFqn));
    }

    private String resolveSysUtilTargetFqn(SysUtilTargetRegistry.TargetMeta meta,
                                           CompilationUnit cu,
                                           Map<String, String> importMap) {
        String typeId = meta.getTypeId();
        if (typeId.contains(".")) {
            return typeId;
        }
        String fromImport = importMap.get(typeId);
        if (fromImport != null) {
            return fromImport;
        }
        String fromIndex = simpleToFqn.get(typeId);
        if (fromIndex != null) {
            return fromIndex;
        }
        String packagePath = meta.getPackagePath();
        if (packagePath != null && !packagePath.isBlank()) {
            String normalizedPackage = packagePath.trim().replace('/', '.');
            if (normalizedPackage.endsWith("." + typeId) || normalizedPackage.equals(typeId)) {
                return normalizedPackage;
            }
            return normalizedPackage + "." + typeId;
        }
        return cu.getPackageDeclaration().map(pd -> pd.getNameAsString() + "." + typeId).orElse(typeId);
    }

    private String normalizeSysUtilTypeId(String rawTypeId) {
        if (rawTypeId == null) {
            return null;
        }
        String normalized = rawTypeId.replaceAll("<.*>", "").replaceAll("\\[]", "").trim();
        return normalized.isBlank() ? null : normalized;
    }

    private Optional<DaoTarget> resolveDaoTarget(Expression scope, Map<String, String> fieldTypeMap) {
        if (scope instanceof NameExpr nameExpr) {
            String scopeName = nameExpr.getNameAsString();
            if (isDaoIdentifier(scopeName)) {
                return Optional.of(new DaoTarget(scopeName));
            }
            if (fieldTypeMap.containsKey(scopeName)) {
                String fieldTypeName = simpleTypeName(fieldTypeMap.get(scopeName));
                if (isDaoIdentifier(fieldTypeName)) {
                    return Optional.of(new DaoTarget(fieldTypeName));
                }
            }
            return Optional.empty();
        }

        if (scope instanceof FieldAccessExpr fieldAccessExpr) {
            String terminalName = fieldAccessExpr.getNameAsString();
            if (isDaoIdentifier(terminalName)) {
                return Optional.of(new DaoTarget(terminalName));
            }
        }

        return Optional.empty();
    }

    private void registerDaoCall(String callerSig, DaoTarget daoTarget, String methodName, int lineNo) {
        String daoMethodId = daoTarget.daoClassName() + "#" + methodName;
        TableMeta tableMeta = tableMetadataResolver.findByDaoClassName(daoTarget.daoClassName()).orElse(null);
        daoMethodNodes.add(daoMethodNode(daoMethodId, daoTarget.daoClassName(), methodName, tableMeta));
        if (tableMeta != null) {
            tableNodes.add(tableNode(tableMeta));
            tableDaoEdges.add(Map.of(
                "tableId", tableMeta.tableId(),
                "daoMethodId", daoMethodId
            ));
        }
        callsEdges.add(Map.of(
            "callerSig", callerSig,
            "targetFqn", daoMethodId,
            "methodName", methodName,
            "lineNo", lineNo,
            "type", "DAO_CALLS"));
    }

    private void preloadTableNodes() {
        tableMetadataResolver.allMetadata().forEach(meta -> tableNodes.add(tableNode(meta)));
    }

    private Map<String, Object> tableNode(TableMeta meta) {
        return Map.of(
            "id", meta.tableId(),
            "longname", meta.tableLongname(),
            "domainKey", meta.domainKey(),
            "projectName", meta.projectName(),
            "xmlFilePath", meta.xmlFilePath(),
            "packagePath", meta.packagePath(),
            "schemaId", meta.schemaId(),
            "outerClassName", meta.outerClassName(),
            "outerClassFqn", meta.outerClassFqn(),
            "daoClassName", meta.daoClassName()
        );
    }

    private Map<String, Object> daoMethodNode(String id, String daoClassName, String methodName, TableMeta meta) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", id);
        node.put("daoClassName", daoClassName);
        node.put("methodName", methodName);
        if (meta != null) {
            node.put("tableId", meta.tableId());
            node.put("tableLongname", meta.tableLongname());
            node.put("domainKey", meta.domainKey());
            node.put("projectName", meta.projectName());
            node.put("outerClassName", meta.outerClassName());
            node.put("outerClassFqn", meta.outerClassFqn());
        }
        return node;
    }

    private boolean isDaoIdentifier(String value) {
        return value != null && value.matches("\\w+Dao");
    }

    private String stripDaoSuffix(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        return value.endsWith("Dao") ? value.substring(0, value.length() - 3) : value;
    }

    private String simpleTypeName(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        String normalized = value.replaceAll("<.*>", "").trim();
        int idx = normalized.lastIndexOf('.');
        return idx >= 0 ? normalized.substring(idx + 1) : normalized;
    }

    private String resolveTypeName(ClassOrInterfaceType type,
                                   CompilationUnit cu,
                                   Map<String, String> importMap) {
        String scopedName = type.getNameWithScope();
        if (scopedName.contains(".")) {
            return scopedName;
        }
        return resolveSimpleName(scopedName, cu, importMap);
    }

    private String resolveSimpleName(String name, CompilationUnit cu, Map<String, String> importMap) {
        if (name.contains(".")) return name;
        String fromImport = importMap.get(name);
        if (fromImport != null) return fromImport;
        String fromIndex = simpleToFqn.get(name);
        if (fromIndex != null) return fromIndex;
        return cu.getPackageDeclaration().map(pd -> pd.getNameAsString() + "." + name).orElse(name);
    }

    private Map<String, String> buildImportMap(CompilationUnit cu) {
        Map<String, String> map = new HashMap<>();
        for (var imp : cu.getImports()) {
            if (!imp.isAsterisk()) {
                String fqn = imp.getNameAsString();
                String simple = fqn.contains(".") ? fqn.substring(fqn.lastIndexOf('.') + 1) : fqn;
                map.put(simple, fqn);
            }
        }
        return map;
    }

    private boolean isIncluded(String pkg) {
        if (pkg == null || pkg.isBlank()) return false;
        for (String prefix : includePackages.split(",")) {
            if (pkg.startsWith(prefix.trim())) return true;
        }
        return false;
    }

    private void logSysUtilSummary() {
        log.info("[Neo4j] Phase2 SysUtil 统计: chainDetections={} varAssignments={} varInvocations={} accepted={} rejected={} bufferedEdges={}",
            sysUtilChainDetectCount.get(),
            sysUtilVarAssignDetectCount.get(),
            sysUtilVarInvokeCount.get(),
            sysUtilAcceptedCount.get(),
            sysUtilRejectedCount.get(),
            sysUtilBufferedEdgeCount.get());
        if (!sysUtilSeenTypes.isEmpty()) {
            log.info("[Neo4j] Phase2 SysUtil 目标Top: {}", summarizeTopCounts(sysUtilSeenTypes, 10));
        }
        if (!sysUtilAcceptedTypes.isEmpty()) {
            log.info("[Neo4j] Phase2 SysUtil 命中白名单Top: {}", summarizeTopCounts(sysUtilAcceptedTypes, 10));
        }
        if (!sysUtilRejectedTypes.isEmpty()) {
            log.info("[Neo4j] Phase2 SysUtil 未命中白名单Top: {}", summarizeTopCounts(sysUtilRejectedTypes, 10));
        }
        if (!sysUtilResolvedFqns.isEmpty()) {
            log.info("[Neo4j] Phase2 SysUtil 目标FQN Top: {}", summarizeTopCounts(sysUtilResolvedFqns, 10));
        }
    }

    private void incrementCounter(Map<String, AtomicInteger> counters, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        counters.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
    }

    private String summarizeTopCounts(Map<String, AtomicInteger> counters, int limit) {
        return counters.entrySet().stream()
            .sorted((left, right) -> Integer.compare(right.getValue().get(), left.getValue().get()))
            .limit(limit)
            .map(entry -> entry.getKey() + "=" + entry.getValue().get())
            .collect(Collectors.joining(", "));
    }

    private String stringValue(org.neo4j.driver.Record record, String key) {
        org.neo4j.driver.Value value = record.get(key);
        return value == null || value.isNull() ? null : value.asString();
    }

    private String inferNodeKind(String name, String filePath) {
        if (name.endsWith("ApsImpl") || name.endsWith("ApsSvtp")) return "APS";
        if (name.endsWith("BcsImpl")) return "BCS";
        if (name.endsWith("Dao") || filePath.contains("/namedsql/")) return "DAO";
        if (filePath.contains("/type/") || filePath.contains("/pojo/")) return "POJO";
        return "OTHER";
    }

    private String detectModule(Path file) {
        String s = file.toString().replace('\\', '/');
        for (String ws : (workspaceRoots == null ? "" : workspaceRoots).split(",")) {
            String r = ws.trim().replace('\\', '/');
            if (!r.isEmpty() && s.startsWith(r)) {
                String rel = s.substring(r.length()).replaceFirst("^/", "");
                String[] parts = rel.split("/");
                if (parts.length >= 2) return parts[0] + "/" + parts[1];
            }
        }
        return "unknown";
    }

    private String detectParentProject(Path file) {
        String s = file.toString().replace('\\', '/');
        for (String ws : (workspaceRoots == null ? "" : workspaceRoots).split(",")) {
            String r = ws.trim().replace('\\', '/');
            if (!r.isEmpty() && s.startsWith(r)) {
                String rel = s.substring(r.length()).replaceFirst("^/", "");
                String[] parts = rel.split("/");
                if (parts.length >= 1 && !parts[0].isBlank()) {
                    return parts[0];
                }
            }
        }
        return "unknown";
    }

    private List<Path> collectFiles() {
        List<Path> files = new ArrayList<>();
        List<String> roots = new ArrayList<>();
        if (sourceRoots != null && !sourceRoots.isBlank())
            for (String r : sourceRoots.split(",")) if (!r.isBlank()) roots.add(r.trim());
        if (workspaceRoots != null && !workspaceRoots.isBlank()) {
            for (String w : workspaceRoots.split(",")) {
                String ws = w.trim();
                if (ws.isEmpty()) continue;
                Path wsPath = Path.of(ws);
                if (!Files.exists(wsPath)) continue;
                try (Stream<Path> walk = Files.walk(wsPath, 8)) {
                    walk.filter(Files::isDirectory)
                        .filter(p -> {
                            String rel = wsPath.relativize(p).toString().replace('\\', '/');
                            return rel.endsWith("src/main/java") || rel.endsWith("target/gen");
                        })
                        .map(Path::toString).forEach(roots::add);
                } catch (IOException ignored) {}
            }
        }
        for (String root : roots) {
            Path p = Path.of(root);
            if (!Files.exists(p)) continue;
            try (Stream<Path> walk = Files.walk(p)) {
                walk.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> !f.toString().replace('\\', '/').contains("/test/"))
                    .forEach(files::add);
            } catch (IOException ignored) {}
        }
        return files;
    }

    private void clearBuffers() {
        methodsByType.clear();
        classNodes.clear(); interfaceNodes.clear(); methodNodes.clear();
        tableNodes.clear();
        daoMethodNodes.clear();
        tableDaoEdges.clear();
        implementsEdges.clear(); extendsEdges.clear();
        callsEdges.clear();
        sysUtilChainDetectCount.set(0);
        sysUtilVarAssignDetectCount.set(0);
        sysUtilVarInvokeCount.set(0);
        sysUtilAcceptedCount.set(0);
        sysUtilRejectedCount.set(0);
        sysUtilBufferedEdgeCount.set(0);
        sysUtilSeenTypes.clear();
        sysUtilAcceptedTypes.clear();
        sysUtilRejectedTypes.clear();
        sysUtilResolvedFqns.clear();
    }
}
