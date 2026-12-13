package io.hensu.server.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import io.hensu.core.execution.ReplayDivergenceException;
import io.hensu.core.execution.RunPreemptedException;
import io.hensu.core.execution.result.ExecutionHistory;
import io.hensu.core.state.HensuSnapshot;
import io.hensu.core.tool.ToolCall;
import io.hensu.server.execution.Claim;
import io.hensu.server.mcp.ToolIntents.Ack;
import io.hensu.server.mcp.ToolIntents.Completion;
import io.hensu.server.mcp.ToolIntents.Intent;
import io.hensu.server.mcp.ToolIntents.Offer;
import io.hensu.server.mcp.ToolIntents.Settlement;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// Tool intents at the level where delivery is decided. The headline properties are S3a –
/// an intent is offered as often as it takes, but exactly one acknowledgement succeeds,
/// so a relay that acknowledges before executing runs it at most once – and S9: an intent
/// is offered to, acknowledged by and completed by only the relay that owns its tool.
class JdbcToolIntentsTest extends JdbcRepositoryTestBase {

    private static final String RELAY = "default";
    private static final String V1 = "v1";
    private static final Settlement OK =
            new Settlement(Settlement.Status.SUCCESS, "{\"result\":{\"content\":[]}}");

    private JdbcExecutionStore store;
    private JdbcToolIntents intents;
    private Claim claim;

    @BeforeEach
    void setUp() {
        deleteExecutions(TENANT);
        deleteExecutions(OTHER_TENANT);
        deleteCatalogs(TENANT);
        deleteCatalogs(OTHER_TENANT);
        JdbcWorkflowRepository workflows = new JdbcWorkflowRepository(dataSource);
        workflows.deleteAllForTenant(TENANT);
        workflows.save(TENANT, buildWorkflow("wf"));
        store = new JdbcExecutionStore(dataSource, objectMapper, "node-a", Duration.ofSeconds(30));
        intents =
                new JdbcToolIntents(
                        dataSource,
                        objectMapper,
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(60),
                        Duration.ofMinutes(5),
                        LIVENESS);
        claim = start("x");
        publish(TENANT, RELAY, V1, "record");
    }

    @Test
    void s3_aSupersededClaimCannotAddACall() {
        sql("UPDATE runtime.execution_states SET claim_expires_at = now() - interval '1 second'");
        store.pickUp(10);

        assertThatThrownBy(() -> intents.submit(claim, call(1)))
                .isInstanceOf(RunPreemptedException.class);
        assertThat(intents.offer(TENANT, RELAY, V1, 10)).isEmpty();
    }

    @Test
    void s7_aReplayFindsTheOriginalIntentAndADifferentCallUnderItsKeyIsADivergence() {
        Intent original = intents.submit(claim, call(1));

        assertThat(intents.submit(claim, call(1))).isEqualTo(original);
        assertThatThrownBy(() -> intents.submit(claim, call(2)))
                .isInstanceOf(ReplayDivergenceException.class);
        assertThat(intents.offer(TENANT, RELAY, V1, 10)).hasSize(1);
    }

    @Test
    void callsOfTwoExecutionsAtTheSamePositionReachTheRelayUnderDistinctKeys() {
        Claim other = start("y");
        intents.submit(claim, call(1));
        intents.submit(other, call(1));

        // A relay de-duplicates on the key, so it must name the execution as well as the
        // position: both executions are at step 0, and both calls must run.
        assertThat(intents.offer(TENANT, RELAY, V1, 10))
                .extracting(Offer::key)
                .containsExactlyInAnyOrder("x/0#1", "y/0#1");
    }

