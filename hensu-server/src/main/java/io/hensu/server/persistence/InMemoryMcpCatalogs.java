package io.hensu.server.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.mcp.relay.RelayProtocol;
import io.hensu.server.mcp.McpCatalogs;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/// Single-process storage of the catalogs tenants' relays publish, with the liveness,
/// ownership and caps of the PostgreSQL implementation under one lock.
///
/// It also answers the routing questions {@link InMemoryToolIntents} asks – which relay
/// owns a tool, and whether a version lists it – which the PostgreSQL implementation
/// answers inside its intent statements.
///
/// @implNote Thread-safe: every operation holds the store's lock. Liveness is judged by
///     the injected clock, the only clock a single process has.
public final class InMemoryMcpCatalogs extends McpCatalogs implements InMemoryToolIntents.Routing {

    private static final class Entry {
        final Version version;
        final Set<String> names;
        final Instant publishedAt;
        Instant lastPolled;

        Entry(Version version, Set<String> names, Instant now) {
            this.version = version;
            this.names = names;
            this.publishedAt = now;
            this.lastPolled = now;
        }
    }

    private record Key(String tenantId, VersionId id) {}

    private final Clock clock;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();

    /// @param mapper the server's configured mapper, not null
    /// @param liveness how long a version stays live without a poll naming it, positive
    /// @param clock the clock liveness is judged by, not null
    public InMemoryMcpCatalogs(ObjectMapper mapper, Duration liveness, Clock clock) {
        super(mapper, liveness);
        this.clock = clock;
    }

    @Override
    public synchronized Publication publish(String tenantId, String relay, Catalog catalog) {
        Instant now = clock.instant();
        Set<String> names = new HashSet<>(catalog.names());
        Set<String> collisions = new TreeSet<>();
        int otherVersions = 0;
        for (var e : entries.entrySet()) {
            if (!e.getKey().tenantId().equals(tenantId) || !live(e.getValue(), now)) {
                continue;
            }
            VersionId id = e.getKey().id();
            if (!id.relay().equals(relay)) {
                e.getValue().names.stream().filter(names::contains).forEach(collisions::add);
            } else if (!id.version().equals(catalog.version())) {
                otherVersions++;
            }
        }
        if (!collisions.isEmpty()) {
            return new Publication.Collision(List.copyOf(collisions));
        }
        if (otherVersions >= RelayProtocol.MAX_LIVE_VERSIONS) {
            return new Publication.TooManyVersions(RelayProtocol.MAX_LIVE_VERSIONS);
        }
        VersionId id = new VersionId(relay, catalog.version());
        Entry held = entries.get(new Key(tenantId, id));
        if (held != null) {
            held.lastPolled = now;
        } else {
            entries.put(
                    new Key(tenantId, id),
                    new Entry(new Version(id, catalog.tools()), Set.copyOf(names), now));
        }
        return new Publication.Published();
    }

    @Override
    public synchronized boolean holds(String tenantId, String relay, String version) {
        Instant now = clock.instant();
        Entry entry = entries.get(new Key(tenantId, new VersionId(relay, version)));
        if (entry == null || !live(entry, now)) {
            return false;
        }
        if (!entry.lastPolled.isAfter(now.minus(refreshInterval()))) {
            entry.lastPolled = now;
        }
        return true;
    }

    @Override
    public synchronized void purge() {
        Instant now = clock.instant();
        entries.values().removeIf(entry -> !live(entry, now));
    }

    @Override
    protected synchronized Set<VersionId> liveIds(String tenantId) {
        Instant now = clock.instant();
        Set<VersionId> ids = new HashSet<>();
        entries.forEach(
                (key, entry) -> {
                    if (key.tenantId().equals(tenantId) && live(entry, now)) {
                        ids.add(key.id());
                    }
                });
        return ids;
    }

    @Override
    protected synchronized List<Version> live(String tenantId) {
        Instant now = clock.instant();
        List<Entry> live = new ArrayList<>();
        entries.forEach(
                (key, entry) -> {
                    if (key.tenantId().equals(tenantId) && live(entry, now)) {
                        live.add(entry);
                    }
                });
        live.sort(Comparator.comparing((Entry e) -> e.publishedAt).reversed());
        return live.stream().map(e -> e.version).toList();
    }

    @Override
    public synchronized Optional<String> owner(String tenantId, String toolName) {
        Instant now = clock.instant();
        for (var e : entries.entrySet()) {
            if (e.getKey().tenantId().equals(tenantId)
                    && live(e.getValue(), now)
                    && e.getValue().names.contains(toolName)) {
                return Optional.of(e.getKey().id().relay());
            }
        }
        return Optional.empty();
    }

    @Override
    public synchronized boolean lists(
            String tenantId, String relay, String version, String toolName) {
        Entry entry = entries.get(new Key(tenantId, new VersionId(relay, version)));
        return entry != null && entry.names.contains(toolName);
    }

    private boolean live(Entry entry, Instant now) {
        return entry.lastPolled.isAfter(now.minus(liveness));
    }
}
