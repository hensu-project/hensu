package io.hensu.relay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.hensu.mcp.McpConnection.McpToolDescriptor;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpToolCatalog;
import io.hensu.mcp.relay.RelayProtocol;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BiConsumer;

/// Builds the catalog the relay publishes: the union of every connected server's
/// `tools/list`, each name prefixed with that server's `prefix:` and filtered by its
/// `tools:` allow and deny lists.
///
/// Collisions are resolved as the CLI resolves them, by the shared
/// {@link McpToolCatalog}: the server declared first keeps the name and the refusal is
/// reported. A tool the relay does not publish is never offered to it, so the filter is
/// the bound on what an orchestrator can ask the tenant's servers to do.
///
/// The version is the SHA-256 of the published list in a canonical form – tools ordered by
/// name, object keys ordered – and of which declared server serves each name, so identical
/// replicas compute the same version whatever order their servers list tools in, and a
/// version changes exactly when what an agent can call, or where it runs, changes. A name
/// that moves to another server – the server that won it disconnected, and one it was
/// refused to takes it – is therefore a new version, and a call offered under the old one
/// is never run on a server it was not offered for ({@link TaskRunner}).
///
/// @implNote **Stateless and thread-safe.**
public final class RelayCatalog {

    private final ObjectMapper mapper;

    /// One build of the catalog.
    ///
    /// @param version the digest naming this catalog, not null
    /// @param catalog published name to the route that serves it, not null
    /// @param body the publish request body, `{version, tools}`, not null
    /// @param tools how many tools it publishes
    /// @param refusals why tools the servers list are not published, never null
    public record Snapshot(
            String version,
            McpToolCatalog<RelayRoute> catalog,
            String body,
            int tools,
            List<String> refusals) {

        /// Copies the refusals.
        ///
        /// @throws NullPointerException if a reference is null
        public Snapshot {
            Objects.requireNonNull(version, "version must not be null");
            Objects.requireNonNull(catalog, "catalog must not be null");
            Objects.requireNonNull(body, "body must not be null");
            refusals = List.copyOf(refusals);
        }
    }

    /// Creates a builder.
    ///
    /// @param mapper the JSON tree factory, not null
    public RelayCatalog(ObjectMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    /// Lists every route's tools and assembles them into one catalog.
    ///
    /// A server that fails to list its tools is reported and left out of this build,
    /// rather than failing it: the relay keeps publishing every other server's tools.
    ///
    /// @param routes the connected servers, in declaration order, not null
    /// @param failed told about each route whose listing failed, with the reason, not
    ///     null
    /// @return the snapshot, never null
    public Snapshot build(List<RelayRoute> routes, BiConsumer<RelayRoute, String> failed) {
        McpToolCatalog<RelayRoute> catalog = McpToolCatalog.empty();
        List<String> refusals = new ArrayList<>();
        for (RelayRoute route : routes) {
            List<McpToolDescriptor> listed;
            try {
                listed = route.connection().listTools();
            } catch (McpException e) {
                failed.accept(route, e.getMessage());
                continue;
            }
            refusals.addAll(route.connection().catalogNotices());
            catalog = catalog.with(route, listed, refusals::add);
        }
        ArrayNode tools = mapper.createArrayNode();
        catalog.descriptors().stream()
                .sorted(Comparator.comparing(McpToolDescriptor::name))
                .forEach(descriptor -> tools.add(describe(descriptor)));
        ObjectNode servedBy = mapper.createObjectNode();
        McpToolCatalog<RelayRoute> assembled = catalog;
        catalog.descriptors().stream()
                .map(McpToolDescriptor::name)
                .sorted()
                .forEach(name -> servedBy.put(name, assembled.route(name).name()));
        String version = digest(tools + "\n" + servedBy);
        ObjectNode body = mapper.createObjectNode().put(RelayProtocol.VERSION, version);
        body.set(RelayProtocol.TOOLS, tools);
        return new Snapshot(version, catalog, body.toString(), tools.size(), refusals);
    }

    /// Writes one descriptor as an MCP `tools/list` entry, keys ordered.
    private JsonNode describe(McpToolDescriptor descriptor) {
        ObjectNode tool = mapper.createObjectNode().put("name", descriptor.name());
        if (descriptor.description() != null) {
            tool.put("description", descriptor.description());
        }
        Map<String, Object> schema = descriptor.inputSchema();
        tool.set(
                "inputSchema",
                canonical(
                        schema == null
                                ? mapper.createObjectNode().put("type", "object")
                                : mapper.valueToTree(schema)));
        return canonical(tool);
    }

    /// Returns the node with every object's keys in order, recursively.
    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                sorted.put(field.getKey(), canonical(field.getValue()));
            }
            ObjectNode ordered = mapper.createObjectNode();
            sorted.forEach(ordered::set);
            return ordered;
        }
        if (node.isArray()) {
            ArrayNode ordered = mapper.createArrayNode();
            node.forEach(element -> ordered.add(canonical(element)));
            return ordered;
        }
        return node;
    }

    private static String digest(String canonical) {
        try {
            byte[] hash =
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JDK", e);
        }
    }
}
