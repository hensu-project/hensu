package io.hensu.server.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.core.execution.ReplayDivergenceException;
import io.hensu.core.execution.RunPreemptedException;
import io.hensu.core.tool.ToolCall;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.execution.Claim;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/// Tool calls as durable intents that a tenant's relay pulls, acknowledges and completes.
///
/// ### Lifecycle
/// A run *submits* an intent under its claim; any node *offers* it to a polling relay
/// under a single-use token; the relay *acknowledges* the token before executing, which
/// starts the call; the relay *completes* it through any node, and the first outcome
/// recorded wins. An offer not acknowledged within the ack deadline is withdrawn and
/// offered again under a new token, so a lost poll response delays a call instead of
/// stranding it. Exactly one acknowledgement can succeed per intent, which is what makes
/// execution at-most-once: an intent the relay acknowledged and never completed settles
/// as `TIMEOUT` at its call deadline – outcome unknown – and is never offered again. An
/// intent no relay acknowledged before its dispatch deadline settles as `UNAVAILABLE`:
/// it did not run.
///
/// ### Named relays (S9)
/// A tenant may run several relays. Submitting records the relay whose live catalog
/// version publishes the tool ({@link McpCatalogs}); a tool no live version publishes
/// settles `UNAVAILABLE` in the same statement, so the run wakes at once. An intent is
/// offered only to a poll of its relay naming a version that lists its tool, and only that
/// relay may acknowledge and complete it. Relay names come from the caller's token, never
/// from a request.
///
/// ### Cancellation
/// Nothing is written to cancel a started call. A relay lists the offer tokens of the
/// calls it is running on every poll, and {@link #unwanted} answers those the server no
/// longer wants run; the answer is derived from the rows each time, so a lost answer is
/// repeated on the next poll and a relay that dies leaves nothing behind.
///
/// @implNote Implementations are thread-safe and signal {@link ClusterSignals} when an
///     intent becomes offerable or settles.
public interface ToolIntents {

    /// An intent as the run that submitted it sees it.
    ///
    /// @param id the intent's identity in the store
    /// @param key the call key, stable across replays, not null
    record Intent(long id, String key) {}

    /// How an intent settled.
    ///
    /// @param status how it settled, not null
    /// @param outcome the relay's result or error object as JSON, null for deadline outcomes
    ///     and for cancellations
    record Settlement(Status status, String outcome) {

        /// How an intent settled. The constant's name is the `outcome_status` the store
        /// records, so a name is never changed.
        public enum Status {
            /// The relay reported an MCP result that is not an error.
            SUCCESS,
            /// The relay reported an MCP error result, or an error before the call could
            /// have run.
            FAILURE,
            /// The call may have run and its outcome is unknown: the relay said so, or it
            /// acknowledged the call and did not complete it by the call deadline.
            TIMEOUT,
            /// The call did not run: no live catalog publishes the tool, or no relay took
            /// it before the dispatch deadline.
            UNAVAILABLE,
            /// The execution paused or finished under another claim before any relay took
            /// the call.
            CANCELLED
        }

        /// Classifies a relay's completion body.
        ///
        /// An `error` marked with {@value RelayProtocol#OUTCOME_UNKNOWN} as its
        /// {@value RelayProtocol#OUTCOME} settles as {@link Status#TIMEOUT}, the status the
        /// call deadline records: the request may have reached the MCP server, so the call
        /// may have run.
        ///
        /// | Body                                        | Status    |
        /// |---------------------------------------------|-----------|
        /// | `{result}` without `isError: true`          | `SUCCESS` |
        /// | `{result}` with `isError: true`             | `FAILURE` |
        /// | `{error, outcome: "unknown"}`               | `TIMEOUT` |
        /// | `{error}` with any other or no `outcome`    | `FAILURE` |
        ///
        /// @param completion the completion body, not null
        /// @return the settlement carrying the body as its outcome, never null
        /// @throws IllegalArgumentException if the body has neither a `result` nor an
        ///     `error` object
        public static Settlement fromRelay(JsonNode completion) {
            JsonNode result = completion.path(RelayProtocol.RESULT);
            if (result.isObject()) {
                Status status =
                        result.path("isError").asBoolean(false) ? Status.FAILURE : Status.SUCCESS;
                return new Settlement(status, completion.toString());
            }
            if (completion.path(RelayProtocol.ERROR).isObject()) {
                Status status =
                        RelayProtocol.OUTCOME_UNKNOWN.equals(
                                        completion.path(RelayProtocol.OUTCOME).asText(null))
                                ? Status.TIMEOUT
                                : Status.FAILURE;
                return new Settlement(status, completion.toString());
            }
            throw new IllegalArgumentException("A completion carries a result or an error object");
        }

