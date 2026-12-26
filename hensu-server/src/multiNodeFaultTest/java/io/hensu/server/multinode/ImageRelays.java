package io.hensu.server.multinode;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.HostConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;

/// Runs a relay image – `hensu-relay`, or a relay a tenant wrote – in place of the test's
/// own relay: two replicas of every relay, each its own container.
///
/// ### What a relay image is given
/// Only the environment, so any relay can be tested:
///
/// - `HENSU_SERVER_URL` – the test's {@link LoadBalancer}, the relay's only way to a node;
/// - `HENSU_RELAY_TOKEN` – a relay token whose `hensu_relay` claim names the relay and
///   whose subject names the replica;
/// - `HENSU_FAULT_TEST_MCP_URL` – the {@link RecordingMcpServer} path of this relay,
///   reached over Streamable HTTP on `localhost`.
///
/// The MCP server is on the replica's loopback because that is where a relay meets its
/// sidecar MCP servers, and plaintext `http:` is accepted only there: a forwarder container
/// joins the replica's network namespace, as a sidecar in its pod would, and relays the
/// port to the recorder. A `hensu-relay` image is also handed a `relay.yaml` naming that
/// URL, leave to reach the test's load balancer over plaintext `http:`, and a request
/// timeout scaled to the test's call deadline; every other setting is its default. Another
/// image ignores all three.
///
/// A replica is killed with `SIGKILL`, or stopped with `SIGTERM` as a rolling update
/// stops one, and replaced under a new subject, so the history tells the process that held
/// a call from the one that replaced it. A stopped replica is waited for: it exits once
/// it has finished and completed every call it acknowledged.
final class ImageRelays implements AutoCloseable {

    /// One relay: its tenant, its name (null for the default relay of a token without a
    /// claim), and the tools it publishes.
    record Relay(String tenant, String name, List<String> tools) {

        String label() {
            return name == null ? "default" : name;
        }

        String path() {
            return tenant + "/" + label();
        }
    }

    private static final int REPLICAS = 2;
    /// Past hensu-relay's 60 s drain and its few seconds of closing; a stop returns as soon
    /// as the replica exits, which a drained replica does when its last call completes.
    private static final int STOP_TIMEOUT_SECONDS = 75;
    private static final int MCP_PORT = 7000;
    private static final DockerClient DOCKER = DockerClientFactory.lazyClient();
    private static final ImageFromDockerfile FORWARDER =
            new ImageFromDockerfile("hensu-fault-test-forwarder", false)
                    .withDockerfileFromBuilder(
                            builder ->
                                    builder.from("alpine:3.20")
                                            .run("apk add --no-cache socat")
                                            .build());

    /// One replica's process and its forwarder.
    private static final class Replica {
        final String id;
        final Relay relay;
        int generation;
        GenericContainer<?> process;
        String forwarder;

        Replica(String id, Relay relay) {
            this.id = id;
            this.relay = relay;
        }

        String subject() {
            return id + "#" + generation;
        }
    }

    private final Future<String> image;
    private final String imageName;
    private final Cluster cluster;
    private final LoadBalancer balancer;
    private final RecordingMcpServer recorder;
    private final Path workDir;
    private final Map<String, Replica> replicas = new LinkedHashMap<>();

    /// @param image the relay image under test, as a name or a build
    ImageRelays(
            Future<String> image,
            String imageName,
            Cluster cluster,
            LoadBalancer balancer,
            RecordingMcpServer recorder,
            Path workDir,
            List<Relay> relays)
            throws IOException {
        this.image = image;
        this.imageName = imageName;
        this.cluster = cluster;
        this.balancer = balancer;
        this.recorder = recorder;
        this.workDir = workDir;
        Files.createDirectories(workDir.resolve("relay-configs"));
        for (Relay relay : relays) {
            Files.writeString(
                    config(relay),
                    """
                    servers:
                      recording:
                        url: "%s"
                    """
                            .formatted(mcpUrl(relay)));
            for (int i = 1; i <= REPLICAS; i++) {
                String id = relay.tenant() + "-" + relay.label() + "-r" + i;
                replicas.put(id, new Replica(id, relay));
            }
        }
    }

    /// The replicas' ids, which kill faults target.
    List<String> replicaIds() {
        return List.copyOf(replicas.keySet());
    }

    /// Starts every replica.
    void start() {
        replicas.values().forEach(this::launch);
    }

    /// Returns the subjects of the replicas running now.
    List<String> subjects() {
        return replicas.values().stream().map(Replica::subject).toList();
    }

    /// Kills one replica with `SIGKILL`; whatever it held is lost with it.
    void kill(String id) {
        Replica replica = replicas.get(id);
        cluster.history.fault("kill-relay", null, replica.subject());
        DOCKER.killContainerCmd(replica.process.getContainerId()).exec();
        saveLogs(replica);
        remove(replica);
    }

