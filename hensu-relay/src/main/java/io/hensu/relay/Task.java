package io.hensu.relay;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/// One offer a poll returned: a tool call the server wants this relay to run.
///
/// @param token the single-use offer token the call is acknowledged and completed with,
///     not null
/// @param key the call's identity, stable across server recoveries, handed to the MCP
///     server as `_meta["io.hensu/callKey"]`, not null
/// @param tool the published tool name, not null
/// @param arguments the call's arguments, not null
/// @param deadlineMillis how long the call may take once acknowledged, as the offer
///     states it; the acknowledgement's budget supersedes it, and this stands in only
///     when that answer lost its budget header ({@link RelayClient#ack})
public record Task(
        String token, String key, String tool, Map<String, Object> arguments, long deadlineMillis) {

    /// Validates and copies the task.
    ///
    /// @throws NullPointerException if a reference is null
    public Task {
        Objects.requireNonNull(token, "token must not be null");
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(tool, "tool must not be null");
        Objects.requireNonNull(arguments, "arguments must not be null");
        // Arguments may carry JSON nulls, which Map.copyOf rejects
        arguments = Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }
}
