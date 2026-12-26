package io.hensu.server.multinode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.hensu.server.multinode.FaultSchedule.Fault;
import io.hensu.server.multinode.FaultTestConfig.Expectation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;

/// Runs randomized fault schedules against two server nodes and checks every
/// recorded history against the invariants of docs/multi-node-execution-protocol.md.
///
/// Per seed: start the cluster, connect the relays, run workload and faults for the active
/// period, heal everything, give the cluster a quiet period to recover, then collect the DB
/// audit and run the checker. Reports land in `build/multi-node-fault-test/`.
///
/// The relays are the test's own ({@link PullRelay}) unless `multiNodeFaultTest.relayImage`
/// names a relay image: then two replicas of every relay run from that image
/// ({@link ImageRelays}), behind the test's {@link LoadBalancer}, against a
/// {@link RecordingMcpServer} that counts every effect, and replicas are killed on the
/// schedule. A relay image passes when its runs are clean; to show that the check can fail,
/// the same run is made with {@code BrokenRelay}, which executes before acknowledging, and
/// must not be.
class FaultInjectionTest {

    private static final List<String> TENANTS = List.of("t1", "t2");
    private static final Duration QUIET = Duration.ofSeconds(45);
    private static final Duration RELAYS_UP = Duration.ofSeconds(120);
    private static final int BROKEN_RELAY_SECONDS = 40;

    /// t1 runs two relays with disjoint tools, one of them the default relay of a token
    /// without a relay claim; t2 runs one named relay publishing both tools.
    private static final List<ImageRelays.Relay> RELAYS =
            List.of(
                    new ImageRelays.Relay("t1", null, List.of("record")),
                    new ImageRelays.Relay("t1", "alt", List.of("record_alt")),
                    new ImageRelays.Relay("t2", "solo", List.of("record", "record_alt")));

    /// A relay image under test: its name, or a build of it.
    private record RelayImage(String name, Future<String> build) {}

    @Test
    void historiesSatisfyTheInvariants() throws Exception {
        FaultTestConfig config = FaultTestConfig.fromSystemProperties();
        Path out = config.reportDir();
        Files.createDirectories(out);

        List<Checker.Report> reports = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        RelayImage image =
                config.relayImage() == null ? null : new RelayImage(config.relayImage(), null);
        for (long seed : config.seeds()) {
            boolean skewed = seed % 2 == 0;
            Checker.Report report =
                    runSeed(config, seed, skewed, out.resolve("seed-" + seed), image);
            reports.add(report);
            labels.add(seed + (skewed ? " (n2 +" + config.skewSeconds() + " s)" : ""));
            Files.writeString(out.resolve("summary.md"), Checker.markdown(reports, labels));
        }

        int safety = reports.stream().mapToInt(Checker.Report::safetyViolations).sum();
        int liveness =
                reports.stream()
                        .mapToInt(r -> Checker.LIVENESS.stream().mapToInt(r::count).sum())
                        .sum();
        // The run's report, not debug output: the task shows standard streams, so the table
        // reaches the console before any assertion below fails.
        //noinspection JavaPrintToLogpoint
        System.out.println(Files.readString(out.resolve("summary.md")));
        if (config.expect() != Expectation.REPORT) {
            assertThat(safety).as("safety violations").isZero();
            // A seed in which nothing ran breaks no invariant: a server refusing every start,
            // or a relay that never receives a call, would otherwise pass.
            for (int i = 0; i < reports.size(); i++) {
                Map<String, Object> metrics = reports.get(i).metrics();
                assertThat(((Number) metrics.get("accepted")).intValue())
                        .as("seed %s: accepted executions", labels.get(i))
                        .isPositive();
                assertThat(((Number) metrics.get("completed")).intValue())
                        .as("seed %s: completed executions", labels.get(i))
                        .isPositive();
            }
        }
        if (config.expect() == Expectation.CLEAN) {
            assertThat(liveness).as("liveness violations (L1, L3, L4)").isZero();
        }
    }