    @Test
    void s3a_exactlyOneAcknowledgementSucceedsHoweverOftenTheIntentIsOffered() {
        intents.submit(claim, call(1));
        Offer first = intents.offer(TENANT, RELAY, V1, 10).getFirst();

        // The poll response carrying the first offer is lost; the offer expires and the
        // intent is offered again under a new token.
        sql("UPDATE runtime.tool_intents SET offer_expires_at = now() - interval '1 second'");
        intents.expireDeadlines();
        Offer second = intents.offer(TENANT, RELAY, V1, 10).getFirst();
        assertThat(second.token()).isNotEqualTo(first.token());

        assertThat(intents.ack(TENANT, RELAY, first.token())).isInstanceOf(Ack.NotOffered.class);
        assertThat(intents.ack(TENANT, RELAY, second.token())).isInstanceOf(Ack.Started.class);
        // A retry of the same acknowledgement – its reply was lost – is told to go ahead.
        assertThat(intents.ack(TENANT, RELAY, second.token())).isInstanceOf(Ack.Started.class);
        // A started intent is never offered again.
        sql("UPDATE runtime.tool_intents SET offer_expires_at = now() - interval '1 second'");
        intents.expireDeadlines();
        assertThat(intents.offer(TENANT, RELAY, V1, 10)).isEmpty();
    }

    @Test
    void anAcknowledgementCarriesTheTimeLeftToTheStoredDeadlineOnEveryRetry() {
        intents.submit(claim, call(1));
        Offer offer = intents.offer(TENANT, RELAY, V1, 10).getFirst();

        long first = budget(intents.ack(TENANT, RELAY, offer.token()));
        assertThat(first).isBetween(55_000L, 60_000L);

        // A retry does not move the deadline: the relay is told what is left of it.
        sql("UPDATE runtime.tool_intents SET deadline_at = now() + interval '5 seconds'");
        long retried = budget(intents.ack(TENANT, RELAY, offer.token()));
        assertThat(retried).isBetween(1_000L, 5_000L);
    }

    @Test
    void s6_theFirstOutcomeWinsAndOnlyTheOwningTenantCanSupplyIt() {
        Intent intent = intents.submit(claim, call(1));
        Offer offer = intents.offer(TENANT, RELAY, V1, 10).getFirst();
        intents.ack(TENANT, RELAY, offer.token());

        assertThat(intents.complete(OTHER_TENANT, RELAY, offer.token(), OK))
                .isEqualTo(Completion.UNKNOWN);
        assertThat(intents.complete(TENANT, RELAY, offer.token(), OK))
                .isEqualTo(Completion.SETTLED);
        assertThat(
                        intents.complete(
                                TENANT,
                                RELAY,
                                offer.token(),
                                new Settlement(Settlement.Status.FAILURE, "{}")))
                .isEqualTo(Completion.ALREADY_SETTLED);
        Settlement recorded = intents.settlement(intent).orElseThrow();
        assertThat(recorded.status()).isEqualTo(Settlement.Status.SUCCESS);
        assertThat(json(recorded.outcome())).isEqualTo(json(OK.outcome()));
    }

    @Test
    void anotherTenantSeesAndAcknowledgesNothing() {
        intents.submit(claim, call(1));

        assertThat(intents.offer(OTHER_TENANT, RELAY, V1, 10)).isEmpty();
        Offer offer = intents.offer(TENANT, RELAY, V1, 10).getFirst();
        assertThat(intents.ack(OTHER_TENANT, RELAY, offer.token()))
                .isInstanceOf(Ack.NotOffered.class);
    }

    @Test
    void s9_eachRelayIsOfferedAcknowledgesAndCompletesOnlyTheCallsToItsOwnTools() {
        // The same version name under two relays: only the relay itself tells them apart.
        publish(TENANT, "alpha", "a1", "alpha_tool");
        publish(TENANT, "beta", "a1", "beta_tool");
        Intent toAlpha = intents.submit(claim, new ToolCall("0#1", "alpha_tool", Map.of()));
        Intent toBeta = intents.submit(claim, new ToolCall("0#2", "beta_tool", Map.of()));

        // Polls of the two relays interleave, each taking one offer at a time.
        Offer beta = intents.offer(TENANT, "beta", "a1", 1).getFirst();
        assertThat(intents.offer(TENANT, "beta", "a1", 1)).isEmpty();
        Offer alpha = intents.offer(TENANT, "alpha", "a1", 1).getFirst();
        assertThat(intents.offer(TENANT, "alpha", "a1", 1)).isEmpty();
        assertThat(alpha.toolName()).isEqualTo("alpha_tool");
        assertThat(beta.toolName()).isEqualTo("beta_tool");

        // An offer reaching the wrong relay – a relay bug – is refused, not executed.
        assertThat(intents.ack(TENANT, "beta", alpha.token())).isInstanceOf(Ack.NotOffered.class);
        assertThat(intents.ack(TENANT, "alpha", alpha.token())).isInstanceOf(Ack.Started.class);
        assertThat(intents.complete(TENANT, "beta", alpha.token(), OK))
                .isEqualTo(Completion.UNKNOWN);
        assertThat(intents.complete(TENANT, "alpha", alpha.token(), OK))
                .isEqualTo(Completion.SETTLED);
        assertThat(intents.settlement(toAlpha)).isPresent();
        assertThat(intents.settlement(toBeta)).isEmpty();
    }

