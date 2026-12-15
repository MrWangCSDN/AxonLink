package com.axonlink.ai.daoindex.sqlinspect.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("DiiSlowSqlOptimizeDao —— 真身表 CRUD + 未生效标记 + 工号/姓名/优化内容")
class DiiSlowSqlOptimizeDaoTest {

    private JdbcTemplate jdbc;
    private DiiSlowSqlOptimizeDao dao;

    @BeforeEach
    void setUp() {
        DataSource ds = new EmbeddedDatabaseBuilder()
                .setType(EmbeddedDatabaseType.H2)
                .setName("opt_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1")
                .build();
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE dii_slow_sql_optimization ("
                + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + "service_name VARCHAR(128) NOT NULL,"
                + "abstract_hash CHAR(64) NOT NULL,"
                + "status VARCHAR(20) NOT NULL,"
                + "optimized_round VARCHAR(20) NOT NULL,"
                + "reappeared_round VARCHAR(20),"
                + "optimized_by VARCHAR(100),"
                + "optimized_by_name VARCHAR(64),"
                + "optimize_note VARCHAR(200),"
                + "optimized_at DATETIME NOT NULL,"
                + "updated_at DATETIME NOT NULL,"
                + "CONSTRAINT uk_svc_hash UNIQUE (service_name, abstract_hash))");
        dao = new DiiSlowSqlOptimizeDao(jdbc);
    }

    @Test @DisplayName("upsert 首次插入 OPTIMIZED，记工号/姓名/优化内容")
    void upsertInsertsOptimized() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "给 nxt_bal 加联合索引", LocalDateTime.now());
        Map<String, Object> rec = dao.findByKey("svcA", "h1");
        assertNotNull(rec);
        assertEquals("OPTIMIZED", rec.get("status"));
        assertEquals("20260601-1", rec.get("optimized_round"));
        assertNull(rec.get("reappeared_round"));
        assertEquals("1001", rec.get("optimized_by"));
        assertEquals("张三", rec.get("optimized_by_name"));
        assertEquals("给 nxt_bal 加联合索引", rec.get("optimize_note"));
    }

    @Test @DisplayName("upsert 重复键：刷新 R0/工号/姓名/内容 并清 reappeared，仍只有一行")
    void upsertOnDuplicateRefreshes() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        dao.flagReappeared("svcA", "h1", "20260601-1", null, "20260701-1", LocalDateTime.now());
        dao.upsertOptimized("svcA", "h1", "20260701-1", "1002", "李四", "改写 SQL 去掉全表扫描", LocalDateTime.now());
        Map<String, Object> rec = dao.findByKey("svcA", "h1");
        assertEquals("OPTIMIZED", rec.get("status"));
        assertEquals("20260701-1", rec.get("optimized_round"));
        assertNull(rec.get("reappeared_round"));
        assertEquals("李四", rec.get("optimized_by_name"));
        assertEquals("改写 SQL 去掉全表扫描", rec.get("optimize_note"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM dii_slow_sql_optimization", Integer.class));
    }

    @Test @DisplayName("flagReappeared：按预期值更新，过期的复现结果不能覆盖新记录")
    void flagReappearedChecksPreviousValue() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        assertEquals(1, dao.flagReappeared("svcA", "h1", "20260601-1", null, "20260701-1", LocalDateTime.now()));
        Map<String, Object> rec = dao.findByKey("svcA", "h1");
        assertEquals("REGRESSED", rec.get("status"));
        assertEquals("20260701-1", rec.get("reappeared_round"));
        assertEquals(1, dao.flagReappeared("svcA", "h1", "20260601-1", "20260701-1", "20260501-1", LocalDateTime.now()));
        assertEquals(0, dao.flagReappeared("svcA", "h1", "20260601-1", "20260701-1", "20260801-1", LocalDateTime.now()));
        assertEquals("20260501-1", dao.findByKey("svcA", "h1").get("reappeared_round"));
    }

    @Test @DisplayName("flagReappeared：同轮或锚点变化不更新")
    void flagReappearedGuardsByRound() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        assertEquals(0, dao.flagReappeared("svcA", "h1", "20260601-1", null, "20260601-1", LocalDateTime.now()));
        assertEquals(0, dao.flagReappeared("svcA", "h1", "20260501-1", null, "20260701-1", LocalDateTime.now()));
        assertEquals("OPTIMIZED", dao.findByKey("svcA", "h1").get("status"));
    }

    @Test @DisplayName("delete 物删")
    void deleteRemoves() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        assertEquals(1, dao.delete("svcA", "h1"));
        assertNull(dao.findByKey("svcA", "h1"));
    }

    @Test @DisplayName("listAll 返回全部记录")
    void listAllReturnsAll() {
        dao.upsertOptimized("svcA", "h1", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        dao.upsertOptimized("svcB", "h2", "20260601-1", "1001", "张三", "加索引", LocalDateTime.now());
        List<Map<String, Object>> all = dao.listAll();
        assertEquals(2, all.size());
    }

    @Test @DisplayName("findByKey 不存在返回 null")
    void findByKeyMissingReturnsNull() {
        assertNull(dao.findByKey("nope", "hX"));
    }
}
