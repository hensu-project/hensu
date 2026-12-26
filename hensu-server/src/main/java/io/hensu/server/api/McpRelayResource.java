package io.hensu.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.core.util.LogSanitizer;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.mcp.McpCatalogs;
import io.hensu.server.mcp.McpCatalogs.Publication;
import io.hensu.server.mcp.RelayDispatch;
import io.hensu.server.mcp.RelayLimits;
import io.hensu.server.mcp.ToolIntents;
import io.hensu.server.mcp.ToolIntents.Offer;
import io.hensu.server.mcp.ToolIntents.Settlement;
import io.hensu.server.security.RequestRelayResolver;
import io.hensu.server.security.RequestTenantResolver;
import io.hensu.server.validation.ValidMessage;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/// The relay protocol: tenants' relays pull tool calls from any node.
///
/// Every request is an ordinary, short-lived HTTP request the load balancer may send to
/// any node; no node holds a connection to a relay, and every piece of protocol state is
/// a row. A relay:
///
/// 1. publishes its catalog – `PUT /mcp/v1/catalog` `{version, tools}`;
/// 2. long-polls for work – `POST /mcp/v1/poll` `{catalogVersion, max, waitMs, holding}`,
///    answered with offers and cancellations `{tasks: [{token, key, tool, arguments,
///    deadlineMs}], cancel: [token]}`, possibly both empty. A relay running as many calls
///    as it may polls with `max` 0: it is offered nothing, and the poll still keeps its
///    catalog version live and answers `holding`;
/// 3. acknowledges each offer before executing it – `POST /mcp/v1/tasks/{token}/ack`:
///    `204` with `Hensu-Call-Budget-Ms` means execute within that budget, `409` means do
///    not;
/// 4. completes it – `POST /mcp/v1/tasks/{token}/complete` `{result}` or `{error}`, the
///    error marked `"outcome": "unknown"` when the call may have run: `204` recorded,
///    `409` already settled, `404` unknown, `413` too large.
///
/// Exactly one acknowledgement succeeds per intent, so a relay that follows step 3
/// executes each call at most once however often it is offered. `ack` and `complete` are
/// safe to retry.
///
/// ### Identity
/// The tenant is the authenticated `tenant_id` claim and the relay the `hensu_relay` claim
/// ({@link RequestRelayResolver}), never a request field: a relay publishes, is offered,
/// acknowledges and completes only as itself (S9), and a token of another tenant or relay
/// is answered exactly as an unknown one. {@link RelayProtocolFilter} admits every request
/// first – relay name, version window, request rate.
///
/// ### Catalogs
/// A publish is refused `409 {collisions}` when another relay's live version publishes one
/// of its names, `413 {maxTools, maxBytes}` past the size caps, and `429` when the relay
/// already has the most live versions. A poll naming a version that is not held and live
/// is refused `409`: the relay republishes.
///
/// ### Cancellation
/// `holding` lists the offer tokens of the calls the polling process runs and has not
/// cancelled itself. The answer's `cancel` names those the server no longer wants
/// ({@link ToolIntents#unwanted}); a poll returns early when one becomes unwanted, within
/// the one-second re-read every wait keeps ({@link RelayDispatch}). Nothing is written: a
/// lost answer is repeated on the next poll that lists the token.
///
/// ### Validation
/// Every body is checked at the boundary with {@link ValidMessage} and read as a JSON tree,
/// because catalog tools and call outcomes are opaque MCP JSON stored as received. A token's
/// format is checked in the methods, not with a constraint: the protocol answers a malformed
/// token exactly as an unknown one – `409` on `ack`, `404` on `complete` – and a relay acts
/// on those answers, while a constraint violation would answer `400`.
@Path("/mcp/v1")
@Produces(MediaType.APPLICATION_JSON)
@RelayEndpoint
public class McpRelayResource {

    private static final Logger LOG = Logger.getLogger(McpRelayResource.class);
    private static final Pattern TOKEN_FORMAT =
            Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int MAX_BATCH = 32;
    private static final int MAX_VERSION_LENGTH = 128;
    private static final int MAX_TOOL_NAME_LENGTH = 256;

    /// Room for `{catalogVersion, max, waitMs}` and a full `holding` list.
    private static final int MAX_POLL_BYTES = 64 * 1024;

    /// The largest completion recorded; a larger one is answered `413` with this limit.
    static final int MAX_COMPLETION_BYTES = 1024 * 1024;

    /// What the boundary validator lets through, so the size caps above answer `413`
    /// with their limits rather than a bare `400`. Above it the HTTP layer refuses first.
    private static final int MAX_BODY_BYTES = 10 * 1024 * 1024;

    private final ToolIntents intents;
    private final McpCatalogs catalogs;
    private final RelayDispatch dispatch;
    private final RelayLimits limits;
    private final RequestTenantResolver tenantResolver;
    private final RequestRelayResolver relayResolver;
    private final ObjectMapper mapper;
    private final Duration pollWait;
    private final Duration relayLiveness;

