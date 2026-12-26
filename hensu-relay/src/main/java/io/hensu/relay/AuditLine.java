package io.hensu.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.PrintStream;
import java.time.Duration;
import java.util.Objects;

/// Writes one JSON line per call the relay executed, so the tenant keeps its own record of
/// what its relay ran, independent of the server's `tool_audit`.
///
/// A line carries the call key, the tool, the MCP server, the outcome status, the
/// duration, whether the server recorded the outcome, and this process's instance id –
/// never arguments or results, which may carry whatever the tenant's tools handle.
///
/// The line is one JSON object: `event` ({@value #EVENT}), `key`, `tool`, `server`,
/// `status`, `durationMs`, `delivered` and `instance`.
///
/// @implNote **Thread-safe.** Each line is written whole under the stream's lock.
public final class AuditLine {

    /// The `event` field every audit line carries, which tells it apart from log lines
    /// sharing the stream.
    public static final String EVENT = "hensu-relay-call";

    /// How a call the relay acknowledged ended.
    public enum Status {
        /// The tool answered with a result that is not an error.
        SUCCESS,
        /// The tool answered with an error, the request failed before reaching it, the
        /// tool is no longer published, or the result was too large to record.
        FAILURE,
        /// The call may have run and its result is unknown, or its deadline passed first.
        TIMEOUT,
        /// The server cancelled the call before it finished.
        CANCELLED
    }

    /// Whether the server recorded the outcome the relay sent for a call.
    public enum Delivery {
        /// A node answered that it recorded the outcome.
        YES("yes"),
        /// No outcome was recorded from this relay: none was sent, or every attempt was
        /// refused.
        NO("no"),
        /// An attempt went unanswered and a later one was refused as already settled, or
        /// none was answered at all: the server may hold this outcome or its own
        /// `TIMEOUT`.
        UNKNOWN("unknown");

        private final String wire;

        Delivery(String wire) {
            this.wire = wire;
        }
    }

    private final PrintStream out;
    private final String instance;
    private final ObjectMapper mapper;

    /// Creates an audit writer.
    ///
    /// @param out the stream lines go to, standard output in production, not null
    /// @param instance this process's instance id, not null
    /// @param mapper the JSON tree factory, not null
    public AuditLine(PrintStream out, String instance, ObjectMapper mapper) {
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.instance = Objects.requireNonNull(instance, "instance must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    /// Writes the line for one executed call.
    ///
    /// @param key the call key, not null
    /// @param tool the published tool name, not null
    /// @param server the declared MCP server, or `-` when none publishes the tool, not
    ///     null
    /// @param status how the call ended, not null
    /// @param duration from acknowledgement to the end of the call, not null
    /// @param delivered whether the server recorded this outcome, not null
    public void record(
            String key,
            String tool,
            String server,
            Status status,
            Duration duration,
            Delivery delivered) {
        ObjectNode line =
                mapper.createObjectNode()
                        .put("event", EVENT)
                        .put("key", key)
                        .put("tool", tool)
                        .put("server", server)
                        .put("status", status.name())
                        .put("durationMs", duration.toMillis())
                        .put("delivered", delivered.wire)
                        .put("instance", instance);
        out.println(line);
    }
}
