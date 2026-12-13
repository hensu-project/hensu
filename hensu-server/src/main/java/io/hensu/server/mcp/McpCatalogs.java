package io.hensu.server.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.tool.ToolDefinition;
import io.hensu.mcp.McpConnection;
import io.hensu.mcp.McpSchemaConverter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/// The tool catalogs a tenant's relays publish, one row per relay and version.
///
/// A relay publishes its catalog under a version – a digest of the published list, so
/// identical replicas publish the same version – and every poll names that version. A
/// version is **live** while a poll has named it within the liveness window
/// (`hensu.mcp.relay-liveness`), and a relay owns the tools of every live version it has:
/// during a rolling update or a rollback, replicas on two versions keep both live and no
/// version is "newest". A version past the window owns nothing, so a relay that stopped
/// polling – decommissioned, or down longer than the window – loses its tools within the
/// window with no request to retire it; {@link #purge()} deletes such versions later, and
/// every read judges liveness itself so correctness never waits on the purge.
///
/// ### Ownership
/// Tool names are unique across a tenant's relays: a publish naming a tool that another
/// relay's live version publishes is refused, and a tenant's publishes are serialised so
/// two cannot both pass that check. The tools an agent sees are the union of every
/// relay's live versions; converted definitions are cached per tenant and keyed by the
/// set of live `(relay, version)` pairs.
///
/// @implNote Thread-safe.
public abstract class McpCatalogs {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /// A catalog as a relay publishes it.
    ///
    /// @param version the catalog version, not null
    /// @param tools the tool descriptors as a JSON array of `tools/list` entries, not null
    public record Catalog(String version, JsonNode tools) {

        /// Returns the tool names, in published order.
        ///
        /// @return the names, never null
        public List<String> names() {
            List<String> names = new ArrayList<>();
            tools.forEach(tool -> names.add(tool.path("name").asText()));
            return names;
        }
    }

    /// Names one catalog version of a relay.
    ///
    /// @param relay the publishing relay, not null
    /// @param version the version, not null
    public record VersionId(String relay, String version) {}

    /// A live catalog version with its descriptors.
    ///
    /// @param id the version, not null
    /// @param tools the descriptors as published, not null
    public record Version(VersionId id, JsonNode tools) {}

    /// Outcome of a publish.
    public sealed interface Publication {

        /// The version is stored, or was already and its liveness is refreshed.
        record Published() implements Publication {}

        /// Another relay's live version publishes these names; nothing was stored.
        ///
        /// @param names the colliding tool names, not empty
        record Collision(List<String> names) implements Publication {}

        /// The relay already has the most live versions allowed; nothing was stored.
        ///
        /// @param limit the number of live versions a relay may have
        record TooManyVersions(int limit) implements Publication {}
    }

    private record Converted(Set<VersionId> versions, List<ToolDefinition> tools) {}

    private final ObjectMapper mapper;
    private final Map<String, Converted> cache = new ConcurrentHashMap<>();

    /// How long a version stays live without a poll naming it.
    protected final Duration liveness;

    /// @param mapper the server's configured mapper, not null
    /// @param liveness how long a version stays live without a poll naming it, positive
    protected McpCatalogs(ObjectMapper mapper, Duration liveness) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.liveness = Objects.requireNonNull(liveness, "liveness must not be null");
        if (liveness.isNegative() || liveness.isZero()) {
            throw new IllegalArgumentException("liveness must be positive");
        }
    }

    /// Publishes a relay's catalog version, or refreshes the liveness of one already held.
    ///
    /// A version is content-addressed: republishing a held version keeps the stored
    /// descriptors.
    ///
    /// @param tenantId the tenant, not null
    /// @param relay the relay, not null
    /// @param catalog the catalog, not null
    /// @return the outcome, never null
    public abstract Publication publish(String tenantId, String relay, Catalog catalog);

    /// Answers whether a relay's version is live, and refreshes its liveness – at most
    /// once per refresh interval, so a stream of polls does not write a row each.
    ///
    /// @param tenantId the tenant, not null
    /// @param relay the relay, not null
    /// @param version the version a poll names, not null
    /// @return true when the version is held and live; false means the relay republishes
    public abstract boolean holds(String tenantId, String relay, String version);

    /// Deletes the versions past the liveness window.
    public abstract void purge();

    /// Reads the tenant's live versions, most recently published first.
    ///
    /// @param tenantId the tenant, not null
    /// @return the versions with their descriptors, never null
    protected abstract List<Version> live(String tenantId);

    /// Reads which versions of the tenant are live, without their descriptors.
    ///
    /// @param tenantId the tenant, not null
    /// @return the live versions, never null
    protected abstract Set<VersionId> liveIds(String tenantId);

    /// Returns how often a poll refreshes its version's liveness: a quarter of the window,
    /// at most 30 s.
    protected final Duration refreshInterval() {
        Duration quarter = liveness.dividedBy(4);
        return quarter.compareTo(Duration.ofSeconds(30)) < 0 ? quarter : Duration.ofSeconds(30);
    }

    /// Returns a tenant's tools as the engine's definitions: the union of every relay's
    /// live versions.
    ///
    /// Two live versions of one relay may describe a tool differently during a rolling
    /// update; the most recently published description is the one an agent sees. Which
    /// relay a call goes to does not depend on it.
    ///
    /// @param tenantId the tenant, not null
    /// @return the tools, empty when no version is live, never null
    public List<ToolDefinition> tools(String tenantId) {
        Set<VersionId> keys = liveIds(tenantId);
        if (keys.isEmpty()) {
            cache.remove(tenantId);
            return List.of();
        }
        Converted cached = cache.get(tenantId);
        if (cached != null && cached.versions().equals(keys)) {
            return cached.tools();
        }
        List<Version> versions = live(tenantId);
        Set<String> seen = new HashSet<>();
        List<ToolDefinition> tools = new ArrayList<>();
        for (Version version : versions) {
            for (JsonNode tool : version.tools()) {
                String name = tool.path("name").asText();
                if (!seen.add(name)) {
                    continue;
                }
                JsonNode schema = tool.path("inputSchema");
                tools.add(
                        McpSchemaConverter.convert(
                                new McpConnection.McpToolDescriptor(
                                        name,
                                        tool.path("description").asText(""),
                                        schema.isObject()
                                                ? mapper.convertValue(schema, MAP_TYPE)
                                                : Map.of())));
            }
        }
        List<ToolDefinition> converted = List.copyOf(tools);
        Set<VersionId> loaded = new HashSet<>();
        versions.forEach(v -> loaded.add(v.id()));
        cache.put(tenantId, new Converted(loaded, converted));
        return converted;
    }
}