    @Test
    void aRelayThatExecutesBeforeAcknowledgingFailsTheCleanExpectation() throws Exception {
        FaultTestConfig config = FaultTestConfig.fromSystemProperties();
        assumeTrue(
                config.relayImage() != null,
                "checks the conformance check itself, beside a relay image under test");
        Path dir = config.reportDir().resolve("broken-relay");
        Files.createDirectories(dir);
        FaultTestConfig shortRun =
                new FaultTestConfig(
                        config.serverDir(),
                        dir,
                        List.of(1L),
                        BROKEN_RELAY_SECONDS,
                        config.expect(),
                        config.skewSeconds(),
                        config.relayVersion(),
                        config.relayImage(),
                        config.brokenRelayDir());

        Checker.Report report =
                runSeed(
                        shortRun,
                        1,
                        false,
                        dir.resolve("seed-1"),
                        new RelayImage(
                                "BrokenRelay", BrokenRelayImage.build(config.brokenRelayDir())));

        Files.writeString(
                dir.resolve("summary.md"),
                Checker.markdown(List.of(report), List.of("1 (BrokenRelay)")));
        // The run's report, printed before the assertion below can fail.
        //noinspection JavaPrintToLogpoint
        System.out.println(Files.readString(dir.resolve("summary.md")));
        assertThat(report.count("S3a"))
                .as("calls a relay ran twice because it executed before acknowledging")
                .isPositive();
    }

    private Checker.Report runSeed(
            FaultTestConfig config, long seed, boolean skewed, Path dir, RelayImage image)
            throws Exception {
        Files.createDirectories(dir);
        History history = new History();
        Map<String, Integer> skews = skewed ? Map.of("n2", config.skewSeconds()) : Map.of();
        List<Fault> faults = new ArrayList<>(FaultSchedule.generate(seed, config.activeSeconds()));

        try (Cluster cluster = new Cluster(config, history, skews, dir);
                Relays relays =
                        image == null
                                ? new OwnRelays(cluster, history, seed)
                                : new ImageRelaysUnderTest(cluster, history, seed, dir, image)) {
            cluster.start();
            for (String tenant : TENANTS) {
                cluster.pushWorkflow(tenant);
            }
            relays.start();
            faults.addAll(relays.faults(seed, config.activeSeconds()));
            faults.sort(Comparator.comparingLong(Fault::atMillis));
            writeJson(dir.resolve("schedule.json"), faults);

            AtomicBoolean active = new AtomicBoolean(true);
            Thread workload =
                    Thread.ofVirtual()
                            .name("workload")
                            .start(() -> workload(cluster, seed, active));
            try (ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(4)) {
                // Every fault starts before the active period ends, so dropping the delayed
                // ones on shutdown loses none in a normal run; it stops an aborted run from
                // injecting faults into a cluster that is being torn down.
                scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                for (Fault fault : faults) {
                    scheduler.schedule(
                            () -> inject(cluster, relays, fault),
                            fault.atMillis(),
                            TimeUnit.MILLISECONDS);
                }

                Thread.sleep(config.activeSeconds() * 1000L);
                active.set(false);
                workload.join();
                scheduler.shutdown();
                if (!scheduler.awaitTermination(180, TimeUnit.SECONDS)) {
                    history.fault("injection-overrun", null, "faults still running after 180 s");
                    // Interrupted, a fault cuts its wait short and undoes itself, so closing
                    // the scheduler cannot hang and the heal below does not race it.
                    scheduler.shutdownNow();
                }
            }

            cluster.healAll();
            history.fault(
                    "quiet", null, "faults healed; waiting up to " + QUIET.toSeconds() + " s");
            awaitSettled(cluster, history);

            Checker.Observed observed = observe(cluster, history);
            relays.saveLogs();
            cluster.saveAllLogs();
            history.write(dir.resolve("history.json"));
            Checker.Report report = new Checker(observed).check();
            writeJson(dir.resolve("report.json"), report);
            return report;
        }
    }