        /// The settlement of an intent whose tool no live catalog publishes: it did not
        /// run, and the reason is shaped as a relay error so the agent reads it.
        ///
        /// @param toolName the tool, not null
        /// @return the settlement, never null
        public static Settlement unowned(String toolName) {
            ObjectNode outcome = JsonNodeFactory.instance.objectNode();
            outcome.putObject("error")
                    .put("message", "No connected relay publishes '" + toolName + "'");
            return new Settlement(Status.UNAVAILABLE, outcome.toString());
        }
    }

    /// An intent handed to a polling relay.
    ///
    /// @param token the single-use token the relay acknowledges and completes with
    /// @param key the call's identity within the tenant – execution and call key, see
    ///     {@link io.hensu.core.tool.ToolCall#id} – stable across recovery, which a relay
    ///     may de-duplicate on
    /// @param toolName the tool to execute
    /// @param arguments the arguments, unredacted – the relay needs them
    /// @param deadlineMillis how long the call may take once acknowledged
    record Offer(
            String token,
            String key,
            String toolName,
            Map<String, Object> arguments,
            long deadlineMillis) {}

    /// Outcome of an acknowledgement.
    sealed interface Ack {

        /// The token was the current offer and the call is now started: execute it.
        ///
        /// @param budgetMillis time left until the call deadline by the store's clock, not
        ///     negative; the same deadline on every retry of the acknowledgement
        record Started(long budgetMillis) implements Ack {}

        /// The token is not a current offer to the caller's relay: do not execute.
        record NotOffered() implements Ack {}
    }

    /// Outcome of a completion.
    enum Completion {
        /// The outcome was recorded.
        SETTLED,
        /// The intent had already settled; this outcome was not recorded.
        ALREADY_SETTLED,
        /// No started intent of the caller's tenant carries this token.
        UNKNOWN
    }

    /// Submits a call under the run's claim, or finds the intent a replay of the same
    /// call submitted before.
    ///
    /// @param claim the run's claim, not null
    /// @param call the call, not null
    /// @return the intent, never null
    /// @throws RunPreemptedException if the claim no longer stands or the store is out of reach
    /// @throws ReplayDivergenceException if the key carries a different call than before
    Intent submit(Claim claim, ToolCall call);

    /// Reads an intent's settlement.
    ///
    /// @throws RunPreemptedException if the store is out of reach
    Optional<Settlement> settlement(Intent intent);

    /// Offers up to `max` pending intents of a relay under fresh tokens: those whose tool
    /// the named catalog version lists.
    ///
    /// @param tenantId the caller's tenant, not null
    /// @param relay the caller's relay, not null
    /// @param version the catalog version the poll names, not null
    /// @param max the most offers to make, positive
    /// @return the offers, possibly empty, never null
    List<Offer> offer(String tenantId, String relay, String version, int max);

    /// Acknowledges an offer, starting the call.
    ///
    /// @param tenantId the caller's tenant, not null
    /// @param relay the caller's relay, not null
    /// @param token the offer token, not null
    /// @return whether to execute, never null
    Ack ack(String tenantId, String relay, String token);

    /// Records the outcome of a started call.
    ///
    /// @param tenantId the caller's tenant, not null
    /// @param relay the caller's relay, not null
    /// @param token the offer token, not null
    /// @param outcome the outcome, not null
    /// @return whether it was recorded, never null
    Completion complete(String tenantId, String relay, String token, Settlement outcome);

    /// Returns which of a relay's held offer tokens the server no longer wants run.
    ///
    /// A token is wanted while its intent is offered to or started by the caller's relay
    /// and its execution is `RUNNING` or `RUNNABLE` – a recovering execution reuses the
    /// outcomes of its calls. Every other token is unwanted: the intent settled (completed,
    /// timed out), its execution paused or finished, or no intent of the caller's tenant
    /// and relay carries it – a row deleted with its execution, or a token never valid.
    /// The answer for another tenant's token is that of a token never issued.
    ///
    /// @param tenantId the caller's tenant, not null
    /// @param relay the caller's relay, not null
    /// @param tokens the offer tokens the relay holds, not null
    /// @return the subset not wanted, never null
    Set<String> unwanted(String tenantId, String relay, Set<String> tokens);

    /// Applies the ack, call and dispatch deadlines that have passed.
    void expireDeadlines();
}