    @Test
    void aPollIsOfferedOnlyTheToolsOfTheVersionItNames() {
        // A rolling update: replicas on v1 and v2 of one relay poll side by side.
        publish(TENANT, RELAY, "old", "record", "retired");
        publish(TENANT, RELAY, "new", "record", "added");
        intents.submit(claim, new ToolCall("0#1", "retired", Map.of()));
        intents.submit(claim, new ToolCall("0#2", "added", Map.of()));
        intents.submit(claim, new ToolCall("0#3", "record", Map.of()));

        assertThat(intents.offer(TENANT, RELAY, "old", 10))
                .extracting(Offer::toolName)
                .containsExactly("retired", "record");
        assertThat(intents.offer(TENANT, RELAY, "new", 10))
                .extracting(Offer::toolName)
                .containsExactly("added");
    }

    @Test
    void aCallToAToolNoLiveCatalogPublishesSettlesUnavailableAtOnce() {
        Intent unknown = intents.submit(claim, new ToolCall("0#9", "nobody_has_it", Map.of()));
        // The relay stopped polling longer ago than the window.
        sql("UPDATE runtime.mcp_catalogs SET last_polled_at = now() - interval '3 minutes'");
        Intent expired = intents.submit(claim, call(1));

        for (Intent intent : List.of(unknown, expired)) {
            Settlement settlement = intents.settlement(intent).orElseThrow();
            assertThat(settlement.status()).isEqualTo(Settlement.Status.UNAVAILABLE);
            assertThat(json(settlement.outcome()).path("error").path("message").asText())
                    .contains("No connected relay publishes");
        }
        assertThat(intents.offer(TENANT, RELAY, V1, 10)).isEmpty();
        assertThat(intentRelays()).containsOnlyNulls();
    }

    @Test
    void aHeldCallIsUnwantedOnceItsExecutionPausesAndWantedWhileItRecovers() {
        intents.submit(claim, call(1));
        String token = startedToken();
        Set<String> held = Set.of(token);

        assertThat(intents.unwanted(TENANT, RELAY, held)).isEmpty();
        // Released for recovery: the recovered run reuses the call's outcome.
        store.release(claim);
        assertThat(intents.unwanted(TENANT, RELAY, held)).isEmpty();
        Claim recovered = store.pickUp(10).getFirst();
        store.pause(recovered, snapshot("x", "paused"));

        assertThat(intents.unwanted(TENANT, RELAY, held)).containsExactly(token);
        // Nothing was written: the answer repeats on every poll that lists the token.
        assertThat(intents.unwanted(TENANT, RELAY, held)).containsExactly(token);
    }

    @Test
    void aHeldCallIsUnwantedOnceItsExecutionFinishesOrTheCallTimesOut() {
        Claim other = start("y");
        intents.submit(claim, call(1));
        String finishing = startedToken();
        intents.submit(other, call(1));
        String timingOut = intents.offer(TENANT, RELAY, V1, 1).getFirst().token();
        intents.ack(TENANT, RELAY, timingOut);

        store.finish(claim, snapshot("x", "completed"));
        sql(
                "UPDATE runtime.tool_intents SET deadline_at = now() - interval '1 second'"
                        + " WHERE execution_id = 'y'");
        intents.expireDeadlines();

        assertThat(intents.unwanted(TENANT, RELAY, Set.of(finishing, timingOut)))
                .containsExactlyInAnyOrder(finishing, timingOut);
    }