    private static void workload(Cluster cluster, long seed, AtomicBoolean active) {
        Random random = new Random(seed * 104729L);
        // One or two starts every 0.5 to 1.3 s keep six to ten executions in flight, so
        // every node fault interrupts some of them mid-call.
        while (active.get()) {
            int burst = 1 + random.nextInt(2);
            for (int i = 0; i < burst; i++) {
                String tenant = TENANTS.get(random.nextInt(TENANTS.size()));
                Random own = new Random(random.nextLong());
                Thread.ofVirtual().start(() -> cluster.startExecution(tenant, own));
            }
            sleep(500 + random.nextInt(800));
        }
    }

    private static void inject(Cluster cluster, Relays relays, Fault fault) {
        try {
            if (fault.kind() == FaultSchedule.Kind.KILL_RELAY_REPLICA
                    || fault.kind() == FaultSchedule.Kind.STOP_RELAY_REPLICA) {
                // Independent of the nodes: a relay replica dies, or is stopped, whatever
                // they are doing.
                if (fault.kind() == FaultSchedule.Kind.KILL_RELAY_REPLICA) {
                    relays.kill(fault.target());
                } else {
                    relays.stop(fault.target());
                }
                sleep(fault.durationMillis());
                relays.replace(fault.target());
                return;
            }
            if (!cluster.allAvailable()) {
                // One impaired node at a time: the liveness invariants assume some node
                // reaches the DB, and overlapping node faults would test a cluster-wide
                // outage, which no node can serve, instead of the protocol.
                cluster.history.fault(
                        "skipped",
                        fault.target(),
                        fault.kind() + " while another node is impaired");
                return;
            }
            switch (fault.kind()) {
                case PAUSE -> {
                    cluster.pause(fault.target());
                    sleep(fault.durationMillis());
                    cluster.unpause(fault.target());
                }
                case PARTITION -> {
                    cluster.partition(fault.target());
                    sleep(fault.durationMillis());
                    cluster.heal(fault.target());
                }
                case CRASH -> {
                    cluster.crash(fault.target());
                    sleep(fault.durationMillis());
                    cluster.startNode(fault.target());
                }
                case DEPLOY -> {
                    cluster.terminate(fault.target());
                    cluster.startNode(fault.target());
                }
                case KILL_RELAY_REPLICA, STOP_RELAY_REPLICA ->
                        throw new IllegalStateException("handled above");
            }
        } catch (Exception e) {
            cluster.history.fault("injection-failed", fault.target(), fault.kind() + ": " + e);
        }
    }

    /// Waits until every accepted execution is terminal or paused, or the quiet period ends.
    private static void awaitSettled(Cluster cluster, History history) throws Exception {
        Set<String> accepted = new java.util.HashSet<>();
        long deadline = System.currentTimeMillis() + QUIET.toMillis();
        while (System.currentTimeMillis() < deadline) {
            accepted.clear();
            history.events().stream()
                    .filter(
                            e ->
                                    e.kind().equals("api")
                                            && e.status() == 202
                                            && e.execution() != null)
                    .forEach(e -> accepted.add(e.execution()));
            long open =
                    cluster
                            .query(
                                    "SELECT execution_id FROM runtime.execution_states"
                                            + " WHERE run_state NOT IN ('DONE','PAUSED')")
                            .stream()
                            .filter(r -> accepted.contains((String) r.get("execution_id")))
                            .count();
            long written =
                    cluster.query("SELECT count(*) AS n FROM runtime.execution_states").stream()
                            .mapToLong(r -> ((Number) r.get("n")).longValue())
                            .sum();
            if (open == 0 && written >= accepted.size()) {
                return;
            }
            sleep(2000);
        }
    }

    private static Checker.Observed observe(Cluster cluster, History history) throws Exception {
        List<Map<String, Object>> audit =
                cluster.query(
                        "SELECT id, at, op, tenant_id, execution_id, old_row, new_row FROM fault_test.lease_audit ORDER BY id");
        List<Map<String, Object>> finalRows =
                cluster.query(
                        "SELECT execution_id, run_state, checkpoint_reason,"
                                + " context->>'start_ref' AS start_ref"
                                + " FROM runtime.execution_states");
        List<Map<String, Object>> toolAudit =
                cluster.query(
                        "SELECT tenant_id, execution_id, node_id, tool_name, status, output, occurred_at FROM runtime.tool_audit ORDER BY id");
        List<Map<String, Object>> intents =
                cluster.query(
                        "SELECT tenant_id, execution_id, call_key, created_epoch, created_at, state, outcome_status, relay FROM runtime.tool_intents");
        return new Checker.Observed(history.events(), audit, finalRows, toolAudit, intents);
    }

