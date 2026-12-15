package com.axonlink.ai.daoindex.sqlinspect.persistence;

import com.axonlink.ai.daoindex.sqlinspect.slowsql.dto.ParsedSlowSqlRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * {@code dii_slow_sql} 读写 DAO（结果库 MySQL，V22 聚合行语义）。
 * <p>v2：行=（轮次, 微服务, 抽象SQL哈希）聚合（导入时已聚合），列表无需窗口函数；
 * 导出透视按 exec_count 求和。
 */
@Repository
public class DiiSlowSqlDao {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readSnapshot;
    private static final int IMPORT_CHUNK_SIZE = 2000;

    /**
     * 低频隐藏阈值：普通列表和导出过滤 exec_count &le; 该值的行。周报按完整业务键定位时保留原行。
     * （数据仍照常落库）；0 = 关闭过滤。
     * <b>不区分状态</b>——白名单在途/已通过、已优化、未生效同样过滤（用户明确决策：
     * 低频即噪音，一律不看；审批处理走白名单审批页，不受本过滤影响）。
     */
    @Value("${dii.slow-sql.hide-exec-count-lte:5}")
    private int hideExecCountLte = 5;

    public DiiSlowSqlDao(JdbcTemplate diiResultJdbcTemplate) {
        this.jdbc = diiResultJdbcTemplate;
        var manager = new DataSourceTransactionManager(diiResultJdbcTemplate.getDataSource());
        this.transactions = new TransactionTemplate(manager);
        this.readSnapshot = new TransactionTemplate(manager);
        this.readSnapshot.setReadOnly(true);
        this.readSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** 单测/运维调整阈值入口（生产走 yml 配置 dii.slow-sql.hide-exec-count-lte）。 */
    public void setHideExecCountLte(int v) {
        this.hideExecCountLte = v;
    }

    private static final String INSERT_SQL =
            "INSERT INTO dii_slow_sql " +
            " (service_name, domain, biz_type, abstract_sql, abstract_hash, " +
            "  max_time_cost_ms, max_time_cost_raw, exec_params, source_location, exec_count, " +
            "  round, repeat_rounds, imported_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /** 批量插入一批聚合行（同一轮次、同一导入时刻）。 */
    public int[] batchInsert(List<ParsedSlowSqlRow> rows, String round, LocalDateTime importedAt) {
        Timestamp ts = Timestamp.valueOf(importedAt);
        return jdbc.batchUpdate(INSERT_SQL, new BatchPreparedStatementSetter() {
            @Override public void setValues(PreparedStatement ps, int i) throws SQLException {
                ParsedSlowSqlRow r = rows.get(i);
                ps.setString(1, r.serviceName);
                ps.setString(2, r.domain);
                ps.setString(3, r.bizType);
                ps.setString(4, r.abstractSql);
                ps.setString(5, r.abstractHash);
                ps.setLong(6, r.maxTimeCostMs);
                ps.setString(7, r.maxTimeCostRaw);
                ps.setString(8, r.execParams);
                ps.setString(9, r.sourceLocation);
                ps.setInt(10, r.execCount);
                ps.setString(11, round);
                ps.setString(12, r.repeatRounds);
                ps.setTimestamp(13, ts);
            }
            @Override public int getBatchSize() { return rows.size(); }
        });
    }

    /** 同轮覆盖：删除整轮旧数据，返回删除行数。 */
    public int deleteByRound(String round) {
        return jdbc.update("DELETE FROM dii_slow_sql WHERE round = ?", round);
    }

    /** 整轮覆盖在同一事务中完成，分块插入失败时恢复旧轮数据。 */
    public int replaceRound(String round, List<ParsedSlowSqlRow> rows, LocalDateTime importedAt) {
        return replaceRound(round, rows, importedAt, null);
    }

    public int replaceRound(String round, List<ParsedSlowSqlRow> rows, LocalDateTime importedAt, String environment) {
        String env = normalizeEnvironment(environment);
        Integer deleted = transactions.execute(status -> {
            Map<String, Object> binding = lockRound(round);
            String knownEnv = (String) binding.get("environment");
            if (knownEnv != null && !knownEnv.equals(env)) {
                throw new IllegalArgumentException("该轮次已归属环境 " + knownEnv + "，请核对导入环境及轮次");
            }
            jdbc.update("UPDATE dii_slow_sql_ai_round SET environment = ?, imported_at = ?, "
                    + "source_version = source_version + 1 WHERE round_name = ?", env, Timestamp.valueOf(importedAt), round);
            int count = deleteByRound(round);
            for (int start = 0; start < rows.size(); start += IMPORT_CHUNK_SIZE) {
                batchInsert(rows.subList(start, Math.min(start + IMPORT_CHUNK_SIZE, rows.size())), round, importedAt);
            }
            return count;
        });
        return java.util.Objects.requireNonNull(deleted, "慢SQL轮次覆盖事务未完成");
    }

    /** 整轮导入与 AI 输入冻结共用该行锁。调用方必须持有结果库事务。 */
    public Map<String, Object> lockRound(String round) {
        jdbc.update("INSERT INTO dii_slow_sql_ai_round (round_name) VALUES (?) "
                + "ON DUPLICATE KEY UPDATE round_name = dii_slow_sql_ai_round.round_name", round);
        return jdbc.queryForMap("SELECT environment, week_start, source_version "
                + "FROM dii_slow_sql_ai_round WHERE round_name = ? FOR UPDATE", round);
    }

    public static String normalizeEnvironment(String environment) {
        if (environment == null || environment.isBlank()) return null;
        String env = environment.trim().toLowerCase(java.util.Locale.ROOT);
        if (env.length() > 64) throw new IllegalArgumentException("环境标识不能超过 64 字符");
        return env;
    }

    /**
     * 「重复出现轮次」底料：排除指定轮次后，库中每个 (service_name, abstract_hash)
     * 出现过的轮次集合。键 = {@code service_name + "\n" + abstract_hash}（与导入聚合键一致），
     * 值 = 轮次名称集合（TreeSet 自然序，仅用于展示重复记录）。
     */
    public Map<String, TreeSet<String>> roundsByKeyExcluding(String excludeRound) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT service_name, abstract_hash, round FROM dii_slow_sql WHERE round <> ?",
                excludeRound);
        Map<String, TreeSet<String>> map = new HashMap<>();
        for (Map<String, Object> r : rows) {
            String key = r.get("service_name") + "\n" + r.get("abstract_hash");
            map.computeIfAbsent(key, k -> new TreeSet<>()).add(String.valueOf(r.get("round")));
        }
        return map;
    }

    // ── 页面列表（聚合行直查，无窗口函数）──

    /** 台账与轮次分析共用低频门槛。alias 是查询定义中的表别名。 */
    public String listFrequencyFilter(String alias, List<Object> args) {
        if (hideExecCountLte <= 0) return "";
        args.add(hideExecCountLte);
        return " AND " + alias + ".exec_count > ? ";
    }

    /** 过滤条件拼装（domain / bizType / keyword / whitelistStatus / optimizeStatus / initiator / round / approverUser）。 */
    private void appendFilters(StringBuilder sb, List<Object> args,
                               String domain, String bizType, String keyword,
                               String whitelistStatus, String optimizeStatus, String initiator,
                               String curApprover, List<String> curApproverUsers,
                               String round, String approverUser) {
        // 低频隐藏：次数 ≤ 阈值 的行一律不展示/不导出（三条查询路径统一走这里）。
        // 不区分状态——白名单在途/已通过、已优化、未生效同样过滤（低频即噪音）。
        // 例外（2026-07-16 修正）：「该我审批」视图（approverUser 非空，铃铛跳转）不过滤——
        // 慢SQL审批的唯一入口就是本列表，低频也得能审完，否则在途申请永远卡死。
        if (approverUser == null || approverUser.isBlank()) {
            sb.append(listFrequencyFilter("s", args));
        }
        if (domain != null && !domain.isBlank()) { sb.append(" AND s.domain = ? "); args.add(domain.trim()); }
        if (bizType != null && !bizType.isBlank()) { sb.append(" AND s.biz_type = ? "); args.add(bizType.trim()); }
        if (keyword != null && !keyword.isBlank()) {
            sb.append(" AND (s.abstract_sql LIKE ? OR s.service_name LIKE ? OR s.source_location LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            args.add(like); args.add(like); args.add(like);
        }
        if (whitelistStatus != null && !whitelistStatus.isBlank()) {
            if ("NONE".equalsIgnoreCase(whitelistStatus)) {
                sb.append(" AND s.whitelist_status IS NULL ");
            } else {
                sb.append(" AND s.whitelist_status = ? "); args.add(whitelistStatus.trim());
            }
        }
        // 优化状态过滤：NONE=未处理(IS NULL)，否则精确匹配 OPTIMIZED / REGRESSED
        if (optimizeStatus != null && !optimizeStatus.isBlank()) {
            if ("NONE".equalsIgnoreCase(optimizeStatus)) {
                sb.append(" AND s.optimize_status IS NULL ");
            } else {
                sb.append(" AND s.optimize_status = ? "); args.add(optimizeStatus.trim());
            }
        }
        // 发起人模糊（姓名或工号）：白名单在途→申请人；否则已标优化→打标人（与「发起人」列口径一致）
        if (initiator != null && !initiator.isBlank()) {
            sb.append(" AND ( (s.whitelist_status IS NOT NULL AND (w.applicant LIKE ? OR w.applicant_name LIKE ?)) " +
                      "    OR (s.whitelist_status IS NULL AND s.optimize_status IS NOT NULL " +
                      "        AND (o.optimized_by LIKE ? OR o.optimized_by_name LIKE ?)) ) ");
            String like = "%" + initiator.trim() + "%";
            args.add(like); args.add(like); args.add(like); args.add(like);
        }
        // 当前审批人模糊：工号 LIKE + 姓名(yml display 预匹配出的 username 集)。口径与「当前审批人」列一致：
        // 待一级/二级退回→l1_approver；待二级→l2_approver
        if ((curApprover != null && !curApprover.isBlank())
                || (curApproverUsers != null && !curApproverUsers.isEmpty())) {
            StringBuilder l1Cond = new StringBuilder();
            StringBuilder l2Cond = new StringBuilder();
            List<Object> condArgs = new ArrayList<>();
            if (curApprover != null && !curApprover.isBlank()) {
                l1Cond.append("w.l1_approver LIKE ?");
                l2Cond.append("w.l2_approver LIKE ?");
            }
            if (curApproverUsers != null && !curApproverUsers.isEmpty()) {
                String in = String.join(",", java.util.Collections.nCopies(curApproverUsers.size(), "?"));
                if (l1Cond.length() > 0) { l1Cond.append(" OR "); l2Cond.append(" OR "); }
                l1Cond.append("w.l1_approver IN (").append(in).append(")");
                l2Cond.append("w.l2_approver IN (").append(in).append(")");
            }
            sb.append(" AND ( (s.whitelist_status IN ('PENDING_L1','REJECTED_L2') AND (").append(l1Cond).append(")) ")
              .append("    OR (s.whitelist_status = 'PENDING_L2' AND (").append(l2Cond).append(")) ) ");
            // 参数按出现顺序：l1 段（LIKE? + IN…），再 l2 段（LIKE? + IN…）
            if (curApprover != null && !curApprover.isBlank()) args.add("%" + curApprover.trim() + "%");
            if (curApproverUsers != null) args.addAll(curApproverUsers);
            if (curApprover != null && !curApprover.isBlank()) args.add("%" + curApprover.trim() + "%");
            if (curApproverUsers != null) args.addAll(curApproverUsers);
        }
        if (round != null && !round.isBlank()) { sb.append(" AND s.round = ? "); args.add(round.trim()); }
        // 「该我审批」：行的白名单申请处于待审，且当前用户是对应级别审批人（铃铛慢SQL待办用）
        if (approverUser != null && !approverUser.isBlank()) {
            sb.append(" AND s.whitelist_status IN ('PENDING_L1','PENDING_L2','REJECTED_L2') " +
                      " AND s.whitelist_app_id IN (SELECT id FROM dii_whitelist_application " +
                      "   WHERE (status IN ('PENDING_L1','REJECTED_L2') AND l1_approver=?) OR (status='PENDING_L2' AND l2_approver=?)) ");
            args.add(approverUser.trim()); args.add(approverUser.trim());
        }
    }

    private static final String LIST_SELECT =
                "SELECT s.id, s.service_name, s.domain, s.biz_type, s.abstract_sql, s.abstract_hash, " +
                "       s.max_time_cost_ms, s.max_time_cost_raw, s.exec_params, s.source_location, " +
                "       s.exec_count, s.round, s.repeat_rounds, " +
                "       s.whitelist_app_id, s.whitelist_status, s.is_whitelist, " +
                "       s.optimize_status, s.optimized_round, s.reappeared_round, " +
                "       o.optimized_by, o.optimized_by_name, o.optimize_note, " +
                // 发起人（当前活跃路线）：白名单在途→申请人；否则已标优化→打标人。撤销/未处理→空
                "       CASE WHEN s.whitelist_status IS NOT NULL THEN w.applicant " +
                "            WHEN s.optimize_status IS NOT NULL THEN o.optimized_by END AS initiator, " +
                "       CASE WHEN s.whitelist_status IS NOT NULL THEN w.applicant_name " +
                "            WHEN s.optimize_status IS NOT NULL THEN o.optimized_by_name END AS initiator_name, " +
                // 当前审批人：待一级/二级退回→一级；待二级→二级；已通过/一级退回→空
                "       CASE WHEN s.whitelist_status IN ('PENDING_L1','REJECTED_L2') THEN w.l1_approver " +
                "            WHEN s.whitelist_status = 'PENDING_L2' THEN w.l2_approver END AS current_approver " +
                "  FROM dii_slow_sql s " +
                "  LEFT JOIN dii_slow_sql_optimization o " +
                "    ON o.service_name = s.service_name AND o.abstract_hash = s.abstract_hash " +
                "  LEFT JOIN dii_whitelist_application w ON w.id = s.whitelist_app_id " +
                " WHERE 1=1 ";

    public record ObservationPage(List<Map<String, Object>> items, int total, long sourceVersion) {}

    /** 核对来源版号和读明细共用同一快照，按完整业务键允许显式定位低频行。 */
    public ObservationPage findObservation(String round, String serviceName, String hash, Long expectedVersion) {
        return readSnapshot.execute(tx -> {
            long version = jdbc.queryForObject("SELECT COALESCE(MAX(source_version),0) "
                    + "FROM dii_slow_sql_ai_round WHERE round_name=?", Long.class, round);
            if (expectedVersion != null && expectedVersion != version) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该轮次已重导，请查看报告的历史快照");
            }
            List<Map<String, Object>> items = jdbc.queryForList(LIST_SELECT
                    + " AND s.round=? AND s.service_name=? AND s.abstract_hash=?", round, serviceName, hash);
            items.forEach(item -> item.put("low_frequency", hideExecCountLte > 0
                    && ((Number) item.get("exec_count")).longValue() <= hideExecCountLte));
            return new ObservationPage(items, items.size(), version);
        });
    }

    /** 列表：聚合行直查（导入时已按 轮次+微服务+哈希 聚合），按最大耗时倒序分页。 */
    public List<Map<String, Object>> listAggregated(String domain, String bizType, String keyword,
                                                     String whitelistStatus, String optimizeStatus,
                                                     String initiator,
                                                     String curApprover, List<String> curApproverUsers,
                                                     String round, String approverUser,
                                                     int limit, int offset) {
        StringBuilder sb = new StringBuilder(LIST_SELECT);
        List<Object> args = new ArrayList<>();
        appendFilters(sb, args, domain, bizType, keyword, whitelistStatus, optimizeStatus, initiator, curApprover, curApproverUsers, round, approverUser);
        sb.append(" ORDER BY s.max_time_cost_ms DESC, s.id ASC LIMIT ? OFFSET ?");
        args.add(Math.min(Math.max(limit, 1), 500));
        args.add(Math.max(offset, 0));
        return jdbc.queryForList(sb.toString(), args.toArray());
    }

    /** 列表总数（同过滤条件）。 */
    public long countAggregated(String domain, String bizType, String keyword,
                                String whitelistStatus, String optimizeStatus,
                                String initiator,
                                String curApprover, List<String> curApproverUsers,
                                String round, String approverUser) {
        StringBuilder sb = new StringBuilder(
                "SELECT COUNT(*) FROM dii_slow_sql s " +
                "  LEFT JOIN dii_slow_sql_optimization o " +
                "    ON o.service_name = s.service_name AND o.abstract_hash = s.abstract_hash " +
                "  LEFT JOIN dii_whitelist_application w ON w.id = s.whitelist_app_id " +
                " WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        appendFilters(sb, args, domain, bizType, keyword, whitelistStatus, optimizeStatus, initiator, curApprover, curApproverUsers, round, approverUser);
        Long n = jdbc.queryForObject(sb.toString(), Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    /** 去重 domain 下拉（中文领域，含 平台）。 */
    public List<String> listDistinctDomains() {
        return jdbc.queryForList(
                "SELECT DISTINCT domain FROM dii_slow_sql ORDER BY domain", String.class);
    }

    /** 去重 biz_type 下拉（中文类型）。 */
    public List<String> listDistinctBizTypes() {
        return jdbc.queryForList(
                "SELECT DISTINCT biz_type FROM dii_slow_sql ORDER BY biz_type", String.class);
    }

    /** 全部轮次按导入时间升序，同一秒导入时按最大行 ID 排序。 */
    public List<String> distinctRoundsSorted() {
        return jdbc.queryForList(
                "SELECT round FROM dii_slow_sql GROUP BY round ORDER BY MAX(imported_at), MAX(id)", String.class);
    }

    /**
     * 概览仪表盘：按轮次聚合最近导入的 {@code lastN} 轮（导入时间升序）。
     * 每行 {round, total(问题数=聚合行数), repeat_cnt(重复出现=repeat_rounds非空),
     * wl_applying(白名单申请中), wl_approved(已申请白名单)}——白名单谓词与大屏其他图同口径。
     */
    public List<Map<String, Object>> aggregateByRound(int lastN) {
        List<Map<String, Object>> all = jdbc.queryForList(
                "SELECT round, COUNT(*) AS total, " +
                "       SUM(CASE WHEN repeat_rounds IS NOT NULL AND repeat_rounds <> '' THEN 1 ELSE 0 END) AS repeat_cnt, " +
                "       SUM(CASE WHEN " + DiiDashboardDao.wlApplying("") + " THEN 1 ELSE 0 END) AS wl_applying, " +
                "       SUM(CASE WHEN " + DiiDashboardDao.wlApproved("") + " THEN 1 ELSE 0 END) AS wl_approved " +
                "  FROM dii_slow_sql GROUP BY round ORDER BY MAX(imported_at), MAX(id)");
        int n = Math.max(1, lastN);
        return all.size() <= n ? all : new ArrayList<>(all.subList(all.size() - n, all.size()));
    }

    /**
     * 概览仪表盘：按领域分布（横向堆叠条用）。v4 改口径：每行按 <b>类型(biz_type)</b> 拆——
     * {domain, biz_online(联机), biz_batch(批量), biz_hotspot(热点账户), biz_other(其他), total}，
     * 四段互斥求和=该领域慢SQL总数（前端默认堆 联机/批量/热点账户，其他仅在有数据时追加）。
     * 不再带白名单口径。按 total 倒序，前端再按固定领域序排。
     */
    public List<Map<String, Object>> aggregateByDomain() {
        return jdbc.queryForList(
                "SELECT domain, COUNT(*) AS total, " +
                "       SUM(CASE WHEN biz_type='联机'     THEN 1 ELSE 0 END) AS biz_online, " +
                "       SUM(CASE WHEN biz_type='批量'     THEN 1 ELSE 0 END) AS biz_batch, " +
                "       SUM(CASE WHEN biz_type='热点账户' THEN 1 ELSE 0 END) AS biz_hotspot, " +
                "       SUM(CASE WHEN biz_type NOT IN ('联机','批量','热点账户') THEN 1 ELSE 0 END) AS biz_other, " +
                // 重复出现：repeat_rounds 非空（该 微服务+抽象SQL 曾在历史轮次出现过）。跨类型子集，分组柱单列展示
                "       SUM(CASE WHEN repeat_rounds IS NOT NULL AND repeat_rounds <> '' THEN 1 ELSE 0 END) AS repeat_cnt " +
                // 只统计「未申请白名单」的慢SQL（whitelist_status IS NULL）；申请中/已审批的不计入本分布
                "  FROM dii_slow_sql WHERE whitelist_status IS NULL GROUP BY domain ORDER BY total DESC");
    }

    /**
     * 导出用：与 {@link #listAggregated} 同过滤条件的<b>全量</b>行（跨分页，不 OFFSET）。
     * v3 口径：导出与页面筛选联动、列与页面一致；上限 50000 行兜底防内存炸。
     */
    public List<Map<String, Object>> listAggregatedAll(String domain, String bizType, String keyword,
                                                       String whitelistStatus, String optimizeStatus,
                                                       String initiator,
                                                       String curApprover, List<String> curApproverUsers,
                                                       String round, String approverUser) {
        StringBuilder sb = new StringBuilder(
                "SELECT s.service_name, s.domain, s.biz_type, s.abstract_sql, " +
                "       s.max_time_cost_ms, s.max_time_cost_raw, s.exec_params, s.source_location, " +
                "       s.exec_count, s.round, s.repeat_rounds, s.whitelist_status, " +
                "       s.optimize_status, s.optimized_round, s.reappeared_round, " +
                "       o.optimized_by, o.optimized_by_name, o.optimize_note " +
                "  FROM dii_slow_sql s " +
                "  LEFT JOIN dii_slow_sql_optimization o " +
                "    ON o.service_name = s.service_name AND o.abstract_hash = s.abstract_hash " +
                "  LEFT JOIN dii_whitelist_application w ON w.id = s.whitelist_app_id " +
                " WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        appendFilters(sb, args, domain, bizType, keyword, whitelistStatus, optimizeStatus, initiator, curApprover, curApproverUsers, round, approverUser);
        sb.append(" ORDER BY s.max_time_cost_ms DESC, s.id ASC LIMIT 50000");
        return jdbc.queryForList(sb.toString(), args.toArray());
    }

    // ── 白名单同步（被 WhitelistApplicationService 调）──

    /**
     * 把 (微服务, 抽象SQL) 的所有行（跨轮次）置成申请的当前状态；approved→is_whitelist 置 1；
     * 非通过不回收（与池/项一致）。
     * <p>v2：白名单粒度 = (service_name + abstract_hash)；serviceName 为空退化为仅按 hash
     * （兼容历史无微服务的申请）。
     */
    public int syncWhitelistByServiceAndHash(String serviceName, String abstractHash,
                                             long appId, String status, boolean approved) {
        if (abstractHash == null || abstractHash.isEmpty()) return 0;
        if (serviceName == null || serviceName.isBlank()) {
            return jdbc.update(
                    "UPDATE dii_slow_sql SET whitelist_app_id = ?, whitelist_status = ?, " +
                    "       is_whitelist = CASE WHEN ? THEN 1 ELSE is_whitelist END " +
                    " WHERE abstract_hash = ?",
                    appId, status, approved, abstractHash);
        }
        return jdbc.update(
                "UPDATE dii_slow_sql SET whitelist_app_id = ?, whitelist_status = ?, " +
                "       is_whitelist = CASE WHEN ? THEN 1 ELSE is_whitelist END " +
                " WHERE service_name = ? AND abstract_hash = ?",
                appId, status, approved, serviceName.trim(), abstractHash);
    }

    /** 取消申请：清冗余字段(不动 is_whitelist，与池一致)。 */
    public int clearWhitelistByAppId(long appId) {
        return jdbc.update(
                "UPDATE dii_slow_sql SET whitelist_app_id = NULL, whitelist_status = NULL " +
                " WHERE whitelist_app_id = ?", appId);
    }

    // ── 已优化状态（被 SlowSqlOptimizeService 调）──

    /** 校验指定轮次是否包含该 (微服务, 抽象SQL)。 */
    public boolean containsInRound(String serviceName, String abstractHash, String round) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_slow_sql WHERE service_name = ? AND abstract_hash = ? AND round = ?",
                Long.class, serviceName, abstractHash, round);
        return n != null && n > 0;
    }

    /** 把优化态（状态 + R0 + 又现轮次）按 (微服务, 抽象SQL) 盖到所有轮次的行（跨轮一致）。 */
    public int syncOptimizeByServiceAndHash(String serviceName, String abstractHash,
                                            String optimizeStatus, String optimizedRound, String reappearedRound) {
        if (abstractHash == null || abstractHash.isEmpty()) return 0;
        return jdbc.update(
                "UPDATE dii_slow_sql SET optimize_status = ?, optimized_round = ?, reappeared_round = ? " +
                " WHERE service_name = ? AND abstract_hash = ?",
                optimizeStatus, optimizedRound, reappearedRound, serviceName, abstractHash);
    }

    public void inheritCurrentOptimization(String serviceName, String abstractHash) {
        String source = " FROM dii_slow_sql_optimization WHERE service_name = ? AND abstract_hash = ?";
        jdbc.update("UPDATE dii_slow_sql SET optimize_status = (SELECT status" + source + "), " +
                        "optimized_round = (SELECT optimized_round" + source + "), " +
                        "reappeared_round = (SELECT reappeared_round" + source + ") " +
                        "WHERE service_name = ? AND abstract_hash = ?",
                serviceName, abstractHash, serviceName, abstractHash, serviceName, abstractHash, serviceName, abstractHash);
    }

    /** 取消已优化：清空该 (微服务, 抽象SQL) 所有轮次行的 3 冗余列。 */
    public int clearOptimizeByServiceAndHash(String serviceName, String abstractHash) {
        return jdbc.update(
                "UPDATE dii_slow_sql SET optimize_status = NULL, optimized_round = NULL, reappeared_round = NULL " +
                " WHERE service_name = ? AND abstract_hash = ?",
                serviceName, abstractHash);
    }

    // ── 白名单 / 优化 互斥判定（两条路线二选一，按冗余列查，任意轮次行命中即在该路线上）──

    /** 该 (微服务, 抽象SQL) 是否已在白名单流程中（申请中/已通过/已退回，任意轮次行 whitelist_status 非空）。 */
    public boolean hasWhitelistByServiceAndHash(String serviceName, String abstractHash) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_slow_sql " +
                " WHERE service_name = ? AND abstract_hash = ? AND whitelist_status IS NOT NULL",
                Long.class, serviceName, abstractHash);
        return n != null && n > 0;
    }

    /**
     * 该 (微服务, 抽象SQL) 的优化是否<b>生效中</b>（optimize_status = OPTIMIZED）。
     * REGRESSED（未生效）不算——上次尝试已失败归档，路线重新开放：可再「去优化」也可转「申请白名单」。
     */
    public boolean hasActiveOptimizeByServiceAndHash(String serviceName, String abstractHash) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM dii_slow_sql " +
                " WHERE service_name = ? AND abstract_hash = ? AND optimize_status = 'OPTIMIZED'",
                Long.class, serviceName, abstractHash);
        return n != null && n > 0;
    }
}
