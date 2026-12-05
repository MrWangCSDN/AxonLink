package com.axonlink.ai.replay.persistence;

import com.axonlink.ai.replay.ReplayIssueTestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReplayIssueDomainTransferCycleMigrationTest {
    @Test
    void oldTransfersRemainInTheOriginalCycleUntilThisIssueActuallyStartsANewOne() {
        var jdbc = ReplayIssueTestFixtures.newJdbc();
        jdbc.execute("CREATE TABLE dii_replay_issue_domain_transfer ("
                + "id BIGINT AUTO_INCREMENT PRIMARY KEY, replay_issue_id BIGINT NOT NULL, operator_username VARCHAR(128))");
        jdbc.update("INSERT INTO dii_replay_issue_domain_transfer (replay_issue_id,operator_username) "
                + "VALUES (1,'SYSTEM'),(2,'editor-a'),(1,'editor-b')");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/daoindex/V104__replay_issue_domain_transfer_cycle.sql")).execute(jdbc.getDataSource());
        var dao = new ReplayIssueDao(jdbc);
        assertEquals(List.of(0, 0, 0), jdbc.queryForList(
                "SELECT starts_new_cycle FROM dii_replay_issue_domain_transfer ORDER BY id", Integer.class));
        assertEquals(2, dao.countIssueDomainTransfers(1));

        jdbc.update("INSERT INTO dii_replay_issue_domain_transfer (replay_issue_id,starts_new_cycle) "
                + "VALUES (1,1),(2,0),(1,0),(2,0),(2,1)");
        assertEquals(2, dao.countIssueDomainTransfers(1));
        assertEquals(1, dao.countIssueDomainTransfers(2));
        assertEquals(8, jdbc.queryForObject("SELECT COUNT(*) FROM dii_replay_issue_domain_transfer", Integer.class));
    }
}