    // ----------------------------------------------------------------- relays

    /// The relays of one seed.
    private interface Relays extends AutoCloseable {

        /// Starts them and returns once every one of them serves.
        void start() throws Exception;

        /// The relay faults of a seed: none for relays that are not separate processes.
        List<Fault> faults(long seed, int activeSeconds);

        void kill(String replica);

        void stop(String replica);

        void replace(String replica);

        void saveLogs();

        @Override
        void close();
    }

    /// The test's own relays, in this JVM.
    private static final class OwnRelays implements Relays {

        private final List<PullRelay> relays = new ArrayList<>();

        OwnRelays(Cluster cluster, History history, long seed) {
            for (int i = 0; i < RELAYS.size(); i++) {
                ImageRelays.Relay relay = RELAYS.get(i);
                relays.add(
                        new PullRelay(
                                cluster,
                                relay.tenant(),
                                relay.name(),
                                relay.tools(),
                                history,
                                seed * 31 + i + 1));
            }
        }

        @Override
        public void start() throws InterruptedException {
            relays.forEach(PullRelay::start);
            Thread.sleep(2000);
        }

        @Override
        public List<Fault> faults(long seed, int activeSeconds) {
            return List.of();
        }

        @Override
        public void kill(String replica) {
            throw new UnsupportedOperationException("the test's own relays are not killed");
        }

        @Override
        public void stop(String replica) {
            throw new UnsupportedOperationException("the test's own relays are not stopped");
        }

        @Override
        public void replace(String replica) {
            throw new UnsupportedOperationException("the test's own relays are not killed");
        }

        @Override
        public void saveLogs() {}

        @Override
        public void close() {
            relays.forEach(PullRelay::close);
        }
    }

    /// A relay image's replicas, with the load balancer and the MCP server they reach.
    private static final class ImageRelaysUnderTest implements Relays {

        private final History history;
        private final LoadBalancer balancer;
        private final RecordingMcpServer recorder;
        private final ImageRelays replicas;

        ImageRelaysUnderTest(
                Cluster cluster, History history, long seed, Path dir, RelayImage image)
                throws Exception {
            this.history = history;
            this.balancer = new LoadBalancer(cluster, history, seed);
            Map<String, List<String>> tools = new LinkedHashMap<>();
            RELAYS.forEach(relay -> tools.put(relay.path(), relay.tools()));
            this.recorder = new RecordingMcpServer(history, seed, tools);
            Testcontainers.exposeHostPorts(balancer.port(), recorder.port());
            this.replicas =
                    new ImageRelays(
                            image.build(), image.name(), cluster, balancer, recorder, dir, RELAYS);
        }

        @Override
        public void start() throws InterruptedException {
            replicas.start();
            if (!balancer.awaitPolling(replicas.subjects(), RELAYS_UP)) {
                replicas.saveAllLogs();
                throw new IllegalStateException(
                        "Not every relay replica polled successfully within "
                                + RELAYS_UP.toSeconds()
                                + " s; see the relay logs under the seed's logs/");
            }
            history.fault("relays-up", null, String.join(",", replicas.subjects()));
        }

        @Override
        public List<Fault> faults(long seed, int activeSeconds) {
            return FaultSchedule.relayFaults(seed, activeSeconds, replicas.replicaIds());
        }

        @Override
        public void kill(String replica) {
            replicas.kill(replica);
        }

        @Override
        public void stop(String replica) {
            replicas.stop(replica);
        }

        @Override
        public void replace(String replica) {
            replicas.replace(replica);
        }

        @Override
        public void saveLogs() {
            replicas.saveAllLogs();
        }

        @Override
        public void close() {
            replicas.close();
            recorder.close();
            balancer.close();
        }
    }

    private static void writeJson(Path file, Object value) throws Exception {
        new ObjectMapper()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .writeValue(file.toFile(), value);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
