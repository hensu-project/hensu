package io.hensu.server.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.core.execution.result.ExecutionHistory;
import io.hensu.core.state.HensuSnapshot;
import io.hensu.core.tool.ToolCall;
import io.hensu.server.execution.Claim;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// The audit trail as a recovered run sees it: the replay reports its predecessor's calls
/// again, and each must still be recorded once and read back under its call id.
class JdbcToolAuditRepositoryTest extends JdbcRepositoryTestBase {

    private JdbcToolAuditRepository repository;

    @BeforeEach
    void setUp() throws SQLException {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM runtime.tool_audit WHERE tenant_id = ?")) {
            ps.setString(1, TENANT);
            ps.executeUpdate();
        }
        repository = new JdbcToolAuditRepository(dataSource, objectMapper);
    }

    @Test
    void aReplayedCallIsRecordedOnceAndReadBackUnderItsCallId() {
        ToolAuditEntry entry =
                new ToolAuditEntry(
                        "exec-1",
                        "process",
                        "writer",
                        "read_file",
                        "SUCCESS",
                        null,
                        12,
                        Instant.now().truncatedTo(ChronoUnit.MICROS),
                        List.of(),
                        Map.of("path", "/data.txt"),
                        "file contents",
                        "exec-1/0#1");

        repository.record(TENANT, entry);
        repository.record(TENANT, entry);

        assertThat(repository.findByExecution(TENANT, "exec-1")).containsExactly(entry);
    }

    @Test
    void aCallRecordsTheRelayItsIntentWasRoutedTo() throws SQLException {
        deleteExecutions(TENANT);
        deleteCatalogs(TENANT);
        JdbcWorkflowRepository workflows = new JdbcWorkflowRepository(dataSource);
        workflows.deleteAllForTenant(TENANT);
        workflows.save(TENANT, buildWorkflow("wf"));
        JdbcExecutionStore store =
                new JdbcExecutionStore(dataSource, objectMapper, "node-a", Duration.ofSeconds(30));
        Claim claim =
                store.start(
                        TENANT,
                        new HensuSnapshot(
                                "wf",
                                "exec-r",
                                "process",
                                new HashMap<>(),
                                Map.of(),
                                new ExecutionHistory(),
                                null,
                                Instant.now(),
                                "checkpoint",
                                0));
        publish(TENANT, "files", "f1", "read_file");
        new JdbcToolIntents(
                        dataSource,
                        objectMapper,
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(60),
                        Duration.ofMinutes(5),
                        LIVENESS)
                .submit(claim, new ToolCall("0#1", "read_file", Map.of()));

        repository.record(
                TENANT,
                new ToolAuditEntry(
                        "exec-r",
                        "process",
                        "writer",
                        "read_file",
                        "SUCCESS",
                        null,
                        3,
                        Instant.now(),
                        List.of(),
                        Map.of(),
                        "ok",
                        "exec-r/0#1"));

        try (Connection c = dataSource.getConnection();
                var rs =
                        c.createStatement()
                                .executeQuery(
                                        "SELECT relay FROM runtime.tool_audit"
                                                + " WHERE call_id = 'exec-r/0#1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("files");
        }
    }
}