    @Inject
    public McpRelayResource(
            ToolIntents intents,
            McpCatalogs catalogs,
            RelayDispatch dispatch,
            RelayLimits limits,
            RequestTenantResolver tenantResolver,
            RequestRelayResolver relayResolver,
            ObjectMapper mapper,
            @ConfigProperty(name = "hensu.mcp.poll-wait", defaultValue = "25s") Duration pollWait,
            @ConfigProperty(name = "hensu.mcp.relay-liveness", defaultValue = "2m")
                    Duration relayLiveness) {
        this.intents = intents;
        this.catalogs = catalogs;
        this.dispatch = dispatch;
        this.limits = limits;
        this.tenantResolver = tenantResolver;
        this.relayResolver = relayResolver;
        this.mapper = mapper;
        this.pollWait = pollWait;
        this.relayLiveness = relayLiveness;
    }

    /// Publishes the caller's catalog version, or refreshes a held one.
    @PUT
    @Path("/catalog")
    @Consumes(MediaType.APPLICATION_JSON)
    @RunOnVirtualThread
    public Response publishCatalog(
            @ValidMessage(maxBytes = MAX_BODY_BYTES) String body,
            @HeaderParam(RelayProtocol.INSTANCE_HEADER) String instance) {
        String tenantId = tenantResolver.tenantId();
        String relay = relayResolver.relay();
        JsonNode catalog = read(body);
        String version = catalog.path(RelayProtocol.VERSION).asText("");
        JsonNode tools = catalog.path(RelayProtocol.TOOLS);
        if (version.isBlank() || version.length() > MAX_VERSION_LENGTH || !tools.isArray()) {
            throw new BadRequestException("A catalog needs a version and a tools array");
        }
        if (tools.size() > RelayProtocol.MAX_CATALOG_TOOLS
                || tools.toString().getBytes(StandardCharsets.UTF_8).length
                        > RelayProtocol.MAX_CATALOG_BYTES) {
            return json(
                    413,
                    Map.of(
                            RelayProtocol.MAX_TOOLS, RelayProtocol.MAX_CATALOG_TOOLS,
                            RelayProtocol.MAX_BYTES, RelayProtocol.MAX_CATALOG_BYTES));
        }
        requireNamedTools(tools);
        Publication publication =
                catalogs.publish(tenantId, relay, new McpCatalogs.Catalog(version, tools));
        return switch (publication) {
            case Publication.Published() -> {
                LOG.infov(
                        "Catalog {0} of relay {1}, tenant {2} (instance {3}) published with {4}"
                                + " tools",
                        LogSanitizer.sanitize(version),
                        relay,
                        tenantId,
                        RelayProtocolFilter.instance(instance),
                        tools.size());
                yield Response.noContent().build();
            }
            case Publication.Collision(List<String> names) -> {
                LOG.warnv(
                        "Catalog {0} of relay {1}, tenant {2} refused: another relay publishes"
                                + " {3}",
                        LogSanitizer.sanitize(version), relay, tenantId, names);
                yield json(409, Map.of(RelayProtocol.COLLISIONS, names));
            }
            case Publication.TooManyVersions(int limit) -> {
                LOG.warnv(
                        "Catalog {0} of relay {1}, tenant {2} refused: {3} versions already"
                                + " live",
                        LogSanitizer.sanitize(version), relay, tenantId, limit);
                yield RelayProtocolFilter.tooMany(relayLiveness);
            }
        };
    }

    /// Offers the caller's pending tool calls and answers which held calls to cancel,
    /// waiting up to `waitMs` for either.
    @POST
    @Path("/poll")
    @Consumes(MediaType.APPLICATION_JSON)
    @RunOnVirtualThread
    public Response poll(@ValidMessage(maxBytes = MAX_POLL_BYTES, allowBlank = true) String body) {
        String tenantId = tenantResolver.tenantId();
        String relay = relayResolver.relay();
        JsonNode request = body == null || body.isBlank() ? mapper.createObjectNode() : read(body);
        String version = request.path(RelayProtocol.CATALOG_VERSION).asText("");
        if (version.isBlank()) {
            throw new BadRequestException("A poll names the catalog version it serves");
        }
        Set<String> holding = holding(request.path(RelayProtocol.HOLDING));
        int max = Math.clamp(request.path(RelayProtocol.MAX).asInt(8), 0, MAX_BATCH);
        long waitMillis =
                Math.clamp(
                        request.path(RelayProtocol.WAIT_MS).asLong(pollWait.toMillis()),
                        0,
                        pollWait.toMillis());

        Optional<RelayLimits.PollPermit> permit = limits.poll(tenantId, relay);
        if (permit.isEmpty()) {
            return RelayProtocolFilter.tooMany(Duration.ofSeconds(1));
        }
        try (RelayLimits.PollPermit _ = permit.get()) {
            return switch (dispatch.poll(
                    tenantId, relay, version, holding, max, Duration.ofMillis(waitMillis))) {
                case RelayDispatch.Poll.NotLive() ->
                        throw new ClientErrorException(
                                "Catalog version " + version + " is not live; publish it",
                                Response.Status.CONFLICT);
                case RelayDispatch.Poll.Answer(List<Offer> offers, Set<String> cancel) ->
                        Response.ok(answer(offers, cancel)).build();
            };
        }
    }

