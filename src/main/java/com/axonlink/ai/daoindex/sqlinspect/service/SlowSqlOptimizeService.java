package com.axonlink.ai.daoindex.sqlinspect.service;

import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSlowSqlDao;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiSlowSqlOptimizeDao;
import com.axonlink.ai.daoindex.sqlinspect.persistence.DiiWhitelistApplicationDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 慢SQL「已优化」自助标记 + 跨轮次「优化未生效」检测。
 * <p>真身存 {@link DiiSlowSqlOptimizeDao}（跨轮次身份键 service+hash），冗余态盖到
 * {@link DiiSlowSqlDao} 的行供列表秒渲染。按轮次名前缀区分环境，在环境内比较导入顺序。
 * <p><b>一致性</b>：结果库无事务管理器（与白名单 service 同口径，不套 {@code @Transactional}）。
 * 真身表为唯一事实源，冗余列靠「导入时重新同步」（步骤⑤）做最终一致。为此写序刻意如下：
 * mark 先写真身后同步冗余；unmark 先清冗余后删真身——保证任一步失败时真身都能在下次导入被重新同步，
 * 不留孤儿冗余列。
 */
@Service
public class SlowSqlOptimizeService {

    private static final Logger log = LoggerFactory.getLogger(SlowSqlOptimizeService.class);
    private static final Pattern ENVIRONMENT_PREFIX = Pattern.compile("^[A-Za-z]+");

    private final DiiSlowSqlOptimizeDao optimizeDao;
    private final DiiSlowSqlDao slowSqlDao;
    private final DiiWhitelistApplicationDao whitelistDao;

    public SlowSqlOptimizeService(DiiSlowSqlOptimizeDao optimizeDao, DiiSlowSqlDao slowSqlDao,
                                  DiiWhitelistApplicationDao whitelistDao) {
        this.optimizeDao = optimizeDao;
        this.slowSqlDao = slowSqlDao;
        this.whitelistDao = whitelistDao;
    }

    private static String environmentOf(String round) {
        var prefix = ENVIRONMENT_PREFIX.matcher(round);
        return prefix.find() ? prefix.group().toLowerCase(Locale.ROOT) : "";
    }

    private String requireLatestRound(String serviceName, String abstractHash, String requestedRound) {
        List<String> rounds = slowSqlDao.distinctRoundsSorted();
        if (rounds.isEmpty()) throw new IllegalArgumentException("慢SQL池中没有可操作的批次");
        String selected = requestedRound == null ? rounds.get(rounds.size() - 1) : requestedRound.trim();
        String environment = environmentOf(selected);
        for (int index = rounds.size() - 1; index >= 0; index--) {
            String current = rounds.get(index);
            if (!environment.equals(environmentOf(current))) continue;
            if (!current.equals(selected)) break;
            if (!slowSqlDao.containsInRound(serviceName, abstractHash, current)) {
                throw new IllegalArgumentException("该批次中没有这条慢SQL，请刷新后重试");
            }
            return current;
        }
        throw new IllegalArgumentException("仅可操作当前环境最新导入的批次，请刷新后重试");
    }

    public String mark(String serviceName, String abstractHash,
                       String optimizedBy, String optimizedByName, String note) {
        return mark(serviceName, abstractHash, optimizedBy, optimizedByName, note, null);
    }

