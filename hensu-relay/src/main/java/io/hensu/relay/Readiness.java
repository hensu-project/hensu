package io.hensu.relay;

import java.util.List;

/// Whether the relay is serving calls, and if not, why.
///
/// @param ready true when the catalog is published, a poll succeeded recently, the relay
///     token is usable, the server accepts this relay's version, and the relay is not
///     draining; an MCP server that is down is no reason, since the relay serves the
///     others and a replacement could do no better
/// @param reasons why the relay is not ready, in no particular order; empty when ready,
///     never null
public record Readiness(boolean ready, List<String> reasons) {

    /// Copies the reasons.
    ///
    /// @throws NullPointerException if reasons is null
    public Readiness {
        reasons = List.copyOf(reasons);
    }

    /// Builds the readiness implied by a list of reasons.
    ///
    /// @param reasons why the relay is not ready, empty when it is, not null
    /// @return ready exactly when there is no reason, never null
    public static Readiness of(List<String> reasons) {
        return new Readiness(reasons.isEmpty(), reasons);
    }
}
