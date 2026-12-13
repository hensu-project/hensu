package io.hensu.server.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.execution.ReplayDivergenceException;
import io.hensu.core.execution.RunPreemptedException;
import io.hensu.core.tool.ToolCall;
import io.hensu.server.execution.CanonicalDigest;
import io.hensu.server.execution.Claim;
import io.hensu.server.mcp.ToolIntents;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.sql.DataSource;

/// PostgreSQL implementation of {@link ToolIntents}.
///
/// Every transition is one conditional statement, compared against `now()`, and every
/// statement that makes an intent offerable or settles one notifies in the same commit
/// (`hensu_intent` with `tenant/relay`, `hensu_outcome` with the intent id), so waiters
/// on any node wake when it lands. The intent is inserted under the claim's epoch with the
/// execution row taken `FOR SHARE`, so a claim taken concurrently either waits for the
/// insert or makes it find the epoch changed – a superseded run can never add a call.
///
/// The same insert routes the intent: it records the relay whose live catalog version
/// lists the tool, or, when none does, inserts the intent already settled `UNAVAILABLE`.
/// Offer, acknowledgement and completion all carry `relay = ?`, which is S9.
///
/// @implNote Thread-safe. Each call takes its own pooled connection.
public final class JdbcToolIntents implements ToolIntents {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /// The owner is the relay with a live version listing the tool. Publishes refuse a name
    /// another relay's live version lists, so at most one relay qualifies; the order only
    /// makes the choice deterministic.
    private static final String SQL_SUBMIT =
            """
            WITH claim AS (
                SELECT 1 FROM runtime.execution_states
                 WHERE tenant_id = ? AND execution_id = ?
                   AND claim_epoch = ? AND run_state = 'RUNNING'
                   FOR SHARE),
            owner AS (
                SELECT t.relay FROM runtime.mcp_catalog_tools t
                  JOIN runtime.mcp_catalogs c USING (tenant_id, relay, version)
                 WHERE t.tenant_id = ? AND t.tool_name = ?
                   AND c.last_polled_at > now() - make_interval(secs => ?)
                 ORDER BY c.published_at DESC, t.relay
                 LIMIT 1),
            inserted AS (
                INSERT INTO runtime.tool_intents
                    (tenant_id, execution_id, call_key, tool_name, arguments, arguments_digest,
                     state, created_epoch, dispatch_deadline_at, relay,
                     outcome_status, outcome, settled_at)
                SELECT ?, ?, ?, ?,
                       CASE WHEN o.relay IS NULL THEN NULL ELSE ?::jsonb END,
                       ?,
                       CASE WHEN o.relay IS NULL THEN 'DONE' ELSE 'PENDING' END,
                       ?, now() + make_interval(secs => ?), o.relay,
                       CASE WHEN o.relay IS NULL THEN 'UNAVAILABLE' END,
                       CASE WHEN o.relay IS NULL THEN ?::jsonb END,
                       CASE WHEN o.relay IS NULL THEN now() END
                  FROM claim LEFT JOIN owner o ON TRUE
                ON CONFLICT (tenant_id, execution_id, call_key) DO NOTHING
                RETURNING id, tenant_id, relay)
            SELECT inserted.id
              FROM inserted,
                   pg_notify(CASE WHEN inserted.relay IS NULL THEN 'hensu_outcome'
                                  ELSE 'hensu_intent' END,
                             CASE WHEN inserted.relay IS NULL THEN inserted.id::text
                                  ELSE inserted.tenant_id || '/' || inserted.relay END) AS n
            """;

    private static final String SQL_FIND =
            """
            SELECT id, tool_name, arguments_digest FROM runtime.tool_intents
             WHERE tenant_id = ? AND execution_id = ? AND call_key = ?
            """;

    private static final String SQL_SETTLEMENT =
            """
            SELECT state, outcome_status, outcome::text AS outcome FROM runtime.tool_intents
             WHERE id = ?
            """;

