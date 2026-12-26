package io.hensu.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.mcp.CallControl;
import io.hensu.mcp.McpErrorResponseException;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpResultRenderer;
import io.hensu.mcp.relay.RelayProtocol;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/// Runs the offers a poll returns, each exactly as the pull protocol's contract requires.
///
/// For every offer, on its own virtual thread:
///
/// 1. **Skip a key already in flight.** A call whose offer lapsed while this process was
///    still acknowledging it can be offered again; the second offer is left to lapse.
/// 2. **Acknowledge before executing.** `ack` is retried until a node answers below
///    `500`; a `409` means the offer is not current and the call is dropped unexecuted.
/// 3. **Execute once, within the call budget.** The `204` carries `Hensu-Call-Budget-Ms`,
///    the time left to the call deadline by the server's clock; the deadline is anchored
///    when the answer arrives, on this process's monotonic clock, so no clock
///    synchronisation is needed. A budget already spent – a repeated acknowledgement
///    answered after the deadline – runs nothing. `tools/call` goes to the server that
///    publishes the tool exactly once, with the offer's key as
///    `_meta["io.hensu/callKey"]`, and is never retried: a request that may have reached
///    the server may have run.
/// 4. **Complete.** The MCP result is sent unchanged as `result`; a JSON-RPC error as
///    `error`; a request that may have run without an answer as an `error` marked
///    `outcome: unknown`, which the server records as `TIMEOUT`. `complete` is retried
///    until a node answers below `500` or the deadline passes.
///
/// ### Routing
/// A tool resolves through the current catalog, so a server that reconnected is reached
/// on its new connection. It must still be the server that published the tool in the
/// catalog version the offer was made under: a name that has since moved to another
/// server, or left the catalog, is answered `-32602`, what an MCP server answers for an
/// unknown tool, and the agent's next turn sees the catalog as it is now.
///
/// ### Deadlines and cancellation
/// At the local deadline the MCP request is cancelled and nothing is sent: the server has
/// already settled the call `TIMEOUT`, so a relay cut off from the server still stops its
/// calls on time. While a call runs its offer token is listed in every poll's `holding`;
/// a token the server answers in `cancel` cancels the MCP request, leaves `holding`, and
/// the call completes with whatever it got or with error `-32800`. {@link #stop()} cancels
/// every running call, and each makes one attempt to report its outcome – unknown – so its
/// run is not left waiting out the call deadline.
///
/// ### Other outcomes
/// A result the server refuses as too large (`413`) is replaced by an error stating its
/// size. A request that failed in transit tells `transportFailed`, so the catalog is
/// rebuilt and a server that stopped answering leaves it.
///
/// @implNote **Thread-safe.** Calls are tracked in concurrent maps keyed by offer token
///     and by call key; every call writes exactly one {@link AuditLine}.
public final class TaskRunner {

    private static final Logger logger = Logger.getLogger(TaskRunner.class.getName());
    private static final Duration RETRY_INITIAL = Duration.ofMillis(100);
    private static final Duration RETRY_MAX = Duration.ofSeconds(1);

    /// JSON-RPC: invalid params – what an MCP server answers for an unknown tool.
    static final int UNKNOWN_TOOL = -32602;
    /// JSON-RPC: internal error.
    static final int INTERNAL_ERROR = -32603;
    /// JSON-RPC: request cancelled.
    static final int CANCELLED = -32800;

    private final RelayClient client;
    private final Supplier<RelayCatalog.Snapshot> catalog;
    private final AuditLine audit;
    private final RelayObserver observer;
    private final Consumer<String> upgradeRequired;
    private final Runnable transportFailed;
    private final ObjectMapper mapper;
    private final int maxCalls;

    /// Call key to the offer token being handled for it, from receipt to the end.
    private final Map<String, String> keys = new ConcurrentHashMap<>();
    /// Offer token to the call running under it, from `204` to the end of execution.
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private volatile boolean draining;
    private volatile boolean stopped;

    /// One acknowledged call while it executes.
    ///
    /// The call key, not the offer token, names the call in log lines: the key is what the
    /// audit line, the server's audit and the MCP server's `_meta` carry, and the token is
    /// a per-offer handle that means nothing outside the protocol.
    private static final class Running {
        final String key;
        final CallControl control;
        volatile boolean cancelledByServer;
        volatile boolean pastDeadline;

