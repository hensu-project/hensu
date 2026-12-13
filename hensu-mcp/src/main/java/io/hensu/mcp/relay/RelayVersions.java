package io.hensu.mcp.relay;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The version window between a server and its relays.
///
/// Tenants upgrade their relays on their own schedule, so relays lag servers. A side
/// serves a peer of its own minor release and of the one before, and a newer peer of the
/// same major release: within the window the protocol changes only additively, so the
/// newer side judges compatibility. Only `major.minor` is compared; patch and qualifier
/// (`-SNAPSHOT`, `-beta.1`) are ignored, so server and relay judge the window alike.
///
/// @implNote Stateless and thread-safe.
public final class RelayVersions {

    private static final Pattern RELEASE = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})(?:[.\\-+].*)?");

    /// A release reduced to what the window compares.
    ///
    /// @param major the major release
    /// @param minor the minor release
    public record Release(int major, int minor) {

        @Override
        public String toString() {
            return major + "." + minor;
        }
    }

    private RelayVersions() {}

    /// Parses a version string.
    ///
    /// @param version e.g. `0.2.0-SNAPSHOT`, may be null
    /// @return the release, or empty when the string is null or not `major.minor…`
    public static Optional<Release> parse(String version) {
        if (version == null) {
            return Optional.empty();
        }
        Matcher m = RELEASE.matcher(version.strip());
        return m.matches()
                ? Optional.of(
                        new Release(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))))
                : Optional.empty();
    }

    /// Answers whether a side on `local` serves a peer on `peer`.
    ///
    /// @param local this side's release, not null
    /// @param peer the peer's version string, may be null
    /// @return true when the peer is of the same major release and at most one minor
    ///     release older; false for a missing or unparseable version
    public static boolean serves(Release local, String peer) {
        Objects.requireNonNull(local, "local must not be null");
        return parse(peer)
                .filter(p -> p.major() == local.major() && p.minor() >= local.minor() - 1)
                .isPresent();
    }

    /// Returns the oldest peer release `local` serves.
    ///
    /// @param local this side's release, not null
    /// @return the release one minor older, or `local` itself at minor 0
    public static Release oldestServed(Release local) {
        Objects.requireNonNull(local, "local must not be null");
        return new Release(local.major(), Math.max(0, local.minor() - 1));
    }
}