    /**
     * 标记「已优化」：新尝试锚定所选环境的最新导入轮次；编辑保留原锚点。
     * 记录优化人工号/姓名 + 优化内容；可对同一 SQL 反复标记（含 REGRESSED 后重新标记，内容会更新）。
     * @param optimizedBy     优化人工号（当前登录用户，取不到回退登录名）
     * @param optimizedByName 优化人姓名（按工号解析的快照）
     * @param note            优化内容（≤200字，必填由 controller 校验）
     * @return 锚定轮次 R0
     * @throws IllegalArgumentException 该 SQL 不在慢SQL池中（无从锚定）
     */
    public String mark(String serviceName, String abstractHash,
                       String optimizedBy, String optimizedByName, String note, String round) {
        String selected = requireLatestRound(serviceName, abstractHash, round);
        Map<String, Object> existing = optimizeDao.findByKey(serviceName, abstractHash);
        // 新一次尝试 = 首次打标 / 未生效(REGRESSED)后重新打标；仍是 OPTIMIZED 的编辑不算新尝试。
        boolean newAttempt = existing == null
                || DiiSlowSqlOptimizeDao.STATUS_REGRESSED.equals(existing.get("status"));
        String r0 = newAttempt ? selected : (String) existing.get("optimized_round");
        // 互斥：白名单与优化二选一——「新尝试」在白名单流程中被拦（未生效后若已转投白名单，优化路线关闭）；
        // 仍是 OPTIMIZED 的编辑放行（兼容互斥规则上线前的存量双态行）。
        if (newAttempt && slowSqlDao.hasWhitelistByServiceAndHash(serviceName, abstractHash)) {
            throw new IllegalArgumentException("该SQL已在白名单流程中（申请/审批/已通过），白名单与优化互斥，不能标记已优化");
        }
        LocalDateTime now = LocalDateTime.now();
        optimizeDao.upsertOptimized(serviceName, abstractHash, r0, optimizedBy, optimizedByName, note, now);
        slowSqlDao.syncOptimizeByServiceAndHash(
                serviceName, abstractHash, DiiSlowSqlOptimizeDao.STATUS_OPTIMIZED, r0, null);
        // 优化路线（追加不删）：新尝试 → 追加一条；OPTIMIZED 编辑 → 更新最新一条（保留原 R0 与失败痕迹）。
        if (newAttempt) {
            optimizeDao.appendHistory(serviceName, abstractHash, r0, optimizedBy, optimizedByName, note, now);
        } else {
            optimizeDao.updateLatestHistory(serviceName, abstractHash, optimizedBy, optimizedByName, note, now);
        }
        return r0;
    }

    /** 优化路线：该 (微服务, 抽象SQL) 的全部优化尝试（升序=第1次→最新），悬浮弹层用。 */
    public List<Map<String, Object>> listHistory(String serviceName, String abstractHash) {
        return optimizeDao.listHistory(serviceName, abstractHash);
    }

    /**
     * 统一处理路径：优化侧（标记/撤销，未生效作为标记事件的标签）+ 白名单侧（申请/审批/退回/撤回）
     * 按时间升序合并成一条时间线——"优化→未生效→撤销→申请白名单→…"一眼看全。
     * 事件字段：kind(OPTIMIZE/WHITELIST)、action、actor、actorName、note、at、
     * 及优化标记事件附带 round / reappearedRound。
     */
    public List<Map<String, Object>> journey(String serviceName, String abstractHash) {
        List<Map<String, Object>> events = new java.util.ArrayList<>();
        for (Map<String, Object> h : optimizeDao.listHistory(serviceName, abstractHash)) {
            Map<String, Object> mark = new java.util.LinkedHashMap<>();
            mark.put("kind", "OPTIMIZE");
            mark.put("action", "MARK");
            mark.put("actor", h.get("optimized_by"));
            mark.put("actorName", h.get("optimized_by_name"));
            mark.put("note", h.get("optimize_note"));
            mark.put("round", h.get("optimized_round"));
            mark.put("reappearedRound", h.get("reappeared_round"));
            mark.put("at", h.get("optimized_at"));
            events.add(mark);
            if (h.get("revoked_at") != null) {
                Map<String, Object> revoke = new java.util.LinkedHashMap<>();
                revoke.put("kind", "OPTIMIZE");
                revoke.put("action", "REVOKE");
                revoke.put("actor", h.get("revoked_by"));
                revoke.put("actorName", h.get("revoked_by_name"));
                revoke.put("at", h.get("revoked_at"));
                events.add(revoke);
            }
        }
        for (Map<String, Object> f : whitelistDao.listFlowBySlowKey(abstractHash, serviceName)) {
            Map<String, Object> e = new java.util.LinkedHashMap<>();
            e.put("kind", "WHITELIST");
            e.put("action", f.get("action"));
            e.put("actor", f.get("actor"));
            e.put("actorName", f.get("actor_name"));
            e.put("note", f.get("opinion"));
            e.put("at", f.get("created_at"));
            events.add(e);
        }
        // 时间均为 "yyyy-MM-dd HH:mm:ss[.f]" 字符串，字典序=时间序；稳定排序保持同刻事件的来源顺序
        events.sort(java.util.Comparator.comparing(e2 -> String.valueOf(e2.get("at"))));
        return events;
    }

    public void revoke(String serviceName, String abstractHash, String revokedBy, String revokedByName) {
        revoke(serviceName, abstractHash, revokedBy, revokedByName, null);
    }