    private static final String SQL_OFFER =
            """
            WITH picked AS (
                SELECT i.id FROM runtime.tool_intents i
                 WHERE i.tenant_id = ? AND i.relay = ? AND i.state = 'PENDING'
                   AND EXISTS (
                       SELECT 1 FROM runtime.mcp_catalog_tools t
                        WHERE t.tenant_id = i.tenant_id AND t.relay = i.relay
                          AND t.version = ? AND t.tool_name = i.tool_name)
                 ORDER BY i.id
                 LIMIT ?
                 FOR UPDATE SKIP LOCKED)
            UPDATE runtime.tool_intents i
               SET state            = 'OFFERED',
                   offer_token      = gen_random_uuid()::text,
                   offer_expires_at = now() + make_interval(secs => ?)
              FROM picked
             WHERE i.id = picked.id
            RETURNING i.offer_token, i.execution_id, i.call_key, i.tool_name,
                      i.arguments::text AS arguments
            """;

    /// Idempotent for the same token: a relay that lost the reply retries and is told the
    /// call is started, without the deadline moving. Returns the time left to the deadline
    /// by the database clock, which the relay enforces on its own.
    private static final String SQL_ACK =
            """
            UPDATE runtime.tool_intents
               SET deadline_at = CASE WHEN state = 'OFFERED'
                                      THEN now() + make_interval(secs => ?)
                                      ELSE deadline_at END,
                   state       = 'STARTED'
             WHERE offer_token = ? AND tenant_id = ? AND relay = ?
               AND ((state = 'OFFERED' AND offer_expires_at > now()) OR state = 'STARTED')
            RETURNING GREATEST(0, floor(extract(epoch FROM deadline_at - now()) * 1000))::bigint
                      AS budget_ms
            """;

    private static final String SQL_COMPLETE =
            """
            WITH settled AS (
                UPDATE runtime.tool_intents
                   SET state          = 'DONE',
                       outcome_status = ?,
                       outcome        = ?::jsonb,
                       arguments      = NULL,
                       settled_at     = now()
                 WHERE offer_token = ? AND tenant_id = ? AND relay = ? AND state = 'STARTED'
                RETURNING id)
            SELECT settled.id FROM settled, pg_notify('hensu_outcome', settled.id::text) AS n
            """;

    private static final String SQL_TOKEN_STATE =
            """
            SELECT state FROM runtime.tool_intents
             WHERE offer_token = ? AND tenant_id = ? AND relay = ?
            """;

    /// Wanted: offered to or started by the caller's relay, execution running or about to
    /// be recovered. Everything else listed – a token no row of this tenant and relay
    /// carries included – is answered.
    private static final String SQL_UNWANTED =
            """
            SELECT t.token FROM unnest(?::text[]) AS t(token)
             WHERE NOT EXISTS (
                 SELECT 1 FROM runtime.tool_intents i
                   JOIN runtime.execution_states e
                     ON e.tenant_id = i.tenant_id AND e.execution_id = i.execution_id
                  WHERE i.offer_token = t.token AND i.tenant_id = ? AND i.relay = ?
                    AND i.state IN ('OFFERED', 'STARTED')
                    AND e.run_state IN ('RUNNING', 'RUNNABLE'))
            """;

    private static final String SQL_EXPIRE =
            """
            WITH withdrawn AS (
                UPDATE runtime.tool_intents
                   SET state = 'PENDING', offer_token = NULL, offer_expires_at = NULL
                 WHERE state = 'OFFERED' AND offer_expires_at <= now()
                RETURNING tenant_id, relay),
            timed_out AS (
                UPDATE runtime.tool_intents
                   SET state = 'DONE', outcome_status = 'TIMEOUT', arguments = NULL,
                       settled_at = now()
                 WHERE state = 'STARTED' AND deadline_at <= now()
                RETURNING id),
            unavailable AS (
                UPDATE runtime.tool_intents
                   SET state = 'DONE', outcome_status = 'UNAVAILABLE', arguments = NULL,
                       offer_token = NULL, settled_at = now()
                 WHERE state = 'PENDING' AND dispatch_deadline_at <= now()
                RETURNING id),
            signals AS (
                SELECT 'hensu_intent' AS channel, tenant_id || '/' || relay AS payload
                  FROM (SELECT DISTINCT tenant_id, relay FROM withdrawn) w
                UNION ALL
                SELECT 'hensu_outcome', id::text FROM timed_out
                UNION ALL
                SELECT 'hensu_outcome', id::text FROM unavailable)
            SELECT count(*) AS signalled FROM signals, pg_notify(signals.channel, signals.payload) AS n
            """;

