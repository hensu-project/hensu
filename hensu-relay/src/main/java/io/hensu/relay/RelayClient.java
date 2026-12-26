package io.hensu.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.core.util.LogSanitizer;
import io.hensu.mcp.relay.RelayProtocol;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.logging.Logger;

/// The relay side of the pull protocol, one HTTP request per method.
///
/// Every request carries the relay token (when there is one), `Hensu-Relay-Version` and
/// `Hensu-Relay-Instance`, and every answer is mapped onto {@link RelayAnswer} – nothing
/// here retries or interprets: what to do with an answer is the caller's protocol
/// decision. Every request is routed by whatever balances the server's nodes on its own,
/// so consecutive requests of one call may reach different nodes.
///
/// @implNote **Thread-safe.** Stateless apart from the shared JDK `HttpClient`; any number
///     of virtual threads may call it at once.
public final class RelayClient {

    private static final Logger logger = Logger.getLogger(RelayClient.class.getName());
    private static final int DETAIL_LIMIT = 300;

    private final String base;
    private final RelaySettings settings;
    private final RelayToken token;
    private final HttpClient http;
    private final ObjectMapper mapper;

    /// The raw HTTP exchange, before it is mapped onto an answer.
    private record Reply(int status, HttpResponse<String> response, String failure) {}