    /**
     * 撤销优化：互斥的出口——生效中(OPTIMIZED)的 SQL 想走白名单必须先撤销。
     * 撤销人(工号/姓名)与时间盖到最新路线条目（审计留痕，路线不删），随后清冗余列、删真身，
     * 行回「未处理」→ 白名单可申请。写序：先盖章/清冗余、后删真身——任一步失败时真身仍在，
     * 下次导入会重新同步冗余列，收敛到一致态（与非事务一致性设计同口径）。
     * @throws IllegalArgumentException 该 SQL 未标记优化
     */
    public void revoke(String serviceName, String abstractHash, String revokedBy, String revokedByName, String round) {
        requireLatestRound(serviceName, abstractHash, round);
        Map<String, Object> existing = optimizeDao.findByKey(serviceName, abstractHash);
        if (existing == null) throw new IllegalArgumentException("该SQL未标记优化，无需撤销");
        LocalDateTime now = LocalDateTime.now();
        optimizeDao.stampLatestHistoryRevoked(serviceName, abstractHash, revokedBy, revokedByName, now);
        slowSqlDao.clearOptimizeByServiceAndHash(serviceName, abstractHash);
        optimizeDao.delete(serviceName, abstractHash);
        log.info("[slow-sql-optimize] 撤销优化：撤销人={}({}) 原打标人={} (svc={}, hash={})",
                revokedByName, revokedBy, existing.get("optimized_by"), serviceName, abstractHash);
    }

    private Set<String> earlierRoundsInEnvironment(String round) {
        String environment = environmentOf(round);
        Set<String> earlier = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String current : slowSqlDao.distinctRoundsSorted()) {
            if (current.equalsIgnoreCase(round)) return earlier;
            if (environment.equals(environmentOf(current))) earlier.add(current);
        }
        return Set.of();
    }

    private boolean advanceReappearance(Map<String, Object> record, Set<String> earlier,
                                        String round, LocalDateTime now) {
        String anchor = (String) record.get("optimized_round");
        if (anchor == null || !earlier.contains(anchor)) return false;
        String serviceName = (String) record.get("service_name");
        String hash = (String) record.get("abstract_hash");
        String previous = (String) record.get("reappeared_round");
        while (previous == null || earlier.contains(previous)) {
            if (optimizeDao.flagReappeared(serviceName, hash, anchor, previous, round, now) > 0) {
                optimizeDao.stampLatestHistoryReappeared(serviceName, hash, anchor, round);
                return DiiSlowSqlOptimizeDao.STATUS_OPTIMIZED.equals(record.get("status"));
            }
            record = optimizeDao.findByKey(serviceName, hash);
            if (record == null || !anchor.equals(record.get("optimized_round"))
                    || Objects.equals(previous, record.get("reappeared_round"))) return false;
            previous = (String) record.get("reappeared_round");
        }
        return false;
    }

    /**
     * 导入后钩子（步骤⑤）：本轮出现的键 ∩ 真身表 → 对同环境另一批次晚于锚点导入的
     * OPTIMIZED 记录翻 REGRESSED（记最新 reappeared_round），并把优化态重新盖到本轮新插入的行。
     * @param svcHashKeys 本轮出现的所有键（service + "\n" + abstract_hash），即导入聚合 Map 的 keySet
     * @param round       本轮轮次
     * @return 本轮新判「优化未生效」的条数（OPTIMIZED→REGRESSED 的迁移数）
     */
    public int inheritAndDetectReappearOnImport(Collection<String> svcHashKeys, String round) {
        if (svcHashKeys == null || svcHashKeys.isEmpty()) return 0;
        Set<String> batch = (svcHashKeys instanceof Set) ? (Set<String>) svcHashKeys : new HashSet<>(svcHashKeys);
        List<Map<String, Object>> records = optimizeDao.listAll();
        if (records.isEmpty()) return 0;
        Set<String> earlier = earlierRoundsInEnvironment(round);
        LocalDateTime now = LocalDateTime.now();
        int reappearedHit = 0;
        for (Map<String, Object> rec : records) {
            String svc = (String) rec.get("service_name");
            String hash = (String) rec.get("abstract_hash");
            if (!batch.contains(svc + "\n" + hash)) continue;   // 本轮未出现，不动
            if (advanceReappearance(rec, earlier, round, now)) reappearedHit++;
            slowSqlDao.inheritCurrentOptimization(svc, hash);
        }
        if (reappearedHit > 0) {
            log.info("[slow-sql-import] 轮次 {} 检测到 {} 条已优化SQL又出现（优化未生效）", round, reappearedHit);
        }
        return reappearedHit;
    }
}
