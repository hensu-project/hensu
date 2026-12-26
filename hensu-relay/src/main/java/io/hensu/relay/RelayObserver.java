package io.hensu.relay;

import java.time.Duration;

/// What the relay engine reports as it works, for a runtime to turn into metrics.
///
/// The engine knows no metrics library; the Quarkus layer implements this with Micrometer.
/// Every method has an empty default, so an observer implements only what it records.
///
/// @implSpec Implementations are called from many virtual threads at once and must be
///     thread-safe and quick: they run on the paths that poll and complete calls.
public interface RelayObserver {

    /// An observer that records nothing.
    RelayObserver NONE = new RelayObserver() {};

    /// A call the relay acknowledged has finished, whatever its outcome.
    ///
    /// @param server the declared MCP server that ran it, or `-` when none did – the
    ///     tool left the catalog, or the call's deadline had passed – not null
    /// @param status the outcome as the audit line names it, not null
    /// @param duration from acknowledgement to the end of the call, not null
    default void callFinished(String server, String status, Duration duration) {}

    /// A poll has returned.
    ///
    /// @param succeeded whether the server answered it with work or with nothing to do
    /// @param latency how long the poll took, not null
    default void polled(boolean succeeded, Duration latency) {}

    /// A catalog version has been published.
    ///
    /// @param version the version, not null
    /// @param tools how many tools it publishes
    default void catalogPublished(String version, int tools) {}

    /// A declared MCP server failed to start, to answer, or stopped running.
    ///
    /// @param server the declared server's name, not null
    default void serverFailed(String server) {}
}
