package io.hensu.server.multinode;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/// The checker's verdicts on histories with a known violation. A checker that never flags
/// would pass every fault-injection run, so each safety check is shown one effect it must
/// catch beside one it must let through.
class CheckerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /// Execution `x`: n1 claims epoch 1 at 1 s; the claim lapses and n2 claims epoch 2 at 8 s.
    private static final List<Map<String, Object>> CLAIMS =
            List.of(
                    audit(1_000, "INSERT", "x", null, row(1, "n1")),
                    audit(8_000, "UPDATE", "x", row(1, "n1"), row(2, "n2")));

    @Test
    void s3_flagsAnEffectOfAnIntentWrittenUnderASupersededEpoch() {
        Checker.Report report =
                check(
                        List.of(executed("x/0#1", "a"), executed("x/0#2", "b")),
                        // The old run wrote 0#1 after epoch 2 was claimed; 0#2 is the new run's.
                        List.of(intent("0#1", 1, 9_000), intent("0#2", 2, 9_000)));

        assertThat(report.findings().get("S3"))
                .singleElement()
                .satisfies(finding -> assertThat(finding.detail()).contains("x/0#1"));
        assertThat(report.safetyViolations()).isOne();
    }

    @Test
    void s3a_flagsALogicalCallTheRelayExecutedTwice() {
        Checker.Report report =
                check(
                        List.of(
                                executed("x/0#1", "a"),
                                executed("x/0#1", "a"),
                                executed("x/1#1", "b")),
                        List.of(intent("0#1", 1, 2_000), intent("1#1", 1, 3_000)));

        assertThat(report.findings().get("S3a"))
                .singleElement()
                .satisfies(finding -> assertThat(finding.detail()).startsWith("a executed 2"));
        assertThat(report.safetyViolations()).isOne();
    }

    @Test
    void s5_flagsATakeoverWithinALeaseOfTheHoldersLastRenewal() {
        long lease = FaultTestConfig.CLAIM_TTL.toMillis();
        long renewed = 1_000 + lease;
        JsonNode renewedX = row("RUNNING", 1, "n1", "renewed");
        JsonNode renewedY = row("RUNNING", 1, "n1", "renewed");
        List<Map<String, Object>> audit =
                List.of(
                        // x: n2 takes a live claim a lease and a half after it was taken but
                        // half a lease after its renewal, so only an age measured from the
                        // renewal flags it.
                        audit(1_000, "INSERT", "x", null, row(1, "n1")),
                        audit(renewed, "UPDATE", "x", row(1, "n1"), renewedX),
                        audit(renewed + lease / 2, "UPDATE", "x", renewedX, row(2, "n2")),
                        // y: n1 released the claim, so n2 may pick it up at once.
                        audit(1_000, "INSERT", "y", null, row(1, "n1")),
                        audit(renewed, "UPDATE", "y", row(1, "n1"), renewedY),
                        audit(
                                renewed + 1_000,
                                "UPDATE",
                                "y",
                                renewedY,
                                row("RUNNABLE", 1, null, null)),
                        audit(
                                renewed + 2_000,
                                "UPDATE",
                                "y",
                                row("RUNNABLE", 1, null, null),
                                row(2, "n2")));

        Checker.Report report = check(audit, List.of(), List.of());

        assertThat(report.findings().get("S5"))
                .singleElement()
                .satisfies(
                        finding -> {
                            assertThat(finding.execution()).isEqualTo("x");
                            assertThat(finding.detail()).contains(lease / 2 + " ms earlier");
                        });
        assertThat(report.safetyViolations()).isOne();
    }

    private static Checker.Report check(
            List<History.Event> executed, List<Map<String, Object>> intents) {
        return check(CLAIMS, executed, intents);
    }

    private static Checker.Report check(
            List<Map<String, Object>> audit,
            List<History.Event> executed,
            List<Map<String, Object>> intents) {
        return new Checker(new Checker.Observed(executed, audit, List.of(), List.of(), intents))
                .check();
    }

    @Test
    void s9_flagsACallExecutedByARelayItWasNotRoutedTo() {
        Checker.Report report =
                check(
                        List.of(executed("x/0#1", "a", "alt"), executed("x/0#2", "b", "default")),
                        List.of(intent("0#1", 1, 2_000), intent("0#2", 1, 3_000)));

        assertThat(report.findings().get("S9"))
                .singleElement()
                .satisfies(finding -> assertThat(finding.detail()).startsWith("relay alt"));
        assertThat(report.safetyViolations()).isOne();
    }

    @Test
    void l4_countsTheTimeoutOfACallAKilledReplicaHeldAndReportsAnyOther() {
        List<History.Event> events =
                List.of(
                        // r1 held 0#1 when it was killed – its acknowledgement was answered
                        // only after the kill; r2, alive, let 1#1 time out; r1 had completed
                        // 2#1 before it died.
                        relayEvent(6_200, "acked", "t-0", "x/0#1", 204, "r1#1"),
                        relayEvent(5_000, "acked", "t-1", "x/1#1", 204, "r2#1"),
                        relayEvent(5_000, "acked", "t-2", "x/2#1", 204, "r1#1"),
                        relayEvent(5_500, "answered", "t-2", "x/2#1", 204, "complete"),
                        new History.Event(
                                6_000,
                                "fault",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                0,
                                "kill-relay r1#1"));
        List<Map<String, Object>> toolAudit = List.of(toolOutcome(), toolOutcome());

        Map<String, Object> lostCall = intent("0#1", 1, 4_000);
        lostCall.put("outcome_status", "TIMEOUT");
        Map<String, Object> timedOut = intent("1#1", 1, 4_000);
        timedOut.put("outcome_status", "TIMEOUT");

        Checker.Report report =
                new Checker(
                                new Checker.Observed(
                                        events,
                                        CLAIMS,
                                        List.of(),
                                        toolAudit,
                                        List.of(lostCall, timedOut)))
                        .check();

        assertThat(report.findings().get("L4")).hasSize(1);
        assertThat(report.metrics()).containsEntry("callsLostToRelayKills", 1);
        // The one it reports explains itself: who held it, and no kill among them.
        assertThat((List<?>) report.metrics().get("unexcusedTimeouts"))
                .singleElement()
                .asString()
                .contains("key=x/1#1", "killedHolders={}", "acked 204 @n1 r2#1");
    }

    @Test
    void l4_reportsTheTimeoutOfACallAStoppedReplicaHeldAndNamesTheStop() {
        // A SIGTERM is a rolling update: the replica must finish what it acknowledged
        // before it exits, so a call it left to time out is a defect, not an excuse.
        List<History.Event> events =
                List.of(
                        relayEvent(5_000, "acked", "t-0", "x/0#1", 204, "r1#1"),
                        new History.Event(
                                6_000,
                                "fault",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                0,
                                "stop-relay r1#1"));
        Map<String, Object> abandoned = intent("0#1", 1, 4_000);
        abandoned.put("outcome_status", "TIMEOUT");

        Checker.Report report =
                new Checker(
                                new Checker.Observed(
                                        events,
                                        CLAIMS,
                                        List.of(),
                                        List.of(toolOutcome()),
                                        List.of(abandoned)))
                        .check();

        assertThat(report.findings().get("L4")).hasSize(1);
        assertThat(report.metrics())
                .containsEntry("callsLostToRelayKills", 0)
                .containsEntry("relayStops", 1);
        assertThat((List<?>) report.metrics().get("unexcusedTimeouts"))
                .singleElement()
                .asString()
                .contains("key=x/0#1", "stoppedHolders={r1#1=6000}");
    }

    @Test
    void s3a_flagsALateAcknowledgementThatStartedTheCallButNotOneThatRepeatedAnEarlierStart() {
        List<History.Event> events =
                List.of(
                        // t-0: the held acknowledgement is the one that started the call.
                        relayEvent(1_000, "late-ack", "t-0", "x/0#1", 0, null),
                        lateAnswer(4_500, "t-0", "x/0#1", 204),
                        // t-1: started at once, its answer lost; the relay's retry was held
                        // and answered 204 again for the same token.
                        relayEvent(1_000, "acked", "t-1", "x/1#1", 204, "r1#1"),
                        relayEvent(1_100, "late-ack", "t-1", "x/1#1", 0, null),
                        lateAnswer(4_600, "t-1", "x/1#1", 204),
                        // t-2: refused, as it must be.
                        relayEvent(1_000, "late-ack", "t-2", "x/2#1", 0, null),
                        lateAnswer(4_500, "t-2", "x/2#1", 409));

        Checker.Report report = check(CLAIMS, events, List.of());

        assertThat(report.findings().get("S3a"))
                .singleElement()
                .satisfies(finding -> assertThat(finding.detail()).contains("x/0#1"));
        assertThat(report.metrics())
                .containsEntry("lateAcksRefused", 1L)
                .containsEntry("lateAcksOfStartedCalls", 1L);
    }

    private static History.Event lateAnswer(long at, String token, String key, int status) {
        return new History.Event(
                at, "acked", "t1", "n1", "x", token, key, Checker.LATE, null, status, "r1#1");
    }

    private static History.Event relayEvent(
            long at, String kind, String token, String key, int status, String detail) {
        return new History.Event(at, kind, "t1", "n1", "x", token, key, null, null, status, detail);
    }

    private static Map<String, Object> toolOutcome() {
        Map<String, Object> row = new HashMap<>();
        row.put("tenant_id", "t1");
        row.put("execution_id", "x");
        row.put("node_id", "n1");
        row.put("tool_name", "record");
        row.put("status", "TIMEOUT");
        row.put("output", "{}");
        return row;
    }

    /// The default relay running the call `key` that workflow node `node` of execution `x`
    /// issued.
    private static History.Event executed(String key, String node) {
        return executed(key, node, "default");
    }

    private static History.Event executed(String key, String node, String relay) {
        return new History.Event(
                10_000,
                "executed",
                "t1",
                "n2",
                "x",
                "token-" + key,
                key,
                "record",
                Map.of("execution", "x", "node", node),
                0,
                relay);
    }

    private static Map<String, Object> intent(String callKey, long epoch, long createdAt) {
        Map<String, Object> intent = new HashMap<>();
        intent.put("tenant_id", "t1");
        intent.put("execution_id", "x");
        intent.put("call_key", callKey);
        intent.put("created_epoch", epoch);
        intent.put("created_at", createdAt);
        intent.put("relay", "default");
        return intent;
    }

    private static Map<String, Object> audit(
            long at, String op, String execution, JsonNode before, JsonNode after) {
        Map<String, Object> row = new HashMap<>();
        row.put("at", at);
        row.put("op", op);
        row.put("tenant_id", "t1");
        row.put("execution_id", execution);
        row.put("old_row", before);
        row.put("new_row", after);
        return row;
    }

    private static JsonNode row(long epoch, String owner) {
        return row("RUNNING", epoch, owner, "epoch-" + epoch);
    }

    private static JsonNode row(String runState, long epoch, String owner, String expiresAt) {
        Map<String, Object> row = new HashMap<>();
        row.put("run_state", runState);
        row.put("claim_epoch", epoch);
        row.put("claim_owner", owner);
        row.put("claim_expires_at", expiresAt);
        return JSON.valueToTree(row);
    }
}