    private final JdbcSupport jdbc;
    private final ObjectMapper mapper;
    private final double ackSeconds;
    private final double callSeconds;
    private final double dispatchSeconds;
    private final double livenessSeconds;
    private final long callMillis;

    /// @param dataSource the connection pool, not null
    /// @param mapper the server's configured mapper, not null
    /// @param ackDeadline how long an offer waits for its acknowledgement, not null
    /// @param callDeadline how long a started call may take, not null
    /// @param dispatchDeadline how long an intent waits for any relay, not null
    /// @param relayLiveness how long a catalog version stays live without a poll, the
    ///     window {@link io.hensu.server.persistence.JdbcMcpCatalogs} judges by, not null
    public JdbcToolIntents(
            DataSource dataSource,
            ObjectMapper mapper,
            Duration ackDeadline,
            Duration callDeadline,
            Duration dispatchDeadline,
            Duration relayLiveness) {
        this.jdbc =
                new JdbcSupport(Objects.requireNonNull(dataSource, "dataSource must not be null"));
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.ackSeconds = ackDeadline.toMillis() / 1000.0;
        this.callSeconds = callDeadline.toMillis() / 1000.0;
        this.dispatchSeconds = dispatchDeadline.toMillis() / 1000.0;
        this.livenessSeconds = relayLiveness.toMillis() / 1000.0;
        this.callMillis = callDeadline.toMillis();
    }

    @Override
    public Intent submit(Claim claim, ToolCall call) {
        String digest = CanonicalDigest.of(call.arguments());
        String arguments = json(call.arguments());
        Optional<Long> inserted =
                preempting(
                        claim,
                        () ->
                                jdbc.queryOne(
                                        SQL_SUBMIT,
                                        ps -> {
                                            ps.setString(1, claim.tenantId());
                                            ps.setString(2, claim.executionId());
                                            ps.setLong(3, claim.epoch());
                                            ps.setString(4, claim.tenantId());
                                            ps.setString(5, call.toolName());
                                            ps.setDouble(6, livenessSeconds);
                                            ps.setString(7, claim.tenantId());
                                            ps.setString(8, claim.executionId());
                                            ps.setString(9, call.key());
                                            ps.setString(10, call.toolName());
                                            ps.setString(11, arguments);
                                            ps.setString(12, digest);
                                            ps.setLong(13, claim.epoch());
                                            ps.setDouble(14, dispatchSeconds);
                                            ps.setString(
                                                    15,
                                                    Settlement.unowned(call.toolName()).outcome());
                                        },
                                        rs -> rs.getLong("id"),
                                        "Failed to submit " + call.key()));
        if (inserted.isPresent()) {
            return new Intent(inserted.get(), call.key());
        }
        // Not inserted: a replay reached a key its predecessor submitted, or the claim is gone.
        record Existing(long id, String toolName, String digest) {}
        Existing existing =
                preempting(
                                claim,
                                () ->
                                        jdbc.queryOne(
                                                SQL_FIND,
                                                ps -> {
                                                    ps.setString(1, claim.tenantId());
                                                    ps.setString(2, claim.executionId());
                                                    ps.setString(3, call.key());
                                                },
                                                rs ->
                                                        new Existing(
                                                                rs.getLong("id"),
                                                                rs.getString("tool_name"),
                                                                rs.getString("arguments_digest")),
                                                "Failed to find " + call.key()))
                        .orElseThrow(
                                () ->
                                        new RunPreemptedException(
                                                "Claim " + claim + " no longer stands"));
        if (!existing.toolName().equals(call.toolName()) || !existing.digest().equals(digest)) {
            throw new ReplayDivergenceException(
                    "Call "
                            + call.key()
                            + " was '"
                            + existing.toolName()
                            + "' with other arguments when first made; the replay asked for '"
                            + call.toolName()
                            + "'");
        }
        return new Intent(existing.id(), call.key());
    }