    /// Acknowledges an offer: `204` with the call's budget – execute it; `409` – do not.
    @POST
    @Path("/tasks/{token}/ack")
    @RunOnVirtualThread
    public Response ack(@PathParam("token") String token) {
        String tenantId = tenantResolver.tenantId();
        String relay = relayResolver.relay();
        if (!TOKEN_FORMAT.matcher(token).matches()) {
            throw notOffered();
        }
        return switch (intents.ack(tenantId, relay, token)) {
            case ToolIntents.Ack.Started(long budgetMillis) ->
                    Response.noContent()
                            .header(RelayProtocol.CALL_BUDGET_HEADER, budgetMillis)
                            .build();
            case ToolIntents.Ack.NotOffered() -> throw notOffered();
        };
    }

    /// Records the outcome of an acknowledged call: `{result}` or `{error}`, the error
    /// marked `"outcome": "unknown"` when the call may have run.
    @POST
    @Path("/tasks/{token}/complete")
    @Consumes(MediaType.APPLICATION_JSON)
    @RunOnVirtualThread
    public Response complete(
            @PathParam("token") String token,
            @ValidMessage(maxBytes = MAX_BODY_BYTES) String body) {
        String tenantId = tenantResolver.tenantId();
        String relay = relayResolver.relay();
        if (!TOKEN_FORMAT.matcher(token).matches()) {
            throw new NotFoundException("No started call carries this token");
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_COMPLETION_BYTES) {
            return json(413, Map.of(RelayProtocol.MAX_BYTES, MAX_COMPLETION_BYTES));
        }
        Settlement settlement;
        try {
            settlement = Settlement.fromRelay(read(body));
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
        return switch (intents.complete(tenantId, relay, token, settlement)) {
            case SETTLED -> Response.noContent().build();
            case ALREADY_SETTLED ->
                    throw new ClientErrorException(
                            "The call already settled; this outcome was not recorded",
                            Response.Status.CONFLICT);
            case UNKNOWN -> throw new NotFoundException("No started call carries this token");
        };
    }

    private ObjectNode answer(List<Offer> offers, Set<String> cancel) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode tasks = response.putArray(RelayProtocol.TASKS);
        for (Offer offer : offers) {
            ObjectNode task = tasks.addObject();
            task.put(RelayProtocol.TOKEN, offer.token());
            task.put(RelayProtocol.KEY, offer.key());
            task.put(RelayProtocol.TOOL, offer.toolName());
            task.set(RelayProtocol.ARGUMENTS, mapper.valueToTree(offer.arguments()));
            task.put(RelayProtocol.DEADLINE_MS, offer.deadlineMillis());
        }
        ArrayNode cancelled = response.putArray(RelayProtocol.CANCEL);
        cancel.forEach(cancelled::add);
        return response;
    }

    private static Set<String> holding(JsonNode holding) {
        if (holding.isMissingNode() || holding.isNull()) {
            return Set.of();
        }
        if (!holding.isArray()) {
            throw new BadRequestException("holding is an array of offer tokens");
        }
        if (holding.size() > RelayProtocol.MAX_HOLDING) {
            throw new BadRequestException(
                    "holding lists at most " + RelayProtocol.MAX_HOLDING + " offer tokens");
        }
        Set<String> tokens = new LinkedHashSet<>();
        for (JsonNode token : holding) {
            if (!token.isTextual()) {
                throw new BadRequestException("holding is an array of offer tokens");
            }
            tokens.add(token.asText());
        }
        return tokens;
    }

    private static void requireNamedTools(JsonNode tools) {
        Set<String> names = new HashSet<>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (!tool.isObject()
                    || name.isBlank()
                    || name.length() > MAX_TOOL_NAME_LENGTH
                    || !names.add(name)) {
                throw new BadRequestException(
                        "Every tool has a name of at most "
                                + MAX_TOOL_NAME_LENGTH
                                + " characters, unique in the catalog");
            }
        }
    }

    private JsonNode read(String body) {
        try {
            JsonNode node = mapper.readTree(body);
            if (node == null || !node.isObject()) {
                throw new BadRequestException("Expected a JSON object");
            }
            return node;
        } catch (BadRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new BadRequestException("Malformed JSON");
        }
    }

    private static Response json(int status, Object entity) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(entity).build();
    }

    private static ClientErrorException notOffered() {
        return new ClientErrorException(
                "Not a current offer; do not execute this call", Response.Status.CONFLICT);
    }
}