    /// Creates a client.
    ///
    /// @param settings the server URL, version, instance id and timeouts, not null
    /// @param token the relay token, not null
    /// @param http the client requests go out on, not null
    /// @param mapper the JSON tree factory, not null
    public RelayClient(
            RelaySettings settings, RelayToken token, HttpClient http, ObjectMapper mapper) {
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.token = Objects.requireNonNull(token, "token must not be null");
        this.http = Objects.requireNonNull(http, "http must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        String server = settings.server().toString();
        this.base = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
    }

    /// Publishes a catalog version, or refreshes one the server holds.
    ///
    /// @param body the `{version, tools}` document, not null
    /// @return the answer, never null
    public RelayAnswer.Publish publish(String body) {
        Reply reply = send("PUT", RelayProtocol.CATALOG_PATH, body, settings.requestTimeout());
        RelayAnswer.Refusal refusal = refusal(reply);
        if (refusal != null) {
            return refusal;
        }
        return switch (reply.status()) {
            case 204 -> new RelayAnswer.Published();
            case 409 -> {
                List<String> names = new ArrayList<>();
                read(reply).path(RelayProtocol.COLLISIONS).forEach(n -> names.add(n.asText()));
                yield new RelayAnswer.Collision(names);
            }
            case 413 -> {
                JsonNode limits = read(reply);
                yield new RelayAnswer.CatalogTooLarge(
                        limits.path(RelayProtocol.MAX_TOOLS).asInt(),
                        limits.path(RelayProtocol.MAX_BYTES).asInt());
            }
            default -> rejected(reply);
        };
    }

    /// Long-polls for offers and cancellations.
    ///
    /// A poll with `max` 0 takes no offer: it keeps the catalog version live and reports
    /// `holding`, which is all a relay running as many calls as it may needs of one.
    ///
    /// @param version the catalog version this process serves, not null
    /// @param max how many offers to take at most, not negative
    /// @param wait how long the server may hold the poll for work, positive, not null
    /// @param holding the offer tokens of the calls this process runs and has not
    ///     cancelled, at most {@value RelayProtocol#MAX_HOLDING}, not null
    /// @return the answer, never null
    public RelayAnswer.Poll poll(
            String version, int max, Duration wait, Collection<String> holding) {
        ObjectNode request =
                mapper.createObjectNode()
                        .put(RelayProtocol.CATALOG_VERSION, version)
                        .put(RelayProtocol.MAX, max)
                        .put(RelayProtocol.WAIT_MS, wait.toMillis());
        ArrayNode held = request.putArray(RelayProtocol.HOLDING);
        holding.forEach(held::add);
        Reply reply =
                send(
                        "POST",
                        RelayProtocol.POLL_PATH,
                        request.toString(),
                        wait.plus(settings.requestTimeout()));
        RelayAnswer.Refusal refusal = refusal(reply);
        if (refusal != null) {
            return refusal;
        }
        return switch (reply.status()) {
            case 200 -> work(reply);
            case 409 -> new RelayAnswer.Stale();
            default -> rejected(reply);
        };
    }

    /// Acknowledges an offer; only a {@link RelayAnswer.Started} permits executing it.
    ///
    /// The budget is the `204`'s `Hensu-Call-Budget-Ms`. An acknowledgement whose answer
    /// lost that header – a proxy that strips what it does not know – has still started
    /// the call on the server, so the offer's own `deadlineMs` stands in for it: left
    /// unexecuted, the call would only wait out its deadline and settle `TIMEOUT`.
    ///
    /// @param task the offer, not null
    /// @return the answer, never null
    public RelayAnswer.Ack ack(Task task) {
        Reply reply =
                send("POST", RelayProtocol.ackPath(task.token()), "", settings.requestTimeout());
        RelayAnswer.Refusal refusal = refusal(reply);
        if (refusal != null) {
            return refusal;
        }
        return switch (reply.status()) {
            case 204 -> {
                OptionalLong budget = callBudget(reply);
                if (budget.isPresent()) {
                    yield new RelayAnswer.Started(budget.getAsLong());
                }
                if (task.deadlineMillis() <= 0) {
                    yield new RelayAnswer.Rejected(
                            204,
                            "acknowledged without a usable "
                                    + RelayProtocol.CALL_BUDGET_HEADER
                                    + " header, and the offer states no deadline");
                }
                logger.warning(
                        "An acknowledgement came back without a usable "
                                + RelayProtocol.CALL_BUDGET_HEADER
                                + "; the offer's deadline of "
                                + task.deadlineMillis()
                                + " ms stands in for it");
                yield new RelayAnswer.Started(task.deadlineMillis());
            }
            case 409 -> new RelayAnswer.NotOffered();
            default -> rejected(reply);
        };
    }

    /// Records the outcome of an acknowledged call.
    ///
    /// @param token the offer token, not null
    /// @param body `{result}`, `{error}`, or `{error, outcome: "unknown"}`, not null
    /// @return the answer, never null
    public RelayAnswer.Complete complete(String token, String body) {
        Reply reply =
                send("POST", RelayProtocol.completePath(token), body, settings.requestTimeout());
        RelayAnswer.Refusal refusal = refusal(reply);
        if (refusal != null) {
            return refusal;
        }
        return switch (reply.status()) {
            case 204 -> new RelayAnswer.Recorded();
            case 409 -> new RelayAnswer.AlreadySettled();
            case 404 -> new RelayAnswer.UnknownCall();
            case 413 ->
                    new RelayAnswer.CompletionTooLarge(
                            read(reply).path(RelayProtocol.MAX_BYTES).asInt());
            default -> rejected(reply);
        };
    }

    // ---------------------------------------------------------------- support

    private Reply send(String method, String path, String body, Duration timeout) {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .header(RelayProtocol.VERSION_HEADER, settings.version())
                        .header(RelayProtocol.INSTANCE_HEADER, settings.instance())
                        .method(method, HttpRequest.BodyPublishers.ofString(body));
        token.current().ifPresent(value -> request.header("Authorization", "Bearer " + value));
        try {
            HttpResponse<String> response =
                    http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response, null);
        } catch (IOException e) {
            return new Reply(
                    -1,
                    null,
                    e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Reply(-1, null, "interrupted");
        }
    }

    /// Maps the answers every request shares, or returns null for one the caller maps.
    private RelayAnswer.Refusal refusal(Reply reply) {
        int status = reply.status();
        if (status < 0) {
            return new RelayAnswer.Unreachable(reply.failure());
        }
        if (status >= 500) {
            return new RelayAnswer.Unreachable("the server answered " + status);
        }
        if (status == 401) {
            // A replaced token file may not have moved its timestamp: read it again.
            token.rejected();
        }
        return switch (status) {
            case 401, 403 -> new RelayAnswer.Unauthorized(status);
            case 426 ->
                    new RelayAnswer.Upgrade(
                            read(reply).path(RelayProtocol.OLDEST_SUPPORTED).asText("unknown"));
            case 429 -> new RelayAnswer.RateLimited(retryAfter(reply));
            default -> null;
        };
    }

    /// Reads the budget a `204` acknowledgement states; empty when the header is missing or
    /// not a number. A zero or negative budget is kept: the deadline has already passed.
    private static OptionalLong callBudget(Reply reply) {
        Optional<String> header =
                reply.response().headers().firstValue(RelayProtocol.CALL_BUDGET_HEADER);
        if (header.isEmpty()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(header.get().strip()));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    private static Duration retryAfter(Reply reply) {
        String header = reply.response().headers().firstValue("Retry-After").orElse("1");
        try {
            return Duration.ofSeconds(Math.max(1, Long.parseLong(header.strip())));
        } catch (NumberFormatException e) {
            // An HTTP date: the server never sends one, and a second is the floor anyway
            return Duration.ofSeconds(1);
        }
    }

    private RelayAnswer.Poll work(Reply reply) {
        JsonNode answer = read(reply);
        List<Task> tasks = new ArrayList<>();
        for (JsonNode task : answer.path(RelayProtocol.TASKS)) {
            String offer = task.path(RelayProtocol.TOKEN).asText("");
            String key = task.path(RelayProtocol.KEY).asText("");
            String tool = task.path(RelayProtocol.TOOL).asText("");
            JsonNode arguments = task.path(RelayProtocol.ARGUMENTS);
            if (offer.isEmpty() || key.isEmpty() || tool.isEmpty()) {
                logger.warning("Ignored an offer without a token, key or tool");
                continue;
            }
            tasks.add(
                    new Task(
                            offer,
                            key,
                            tool,
                            arguments.isObject() ? arguments(arguments) : Map.of(),
                            task.path(RelayProtocol.DEADLINE_MS).asLong(0)));
        }
        List<String> cancel = new ArrayList<>();
        answer.path(RelayProtocol.CANCEL).forEach(token -> cancel.add(token.asText()));
        return new RelayAnswer.Work(tasks, cancel);
    }

    private Map<String, Object> arguments(JsonNode arguments) {
        return mapper.convertValue(arguments, LinkedHashMap.class);
    }

    private JsonNode read(Reply reply) {
        String body = reply.response() == null ? null : reply.response().body();
        if (body == null || body.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            return mapper.createObjectNode();
        }
    }

    /// The body is whatever answered – the server, or a proxy in front of it whose error
    /// page spans many lines – so its line breaks are removed before it can reach a log
    /// line, where they would split the entry or forge new ones.
    private static RelayAnswer.Rejected rejected(Reply reply) {
        String raw = reply.response() == null ? null : reply.response().body();
        String body = raw == null ? "" : LogSanitizer.sanitize(raw);
        return new RelayAnswer.Rejected(
                reply.status(),
                body.length() > DETAIL_LIMIT ? body.substring(0, DETAIL_LIMIT) + "…" : body);
    }
}
