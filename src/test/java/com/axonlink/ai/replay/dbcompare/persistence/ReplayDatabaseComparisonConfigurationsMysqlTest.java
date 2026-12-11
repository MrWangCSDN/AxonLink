package com.axonlink.ai.replay.dbcompare.persistence;

import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareField;
import com.axonlink.ai.replay.dbcompare.dto.ReplayDbCompareRegistration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Verifies MySQL consistent reads and case-insensitive result-database collations in isolated loopback schemas. */
@EnabledIfEnvironmentVariable(named = "REPORT_MYSQL_REGRESSION", matches = "true")
class ReplayDatabaseComparisonConfigurationsMysqlTest {
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 11, 30, 18, 0);
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private ReplayDatabaseComparisonDao dao;
    private String database;

    @BeforeEach
    void setUp() {
        String address = System.getenv().getOrDefault("REPORT_MYSQL_ADDRESS", "127.0.0.1:3306");
        assertTrue(address.matches("(?:127\\.0\\.0\\.1|localhost):[0-9]+"));
        String user = System.getenv().getOrDefault("REPORT_MYSQL_USER", "root");
        String password = System.getenv().getOrDefault("REPORT_MYSQL_PASSWORD", "");
        database = "codex_test_sql_targets_" + UUID.randomUUID().toString().replace("-", "");
        String options = "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8";
        admin = new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://" + address + "/" + options, user, password));
        admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        var source = new DriverManagerDataSource("jdbc:mysql://" + address + "/" + database + options, user, password);
        jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(
                new ClassPathResource("db/daoindex/V62__dii_replay_database_comparison_fields.sql"),
                new ClassPathResource("db/daoindex/V63__dii_replay_database_comparison_versions.sql"),
                new ClassPathResource("db/daoindex/V66__replay_db_compare_person_username_snapshots.sql"),
                new ClassPathResource("db/daoindex/V70__replay_db_compare_scope.sql"),
                new ClassPathResource("db/daoindex/V71__replay_db_compare_ordering_primary_key_snapshot.sql"),
                new ClassPathResource("db/daoindex/V74__replay_db_compare_partition_num.sql"),
                new ClassPathResource("db/daoindex/V75__replay_db_compare_sample_limit.sql"),
                new ClassPathResource("db/daoindex/V81__replay_db_compare_comparison_key.sql"),
                new ClassPathResource("db/daoindex/V91__replay_db_compare_custom_sql.sql"),
                new ClassPathResource("db/daoindex/V96__replay_db_compare_max_partition_num.sql"),
                new ClassPathResource("db/daoindex/V99__replay_db_compare_configuration_identity.sql"),
                new ClassPathResource("db/daoindex/V106__replay_db_compare_bd_tss_overrides.sql"))
                .execute(source);
        dao = new ReplayDatabaseComparisonDao(jdbc);
    }

    @AfterEach
    void tearDown() {
        if (admin != null && database != null) admin.execute("DROP DATABASE IF EXISTS " + database);
    }

    @Test
    void sourceNamesRemainExactUnderCaseInsensitiveCollation() {
        long lower = insert("acct_master");
        long historical = insert("historical_account");
        jdbc.update("UPDATE dii_replay_db_compare_registration SET source_table_name='Acct_Master' WHERE id=?", historical);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_db_compare_registration WHERE source_table_name='acct_master'", Integer.class));

        var configurations = dao.findActiveBySchemaAndSourceWithFields("base", "acct_master");

        assertEquals(List.of(lower), configurations.stream().map(ReplayDbCompareRegistration::id).toList());
    }

    @Test
    void concurrentUpdatesCannotMixRegistrationAndFieldVersions() throws Exception {
        long id = insert("acct_master");
        var headerRead = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        var writer = executor.submit(() -> {
            assertTrue(headerRead.await(10, TimeUnit.SECONDS));
            new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())).executeWithoutResult(status -> {
                jdbc.update("UPDATE dii_replay_db_compare_registration SET version=1,compare_limit=99 WHERE id=?", id);
                dao.replaceFields(id, List.of(new ReplayDbCompareField("customer_no", "新字段", 2, 1)), CREATED.plusDays(1));
            });
            return null;
        });
        var concurrentDao = new ReplayDatabaseComparisonDao(jdbc) {
            @Override
            public Map<Long, List<ReplayDbCompareField>> findFieldsByRegistrationIds(Collection<Long> ids) {
                headerRead.countDown();
                try {
                    writer.get(10, TimeUnit.SECONDS);
                } catch (Exception exception) {
                    throw new AssertionError("Concurrent update did not commit between the two reads", exception);
                }
                return super.findFieldsByRegistrationIds(ids);
            }
        };

        try {
            var snapshot = concurrentDao.findActiveBySchemaAndSourceWithFields("base", "acct_master").get(0);

            assertEquals(0, snapshot.version());
            assertNull(snapshot.compareLimit());
            assertEquals(List.of("acct_no"), snapshot.fields().stream().map(ReplayDbCompareField::columnName).toList());
            var current = dao.findByIdIncludingDeleted(id);
            assertEquals(1, current.version());
            assertEquals(99L, current.compareLimit());
            assertEquals(List.of("customer_no"), current.fields().stream().map(ReplayDbCompareField::columnName).toList());
        } finally {
            executor.shutdownNow();
        }
    }

    private long insert(String code) {
        return dao.insertRegistration(new ReplayDbCompareRegistration(null, "base", code, "账户", "存款组",
                "001", "张三", "101", "负责人", LocalDate.of(2026, 11, 30), false, null, null, null,
                0, "001", "张三", CREATED, "001", "张三", CREATED,
                List.of(new ReplayDbCompareField("acct_no", "旧字段", 1, 1))));
    }
}