    /// Stops one replica with `SIGTERM` and waits for it to exit: whatever it acknowledged
    /// it must finish and complete first.
    void stop(String id) {
        Replica replica = replicas.get(id);
        cluster.history.fault("stop-relay", null, replica.subject());
        DOCKER.stopContainerCmd(replica.process.getContainerId())
                .withTimeout(STOP_TIMEOUT_SECONDS)
                .exec();
        saveLogs(replica);
        remove(replica);
    }

    /// Replaces a killed or stopped replica with a new process under a new subject.
    void replace(String id) {
        Replica replica = replicas.get(id);
        launch(replica);
        cluster.history.fault("relay-up", null, replica.subject());
    }

    /// Keeps every running replica's log under the seed's work directory.
    void saveAllLogs() {
        replicas.values().forEach(this::saveLogs);
    }

    private void launch(Replica replica) {
        replica.generation++;
        String server = "http://host.testcontainers.internal:" + balancer.port();
        String token =
                cluster.jwt.relayToken(
                        replica.relay.tenant(), replica.relay.name(), replica.subject());
        GenericContainer<?> process =
                image != null ? new GenericContainer<>(image) : new GenericContainer<>(imageName);
        process.withAccessToHost(true)
                .withEnv("HENSU_SERVER_URL", server)
                .withEnv("HENSU_RELAY_TOKEN", token)
                .withEnv("HENSU_FAULT_TEST_MCP_URL", mcpUrl(replica.relay))
                // BrokenRelay's version header; hensu-relay sends its own release
                .withEnv("FAULT_TEST_RELAY_VERSION", cluster.config.relayVersion())
                // hensu-relay's own settings; another relay ignores them
                .withEnv("HENSU_RELAY_SERVER_URL", server)
                .withEnv("HENSU_RELAY_CONFIG", "/fault-test/relay.yaml")
                // The load balancer is on the test host, reached over plaintext.
                .withEnv("HENSU_RELAY_ALLOW_PLAINTEXT", "true")
                // A request that goes unanswered must leave time for a retry within
                // the test's 10 s call deadline; the default 10 s would not.
                .withEnv("HENSU_RELAY_REQUEST_TIMEOUT", "3s")
                .withFileSystemBind(
                        config(replica.relay).toString(),
                        "/fault-test/relay.yaml",
                        BindMode.READ_ONLY);
        // The replica owns the container before it starts: a failed replace is recorded and
        // the run goes on, so a launch that fails part way must remove what it created
        // rather than leave a relay running that the history never saw come up.
        replica.process = process;
        try {
            process.start();
            replica.forwarder = startForwarder(process.getContainerId());
        } catch (RuntimeException e) {
            remove(replica);
            throw e;
        }
    }

    /// Starts the forwarder in the replica's network namespace, through the Docker API:
    /// Testcontainers gives every container it starts the host's name mapping, which
    /// Docker refuses beside a joined namespace. The forwarder needs none of its own – it
    /// shares the replica's – and carries Testcontainers' labels, so a crashed run's
    /// reaper removes it with the rest.
    private String startForwarder(String processId) {
        String id =
                DOCKER.createContainerCmd(FORWARDER.get())
                        .withLabels(DockerClientFactory.DEFAULT_LABELS)
                        .withHostConfig(
                                HostConfig.newHostConfig()
                                        .withNetworkMode("container:" + processId))
                        .withCmd(
                                "socat",
                                "TCP-LISTEN:" + MCP_PORT + ",fork,reuseaddr,bind=127.0.0.1",
                                "TCP:host.testcontainers.internal:" + recorder.port())
                        .exec()
                        .getId();
        DOCKER.startContainerCmd(id).exec();
        return id;
    }

    private void saveLogs(Replica replica) {
        if (replica.process == null) {
            return;
        }
        try {
            Path dir = workDir.resolve("logs");
            Files.createDirectories(dir);
            Files.writeString(
                    dir.resolve("relay-" + replica.subject().replace('#', '-') + ".log"),
                    replica.process.getLogs());
        } catch (IOException | RuntimeException e) {
            cluster.history.fault("logs-lost", null, replica.subject() + ": " + e.getMessage());
        }
    }

    private static void remove(Replica replica) {
        if (replica.forwarder != null) {
            try {
                DOCKER.removeContainerCmd(replica.forwarder).withForce(true).exec();
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
        if (replica.process != null) {
            try {
                replica.process.stop();
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
        replica.process = null;
        replica.forwarder = null;
    }

    private Path config(Relay relay) {
        return workDir.resolve("relay-configs")
                .resolve(relay.tenant() + "-" + relay.label() + ".yaml");
    }

    private static String mcpUrl(Relay relay) {
        return "http://localhost:" + MCP_PORT + "/mcp/" + relay.path();
    }

    @Override
    public void close() {
        List<Replica> all = new ArrayList<>(replicas.values());
        all.forEach(ImageRelays::remove);
    }
}
