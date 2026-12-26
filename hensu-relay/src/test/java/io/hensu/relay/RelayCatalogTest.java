package io.hensu.relay;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.execution.action.SandboxPolicy;
import io.hensu.mcp.McpException;
import io.hensu.mcp.McpServerSpec;
import io.hensu.mcp.relay.RelayProtocol;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RelayCatalogTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final RelayCatalog builder = new RelayCatalog(mapper);

    @Test
    void shouldComputeTheSameVersionWhateverOrderTheServerListsToolsIn() {
        RelayCatalog.Snapshot one = build(route("crm", "", List.of("a", "b", "c")));
        RelayCatalog.Snapshot other = build(route("crm", "", List.of("c", "a", "b")));

        assertThat(one.version()).isEqualTo(other.version());
        assertThat(one.body()).isEqualTo(other.body());
    }

    @Test
    void shouldComputeANewVersionWhenWhatAnAgentCanCallChanges() {
        RelayCatalog.Snapshot before = build(route("crm", "", List.of("a", "b")));

        assertThat(build(route("crm", "", List.of("a"))).version()).isNotEqualTo(before.version());
        assertThat(build(route("crm", "crm_", List.of("a", "b"))).version())
                .isNotEqualTo(before.version());
    }

    @Test
    void shouldComputeANewVersionWhenANameMovesToAnotherServer() throws Exception {
        // The server that won "search" is gone and the one it was refused to now serves
        // it with the same descriptor: an offer made under the old version must be
        // tellable from one made under the new.
        RelayCatalog.Snapshot before =
                build(route("crm", "", List.of("search")), route("docs", "", List.of("search")));
        RelayCatalog.Snapshot after = build(route("docs", "", List.of("search")));

        assertThat(mapper.readTree(after.body()).path(RelayProtocol.TOOLS))
                .isEqualTo(mapper.readTree(before.body()).path(RelayProtocol.TOOLS));
        assertThat(after.version()).isNotEqualTo(before.version());
    }

    @Test
    void shouldPublishOnlyWhatTheToolsFilterAdmitsUnderTheServersPrefix() throws Exception {
        McpServerSpec spec =
                new McpServerSpec.Stdio(
                        "crm",
                        "crm_",
                        new McpServerSpec.ToolFilter(Set.of("lookup", "update"), Set.of()),
                        List.of("unused"),
                        Map.of(),
                        SandboxPolicy.restrictive(),
                        1000,
                        1000,
                        false,
                        false);
        RelayRoute route =
                new RelayRoute(
                        spec,
                        new FakeConnection(
                                List.of("lookup", "update", "delete_everything"),
                                FakeConnection.answering("x")));

        RelayCatalog.Snapshot snapshot = build(route);

        assertThat(names(snapshot)).containsExactly("crm_lookup", "crm_update");
        assertThat(snapshot.catalog().route("crm_lookup").serverSideName("crm_lookup"))
                .isEqualTo("lookup");
        assertThat(snapshot.catalog().route("crm_delete_everything")).isNull();
    }

    @Test
    void shouldKeepTheFirstDeclaredServersNameAndReportTheCollision() throws Exception {
        RelayCatalog.Snapshot snapshot =
                build(route("crm", "", List.of("search")), route("docs", "", List.of("search")));

        assertThat(names(snapshot)).containsExactly("search");
        assertThat(snapshot.catalog().route("search").name()).isEqualTo("crm");
        assertThat(snapshot.refusals()).singleElement().asString().contains("docs", "search");
    }

    @Test
    void shouldLeaveOutAndReportAServerWhoseListingFails() throws Exception {
        RelayRoute failing =
                new RelayRoute(
                        McpServerSpec.Stdio.of("billing", List.of("unused")),
                        new FakeConnection(List.of(), FakeConnection.answering("x"))
                                .failingToList(new McpException("timed out")));
        List<String> failures = new ArrayList<>();

        RelayCatalog.Snapshot snapshot =
                builder.build(
                        List.of(failing, route("crm", "", List.of("lookup"))),
                        (route, reason) -> failures.add(route.name() + ": " + reason));

        assertThat(names(snapshot)).containsExactly("lookup");
        assertThat(failures).containsExactly("billing: timed out");
    }

    private RelayCatalog.Snapshot build(RelayRoute... routes) {
        return builder.build(List.of(routes), (_, _) -> {});
    }

    private static RelayRoute route(String name, String prefix, List<String> tools) {
        McpServerSpec.Stdio base = McpServerSpec.Stdio.of(name, List.of("unused"));
        McpServerSpec.Stdio spec =
                new McpServerSpec.Stdio(
                        base.name(),
                        prefix,
                        base.tools(),
                        base.command(),
                        base.env(),
                        base.sandbox(),
                        base.startupTimeoutMs(),
                        base.requestTimeoutMs(),
                        false,
                        false);
        return new RelayRoute(spec, new FakeConnection(tools, FakeConnection.answering("x")));
    }

    private List<String> names(RelayCatalog.Snapshot snapshot) throws Exception {
        List<String> names = new ArrayList<>();
        for (JsonNode tool : mapper.readTree(snapshot.body()).path(RelayProtocol.TOOLS)) {
            names.add(tool.path("name").asText());
        }
        return names;
    }
}
