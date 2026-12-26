package io.hensu.mcp.relay;

import java.util.regex.Pattern;

/// The wire contract between a Hensu server and a tenant's relay: paths, headers, body
/// fields, token claims and limits.
///
/// The server, the relay and the fault-injection test all depend on `hensu-mcp`, so the
/// contract lives here once and none of them restates a string. `hensu-core` does not
/// carry it: it is a server-to-relay protocol, not an engine concept.
///
/// ### Exchange
/// - **Publish**: `PUT /mcp/v1/catalog` with `{version, tools}`, answered `204`;
///   `409 {collisions}`; `413`; `429`.
/// - **Poll**: `POST /mcp/v1/poll` with `{catalogVersion, max, waitMs, holding}`, answered
///   `200 {tasks, cancel}`; `409` stale catalog.
/// - **Ack**: `POST /mcp/v1/tasks/{token}/ack`, answered `204` with `Hensu-Call-Budget-Ms`;
///   `409` do not execute.
/// - **Complete**: `POST /mcp/v1/tasks/{token}/complete` with `{result}` or `{error}`,
///   answered `204`; `409` already settled; `404` unknown; `413`.
///
/// Every request carries {@value #VERSION_HEADER} (`426 {oldestSupported}` outside the
/// window, see {@link RelayVersions}) and {@value #INSTANCE_HEADER}; any request may be
/// answered `429` with `Retry-After`.
public final class RelayProtocol {

    /// Path of the catalog publish.
    public static final String CATALOG_PATH = "/mcp/v1/catalog";

    /// Path of the long poll.
    public static final String POLL_PATH = "/mcp/v1/poll";

    /// Prefix of the paths that acknowledge and complete one offer.
    public static final String TASKS_PATH = "/mcp/v1/tasks/";

    /// The relay's release, `major.minor[.patch][-qualifier]`, on every request.
    public static final String VERSION_HEADER = "Hensu-Relay-Version";

    /// A random id per relay process, on every request. The server logs it and never
    /// routes on or stores it.
    public static final String INSTANCE_HEADER = "Hensu-Relay-Instance";

    /// On the `204` answering an ack: milliseconds left until the call deadline, by the
    /// server's database clock. The relay anchors it at receipt on its monotonic clock.
    public static final String CALL_BUDGET_HEADER = "Hensu-Call-Budget-Ms";

    /// The `_meta` key under which a relay hands an MCP server the offer's
    /// {@value #KEY}, so the call can be correlated and de-duplicated across the
    /// server's audit, the relay's audit and the MCP server's own logs.
    public static final String CALL_KEY_META = "io.hensu/callKey";

    /// The token claim naming the relay; absent means {@value #DEFAULT_RELAY}.
    public static final String RELAY_CLAIM = "hensu_relay";

    /// The relay name of a token without a {@value #RELAY_CLAIM} claim.
    public static final String DEFAULT_RELAY = "default";

    /// What a relay name may be.
    public static final Pattern RELAY_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    /// Publish body: the catalog version, a digest of the published list.
    public static final String VERSION = "version";

    /// Publish body: the tool descriptors as MCP `tools/list` entries.
    public static final String TOOLS = "tools";

    /// `409` answering a publish: the tool names another relay of the tenant owns.
    public static final String COLLISIONS = "collisions";

    /// Poll body: the catalog version the relay serves.
    public static final String CATALOG_VERSION = "catalogVersion";

    /// Poll body: how many offers the relay takes at most. `0` takes none: a relay running
    /// as many calls as it may still polls, because a poll is what keeps its catalog
    /// version live and what reports its `holding`.
    public static final String MAX = "max";

    /// Poll body: how long the poll may wait for work, in milliseconds.
    public static final String WAIT_MS = "waitMs";

    /// Poll body: the offer tokens of the calls this process is running and has not
    /// cancelled itself.
    public static final String HOLDING = "holding";

    /// Poll answer: the offers.
    public static final String TASKS = "tasks";

    /// Poll answer: the subset of {@value #HOLDING} the server no longer wants run.
    public static final String CANCEL = "cancel";

    /// Offer in {@value #TASKS}: the single-use token the relay acknowledges and completes
    /// the call with.
    public static final String TOKEN = "token";

    /// Offer in {@value #TASKS}: the call's identity within the tenant, stable across
    /// recovery, so the MCP server the relay hands it to may de-duplicate on it.
    public static final String KEY = "key";

    /// Offer in {@value #TASKS}: the name of the tool to call.
    public static final String TOOL = "tool";

    /// Offer in {@value #TASKS}: the call's arguments, an object.
    public static final String ARGUMENTS = "arguments";

    /// Offer in {@value #TASKS}: how long the call may take once acknowledged, in
    /// milliseconds.
    public static final String DEADLINE_MS = "deadlineMs";

    /// Completion body: the MCP `result` object.
    public static final String RESULT = "result";

    /// Completion body: the JSON-RPC `error` object, or the relay's own.
    public static final String ERROR = "error";

    /// Completion body: {@value #OUTCOME_UNKNOWN} when the call may have run.
    public static final String OUTCOME = "outcome";

    /// The {@value #OUTCOME} of a call whose request may have reached the MCP server.
    public static final String OUTCOME_UNKNOWN = "unknown";

    /// `426` body: the oldest relay version the server serves.
    public static final String OLDEST_SUPPORTED = "oldestSupported";

    /// `413` body: the tool limit of a catalog version.
    public static final String MAX_TOOLS = "maxTools";

    /// `413` body: the byte limit that was exceeded.
    public static final String MAX_BYTES = "maxBytes";

    /// Tools in one catalog version.
    public static final int MAX_CATALOG_TOOLS = 512;

    /// UTF-8 bytes of one catalog version's descriptors.
    public static final int MAX_CATALOG_BYTES = 1024 * 1024;

    /// Live catalog versions of one relay; a rolling update needs two.
    public static final int MAX_LIVE_VERSIONS = 4;

    /// Offer tokens in one poll's {@value #HOLDING} list.
    public static final int MAX_HOLDING = 1000;

    private RelayProtocol() {}

    /// Returns the path that acknowledges an offer.
    ///
    /// @param token the offer token, not null
    /// @return the path, never null
    public static String ackPath(String token) {
        return TASKS_PATH + token + "/ack";
    }

    /// Returns the path that completes an acknowledged call.
    ///
    /// @param token the offer token, not null
    /// @return the path, never null
    public static String completePath(String token) {
        return TASKS_PATH + token + "/complete";
    }
}