    @Override
    public Optional<Settlement> settlement(Intent intent) {
        try {
            return jdbc.queryOne(
                            SQL_SETTLEMENT,
                            ps -> ps.setLong(1, intent.id()),
                            rs ->
                                    switch (rs.getString("state")) {
                                        case "DONE" ->
                                                Optional.of(
                                                        new Settlement(
                                                                Settlement.Status.valueOf(
                                                                        rs.getString(
                                                                                "outcome_status")),
                                                                rs.getString("outcome")));
                                        case "CANCELLED" ->
                                                Optional.of(
                                                        new Settlement(
                                                                Settlement.Status.CANCELLED, null));
                                        default -> Optional.<Settlement>empty();
                                    },
                            "Failed to read intent " + intent.key())
                    .flatMap(s -> s);
        } catch (PersistenceException e) {
            throw new RunPreemptedException("Store unreachable: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Offer> offer(String tenantId, String relay, String version, int max) {
        return jdbc.queryList(
                SQL_OFFER,
                ps -> {
                    ps.setString(1, tenantId);
                    ps.setString(2, relay);
                    ps.setString(3, version);
                    ps.setInt(4, max);
                    ps.setDouble(5, ackSeconds);
                },
                rs ->
                        new Offer(
                                rs.getString("offer_token"),
                                ToolCall.id(rs.getString("execution_id"), rs.getString("call_key")),
                                rs.getString("tool_name"),
                                arguments(rs.getString("arguments")),
                                callMillis),
                "Failed to offer intents of " + tenantId);
    }

    @Override
    public Ack ack(String tenantId, String relay, String token) {
        return jdbc.queryOne(
                        SQL_ACK,
                        ps -> {
                            ps.setDouble(1, callSeconds);
                            ps.setString(2, token);
                            ps.setString(3, tenantId);
                            ps.setString(4, relay);
                        },
                        rs -> (Ack) new Ack.Started(rs.getLong("budget_ms")),
                        "Failed to acknowledge an offer")
                .orElseGet(Ack.NotOffered::new);
    }

    @Override
    public Completion complete(String tenantId, String relay, String token, Settlement outcome) {
        boolean settled =
                jdbc.queryOne(
                                SQL_COMPLETE,
                                ps -> {
                                    ps.setString(1, outcome.status().name());
                                    ps.setString(2, outcome.outcome());
                                    ps.setString(3, token);
                                    ps.setString(4, tenantId);
                                    ps.setString(5, relay);
                                },
                                rs -> rs.getLong("id"),
                                "Failed to complete an intent")
                        .isPresent();
        if (settled) {
            return Completion.SETTLED;
        }
        return jdbc.queryOne(
                        SQL_TOKEN_STATE,
                        ps -> {
                            ps.setString(1, token);
                            ps.setString(2, tenantId);
                            ps.setString(3, relay);
                        },
                        rs -> rs.getString("state"),
                        "Failed to read an intent")
                .map(_ -> Completion.ALREADY_SETTLED)
                .orElse(Completion.UNKNOWN);
    }

    @Override
    public Set<String> unwanted(String tenantId, String relay, Set<String> tokens) {
        if (tokens.isEmpty()) {
            return Set.of();
        }
        String[] listed = tokens.toArray(String[]::new);
        return Set.copyOf(
                jdbc.queryList(
                        SQL_UNWANTED,
                        ps -> {
                            ps.setArray(1, ps.getConnection().createArrayOf("text", listed));
                            ps.setString(2, tenantId);
                            ps.setString(3, relay);
                        },
                        rs -> rs.getString("token"),
                        "Failed to read which held calls are unwanted"));
    }

    @Override
    public void expireDeadlines() {
        jdbc.queryOne(
                SQL_EXPIRE, _ -> {}, rs -> rs.getLong("signalled"), "Failed to apply deadlines");
    }

    private Map<String, Object> arguments(String json) {
        if (json == null) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, MAP_TYPE);
        } catch (JsonProcessingException e) {
            throw new PersistenceException("Unreadable intent arguments", e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new PersistenceException("Failed to serialize tool arguments", e);
        }
    }

    private static <T> T preempting(Claim claim, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (PersistenceException e) {
            throw new RunPreemptedException(
                    "Store unreachable for " + claim + ": " + e.getMessage(), e);
        }
    }
}