    @Test
    void aTokenNoIntentOfTheCallersRelayCarriesIsAnsweredAsUnknown() {
        publish(TENANT, "alpha", "a1", "alpha_tool");
        intents.submit(claim, new ToolCall("0#1", "alpha_tool", Map.of()));
        String alphas = intents.offer(TENANT, "alpha", "a1", 1).getFirst().token();
        intents.ack(TENANT, "alpha", alphas);
        String neverIssued = "00000000-0000-0000-0000-000000000000";

        // Another relay or tenant listing the token learns nothing about it: the answer is
        // the one for a token never issued, and the owner still runs the call.
        assertThat(intents.unwanted(TENANT, RELAY, Set.of(alphas, neverIssued)))
                .containsExactlyInAnyOrder(alphas, neverIssued);
        assertThat(intents.unwanted(OTHER_TENANT, "alpha", Set.of(alphas))).containsExactly(alphas);
        assertThat(intents.unwanted(TENANT, "alpha", Set.of(alphas))).isEmpty();
    }

    @Test
    void anAcknowledgedCallPastItsDeadlineSettlesAsOutcomeUnknown() {
        Intent intent = intents.submit(claim, call(1));
        String token = startedToken();

        sql("UPDATE runtime.tool_intents SET deadline_at = now() - interval '1 second'");
        intents.expireDeadlines();

        assertThat(intents.settlement(intent))
                .get()
                .extracting(Settlement::status)
                .isEqualTo(Settlement.Status.TIMEOUT);
        // The relay's late answer is not recorded over the timeout.
        assertThat(intents.complete(TENANT, RELAY, token, OK))
                .isEqualTo(Completion.ALREADY_SETTLED);
    }

    @Test
    void anIntentNoRelayTookSettlesAsUnavailable() {
        Intent intent = intents.submit(claim, call(1));

        sql("UPDATE runtime.tool_intents SET dispatch_deadline_at = now() - interval '1 second'");
        intents.expireDeadlines();

        assertThat(intents.settlement(intent))
                .get()
                .extracting(Settlement::status)
                .isEqualTo(Settlement.Status.UNAVAILABLE);
        assertThat(intents.offer(TENANT, RELAY, V1, 10)).isEmpty();
    }

    @Test
    void settlingClearsTheArgumentsButKeepsTheirDigest() {
        Intent intent = intents.submit(claim, call(1));
        Offer offer = intents.offer(TENANT, RELAY, V1, 10).getFirst();
        assertThat(offer.arguments()).containsEntry("n", 1);
        intents.ack(TENANT, RELAY, offer.token());
        intents.complete(TENANT, RELAY, offer.token(), OK);

        assertThat(queryString()).isNull();
        // The digest outlives the arguments, so a divergent replay is still caught.
        assertThatThrownBy(() -> intents.submit(claim, call(2)))
                .isInstanceOf(ReplayDivergenceException.class);
        assertThat(intents.submit(claim, call(1))).isEqualTo(intent);
    }

    private String startedToken() {
        String token = intents.offer(TENANT, RELAY, V1, 1).getFirst().token();
        assertThat(intents.ack(TENANT, RELAY, token)).isInstanceOf(Ack.Started.class);
        return token;
    }

    private Claim start(String executionId) {
        return store.start(TENANT, snapshot(executionId, "checkpoint"));
    }

    private static HensuSnapshot snapshot(String executionId, String reason) {
        return new HensuSnapshot(
                "wf",
                executionId,
                "process",
                new HashMap<>(),
                Map.of(),
                new ExecutionHistory(),
                null,
                Instant.now(),
                reason,
                0);
    }

    private static long budget(Ack ack) {
        assertThat(ack).isInstanceOf(Ack.Started.class);
        return ((Ack.Started) ack).budgetMillis();
    }

    private static JsonNode json(String text) {
        try {
            return objectMapper.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ToolCall call(int n) {
        return new ToolCall("0#1", "record", Map.of("n", n));
    }

    private static void sql(String statement) {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate(statement);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String queryString() {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement();
                var rs = s.executeQuery("SELECT arguments::text FROM runtime.tool_intents")) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> intentRelays() {
        try (Connection c = dataSource.getConnection();
                var s = c.createStatement();
                var rs = s.executeQuery("SELECT relay FROM runtime.tool_intents")) {
            List<String> relays = new ArrayList<>();
            while (rs.next()) {
                relays.add(rs.getString(1));
            }
            return relays;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