        Running(String key, CallControl control) {
            this.key = key;
            this.control = control;
        }
    }

    /// The outcome of one execution, before it is completed.
    private record Outcome(AuditLine.Status status, ObjectNode body) {}

    /// What became of a completion: the status of the outcome last sent, and whether the
    /// server recorded it.
    private record Completion(AuditLine.Status status, AuditLine.Delivery delivery) {}

    /// The route a task runs through, or the error that answers it instead.
    private record Resolution(RelayRoute route, ObjectNode refusal) {}

    /// Creates a runner.
    ///
    /// @param client the protocol client, not null
    /// @param catalog the catalog calls are routed through, read at the moment each call
    ///     starts; may supply null before the first build, not null itself
    /// @param audit where each executed call is recorded, not null
    /// @param observer told about each finished call, not null
    /// @param upgradeRequired told the oldest version the server serves when it answers
    ///     `426`, not null
    /// @param transportFailed told when a request to an MCP server failed in transit,
    ///     neither answered nor cancelled; must return quickly, not null
    /// @param mapper the JSON tree factory, not null
    /// @param maxCalls how many calls may run at once, at least 1
    public TaskRunner(
            RelayClient client,
            Supplier<RelayCatalog.Snapshot> catalog,
            AuditLine audit,
            RelayObserver observer,
            Consumer<String> upgradeRequired,
            Runnable transportFailed,
            ObjectMapper mapper,
            int maxCalls) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.catalog = Objects.requireNonNull(catalog, "catalog must not be null");
        this.audit = Objects.requireNonNull(audit, "audit must not be null");
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
        this.upgradeRequired = Objects.requireNonNull(upgradeRequired, "upgradeRequired");
        this.transportFailed = Objects.requireNonNull(transportFailed, "transportFailed");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.maxCalls = maxCalls;
    }

    /// Starts handling one offer on its own virtual thread.
    ///
    /// @param task the offer, not null
    /// @param offeredUnder the catalog version the poll that returned it named, not null
    public void submit(Task task, RelayCatalog.Snapshot offeredUnder) {
        Objects.requireNonNull(task, "task must not be null");
        Objects.requireNonNull(offeredUnder, "offeredUnder must not be null");
        active.incrementAndGet();
        Thread.ofVirtual().name("relay-call-" + task.key()).start(() -> run(task, offeredUnder));
    }

    /// Returns how many more calls may start before the soft limit is reached.
    ///
    /// @return the free capacity, never negative
    public int capacity() {
        return Math.max(0, maxCalls - active.get());
    }

    /// Returns the offer tokens to list as `holding` on the next poll: the calls running
    /// now that the server has not cancelled.
    ///
    /// @return at most {@value RelayProtocol#MAX_HOLDING} tokens, never null
    public List<String> holding() {
        return running.entrySet().stream()
                .filter(e -> !e.getValue().cancelledByServer)
                .map(Map.Entry::getKey)
                .limit(RelayProtocol.MAX_HOLDING)
                .toList();
    }

    /// Cancels a running call the server no longer wants, as a poll's `cancel` named it.
    ///
    /// @param token the offer token, not null; a token this process does not run is
    ///     ignored
    public void cancel(String token) {
        Running call = running.get(token);
        if (call != null && !call.cancelledByServer) {
            call.cancelledByServer = true;
            logger.info("The server cancelled call " + call.key + "; cancelling its MCP request");
            call.control.cancel();
        }
    }

    /// Stops acknowledging offers; calls already acknowledged run on to their deadlines,
    /// and so does a call whose acknowledgement went unanswered and is found started.
    public void drain() {
        draining = true;
    }

    /// Waits until no offer is being handled.
    ///
    /// @param timeout how long to wait at most, not null
    /// @return true when idle, false when the timeout passed first
    public boolean awaitIdle(Duration timeout) {
        long end = System.nanoTime() + timeout.toNanos();
        while (active.get() > 0) {
            if (System.nanoTime() >= end || !Backoff.sleep(Duration.ofMillis(50))) {
                return active.get() == 0;
            }
        }
        return true;
    }

    /// Cancels every running call, for a shutdown that cannot wait.
    ///
    /// Each cancelled call makes one attempt to complete with its outcome, unknown unless
    /// the tool answered first, and retries nothing.
    public void stop() {
        stopped = true;
        draining = true;
        running.values().forEach(call -> call.control.cancel());
    }

    // -------------------------------------------------------------- one offer

    private void run(Task task, RelayCatalog.Snapshot offeredUnder) {
        try {
            if (keys.putIfAbsent(task.key(), task.token()) != null) {
                logger.fine("Call " + task.key() + " is already in flight; its re-offer lapses");
                return;
            }
            try {
                Long budget = acknowledge(task);
                if (budget != null) {
                    execute(task, offeredUnder, budget);
                }
            } finally {
                keys.remove(task.key(), task.token());
            }
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Call " + task.key() + " failed in the relay itself", e);
        } finally {
            active.decrementAndGet();
        }
    }

    /// Acknowledges the offer until a node answers; returns the call budget, or null when
    /// the call must not be executed.
    ///
    /// A draining relay sends no first acknowledgement, but it keeps retrying one that
    /// went unanswered: the server may have started the call on it, and a call started and
    /// then abandoned would wait out its deadline and settle `TIMEOUT` without having run.
    private Long acknowledge(Task task) {
        Backoff backoff = new Backoff(RETRY_INITIAL, RETRY_MAX);
        boolean unanswered = false;
        while (!stopped && (!draining || unanswered)) {
            switch (client.ack(task)) {
                case RelayAnswer.Started(long budgetMillis) -> {
                    return budgetMillis;
                }
                case RelayAnswer.NotOffered() -> {
                    logger.fine(
                            "The offer of call " + task.key() + " is not current; not executed");
                    return null;
                }
                case RelayAnswer.RateLimited(Duration retryAfter) -> {
                    if (!Backoff.sleep(retryAfter)) {
                        return null;
                    }
                }
                case RelayAnswer.Upgrade(String oldest) -> {
                    upgradeRequired.accept(oldest);
                    return null;
                }
                case RelayAnswer.Unauthorized(int status) -> {
                    logger.warning("The server refused the relay token (" + status + ") on an ack");
                    return null;
                }
                case RelayAnswer.Unreachable(String reason) -> {
                    unanswered = true;
                    logger.fine("Ack of call " + task.key() + " unanswered (" + reason + ")");
                    if (!Backoff.sleep(backoff.next())) {
                        return null;
                    }
                }
                case RelayAnswer.Rejected(int status, String detail) -> {
                    logger.warning(
                            "Ack of call " + task.key() + " refused " + status + ": " + detail);
                    return null;
                }
            }
        }
        return null;
    }

    private void execute(Task task, RelayCatalog.Snapshot offeredUnder, long budgetMillis) {
        long started = System.nanoTime();
        if (budgetMillis <= 0) {
            // A repeated acknowledgement answered after the call deadline: the server
            // settles the call TIMEOUT on its own, and starting the tool now would run it
            // after that.
            logger.info("Call " + task.key() + " was acknowledged past its deadline; not executed");
            finish(task, "-", AuditLine.Status.TIMEOUT, started, AuditLine.Delivery.NO);
            return;
        }
        long deadline = started + Duration.ofMillis(budgetMillis).toNanos();
        Resolution resolution = resolve(task, offeredUnder);
        String server = resolution.route() == null ? "-" : resolution.route().name();

        Running call =
                new Running(
                        task.key(),
                        CallControl.withMeta(Map.of(RelayProtocol.CALL_KEY_META, task.key())));
        running.put(task.token(), call);
        Thread watchdog =
                Thread.ofVirtual()
                        .name("relay-deadline-" + task.key())
                        .start(
                                () -> {
                                    if (sleepUntil(deadline)) {
                                        call.pastDeadline = true;
                                        call.control.cancel();
                                    }
                                });
        Outcome outcome;
        try {
            outcome =
                    resolution.route() == null
                            ? new Outcome(AuditLine.Status.FAILURE, resolution.refusal())
                            : invoke(resolution.route(), task, call);
        } finally {
            watchdog.interrupt();
            running.remove(task.token());
        }

        if (call.pastDeadline || System.nanoTime() >= deadline) {
            // The server settled the call TIMEOUT at its deadline; an answer now is late.
            logger.info(
                    "Call "
                            + task.key()
                            + " passed its deadline; its MCP request was cancelled and"
                            + " nothing is sent");
            finish(task, server, AuditLine.Status.TIMEOUT, started, AuditLine.Delivery.NO);
            return;
        }
        Completion completion = complete(task, outcome, deadline);
        finish(task, server, completion.status(), started, completion.delivery());
    }

    private void finish(
            Task task,
            String server,
            AuditLine.Status status,
            long started,
            AuditLine.Delivery delivery) {
        Duration duration = Duration.ofNanos(System.nanoTime() - started);
        audit.record(task.key(), task.tool(), server, status, duration, delivery);
        observer.callFinished(server, status.name(), duration);
    }

    /// Resolves the task's tool through the current catalog, refusing a name that has left
    /// it or moved to a server other than the one that published it in `offeredUnder`.
    private Resolution resolve(Task task, RelayCatalog.Snapshot offeredUnder) {
        RelayCatalog.Snapshot current = catalog.get();
        RelayRoute route = current == null ? null : current.catalog().route(task.tool());
        if (route == null) {
            return new Resolution(null, error(UNKNOWN_TOOL, "Unknown tool: " + task.tool()));
        }
        RelayRoute offered = offeredUnder.catalog().route(task.tool());
        if (offered == null) {
            return new Resolution(
                    null,
                    error(
                            UNKNOWN_TOOL,
                            "Unknown tool: "
                                    + task.tool()
                                    + " is not in catalog version "
                                    + offeredUnder.version()
                                    + ", which this relay polled with"));
        }
        if (!offered.name().equals(route.name())) {
            return new Resolution(
                    null,
                    error(
                            UNKNOWN_TOOL,
                            "Unknown tool: "
                                    + task.tool()
                                    + " was offered as a tool of MCP server '"
                                    + offered.name()
                                    + "' and is now served by '"
                                    + route.name()
                                    + "'; it was not run"));
        }
        return new Resolution(route, null);
    }

    private Outcome invoke(RelayRoute route, Task task, Running call) {
        try {
            Map<String, Object> result =
                    route.connection()
                            .callTool(
                                    route.serverSideName(task.tool()),
                                    task.arguments(),
                                    call.control);
            ObjectNode body = mapper.createObjectNode();
            body.set(RelayProtocol.RESULT, mapper.valueToTree(result));
            // An InputRequiredResult is forwarded unchanged, and is no success: the server
            // asked for input instead of answering.
            boolean failed =
                    McpResultRenderer.isError(result) || McpResultRenderer.isInputRequired(result);
            return new Outcome(failed ? AuditLine.Status.FAILURE : AuditLine.Status.SUCCESS, body);
        } catch (McpErrorResponseException e) {
            ObjectNode body = mapper.createObjectNode();
            body.set(RelayProtocol.ERROR, mapper.valueToTree(e.error()));
            return new Outcome(AuditLine.Status.FAILURE, body);
        } catch (McpException e) {
            if (call.cancelledByServer) {
                return new Outcome(
                        AuditLine.Status.CANCELLED,
                        error(CANCELLED, "Cancelled: the server no longer wants this call"));
            }
            if (!call.pastDeadline && !stopped) {
                transportFailed.run();
            }
            if (e.delivery() == McpException.Delivery.NOT_SENT) {
                return new Outcome(AuditLine.Status.FAILURE, error(INTERNAL_ERROR, e.getMessage()));
            }
            return new Outcome(AuditLine.Status.TIMEOUT, unknown(e.getMessage()));
        } catch (RuntimeException e) {
            // A transport bug, not an MCP answer: whether the request left is unknown.
            logger.log(Level.WARNING, "Call " + task.key() + " failed unexpectedly", e);
            return new Outcome(AuditLine.Status.TIMEOUT, unknown(String.valueOf(e.getMessage())));
        }
    }

    /// Sends the outcome until a node answers or the deadline passes – once only, after
    /// {@link #stop()} – and says whether it was recorded.
    private Completion complete(Task task, Outcome outcome, long deadline) {
        Backoff backoff = new Backoff(RETRY_INITIAL, RETRY_MAX);
        Outcome current = outcome;
        boolean shrunk = false;
        // An attempt nobody answered may have been recorded all the same.
        boolean unanswered = false;
        do {
            switch (client.complete(task.token(), current.body().toString())) {
                case RelayAnswer.Recorded() -> {
                    return new Completion(current.status(), AuditLine.Delivery.YES);
                }
                case RelayAnswer.AlreadySettled() -> {
                    if (unanswered) {
                        logger.info(
                                "Call "
                                        + task.key()
                                        + " had settled; an earlier, unanswered completion"
                                        + " may be what settled it");
                        return new Completion(current.status(), AuditLine.Delivery.UNKNOWN);
                    }
                    logger.info(
                            "Call " + task.key() + " had already settled; outcome not recorded");
                    return new Completion(current.status(), AuditLine.Delivery.NO);
                }
                case RelayAnswer.UnknownCall() -> {
                    logger.warning("The server knows no started call " + task.key());
                    return new Completion(current.status(), AuditLine.Delivery.NO);
                }
                case RelayAnswer.CompletionTooLarge(int maxBytes) -> {
                    if (shrunk) {
                        return new Completion(current.status(), notRecorded(unanswered));
                    }
                    shrunk = true;
                    int size = current.body().toString().getBytes(StandardCharsets.UTF_8).length;
                    // Sent again at once, in place of the result the server cannot record.
                    current =
                            new Outcome(
                                    AuditLine.Status.FAILURE,
                                    error(
                                            INTERNAL_ERROR,
                                            "The tool ran, but its result of "
                                                    + size
                                                    + " bytes is larger than the server"
                                                    + " records ("
                                                    + maxBytes
                                                    + " bytes)"));
                }
                case RelayAnswer.RateLimited(Duration retryAfter) -> {
                    if (!Backoff.sleep(retryAfter)) {
                        return new Completion(current.status(), notRecorded(unanswered));
                    }
                }
                case RelayAnswer.Upgrade(String oldest) -> {
                    upgradeRequired.accept(oldest);
                    return new Completion(current.status(), notRecorded(unanswered));
                }
                case RelayAnswer.Unauthorized(int status) -> {
                    logger.warning(
                            "The server refused the relay token (" + status + ") on a completion");
                    if (!Backoff.sleep(backoff.next())) {
                        return new Completion(current.status(), notRecorded(unanswered));
                    }
                }
                case RelayAnswer.Unreachable(String reason) -> {
                    unanswered = true;
                    logger.fine(
                            "Completion of call " + task.key() + " unanswered (" + reason + ")");
                    if (!Backoff.sleep(backoff.next())) {
                        return new Completion(current.status(), AuditLine.Delivery.UNKNOWN);
                    }
                }
                case RelayAnswer.Rejected(int status, String detail) -> {
                    logger.warning(
                            "Completion of call "
                                    + task.key()
                                    + " refused "
                                    + status
                                    + ": "
                                    + detail);
                    return new Completion(current.status(), notRecorded(unanswered));
                }
            }
        } while (!stopped && System.nanoTime() < deadline);
        return new Completion(current.status(), notRecorded(unanswered));
    }

    private static AuditLine.Delivery notRecorded(boolean unanswered) {
        return unanswered ? AuditLine.Delivery.UNKNOWN : AuditLine.Delivery.NO;
    }

    private ObjectNode error(int code, String message) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject(RelayProtocol.ERROR).put("code", code).put("message", message);
        return body;
    }

    private ObjectNode unknown(String message) {
        return error(INTERNAL_ERROR, message)
                .put(RelayProtocol.OUTCOME, RelayProtocol.OUTCOME_UNKNOWN);
    }

    /// Sleeps until a monotonic instant; false when interrupted first.
    private static boolean sleepUntil(long deadline) {
        long left = deadline - System.nanoTime();
        return left <= 0 || Backoff.sleep(Duration.ofNanos(left));
    }
}
