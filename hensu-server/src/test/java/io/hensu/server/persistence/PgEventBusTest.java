package io.hensu.server.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import io.hensu.server.streaming.ExecutionEvent;
import io.hensu.server.streaming.ExecutionEventBroadcaster;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/// How execution events leave a node: in few notifying commits, in order, never lost to this
/// node's own subscribers when the database cannot carry them, and never stopped by one
/// subscriber's failure.
class PgEventBusTest extends JdbcRepositoryTestBase {

    @Test
    void eventsPublishedTogetherShareANotifyingCommitAndKeepTheirOrder() throws Exception {
        AtomicInteger commits = new AtomicInteger();
        PgEventBus bus =
                new PgEventBus(
                        counting(commits),
                        objectMapper,
                        new ExecutionEventBroadcaster(),
                        Duration.ofSeconds(1));
        try (Connection listening = dataSource.getConnection()) {
            try (Statement statement = listening.createStatement()) {
                statement.execute("LISTEN hensu_events");
            }
            bus.start();
            int events = 100;
            for (int i = 0; i < events; i++) {
                bus.publish("exec-order", error("m" + i));
            }

            List<String> messages = receive(listening, events);

            // The first event goes out at once; everything published while that commit and
            // the interval after it run shares the next one. A commit per event would be 100.
            assertThat(commits.get()).isLessThanOrEqualTo(2);
            assertThat(messages)
                    .containsExactlyElementsOf(
                            IntStream.range(0, events).mapToObj(i -> "m" + i).toList());
        } finally {
            bus.stop();
        }
    }

    @Test
    void eventsTheDatabaseCannotCarryReachThisNodesSubscribers() throws Exception {
        ExecutionEventBroadcaster broadcaster = new ExecutionEventBroadcaster();
        PgEventBus bus = new PgEventBus(unreachable(), objectMapper, broadcaster, Duration.ZERO);
        broadcaster.attach(bus);
        bus.start();
        List<ExecutionEvent> received = new CopyOnWriteArrayList<>();
        CountDownLatch delivered = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        broadcaster
                .subscribe("exec-local")
                .subscribe()
                .with(
                        event -> {
                            received.add(event);
                            delivered.countDown();
                        },
                        _ -> {},
                        completed::countDown);
        try {
            broadcaster.publish("exec-local", error("kept"));
            assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();

            broadcaster.complete("exec-local");
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(received)
                    .singleElement()
                    .extracting(e -> ((ExecutionEvent.ExecutionError) e).message())
                    .isEqualTo("kept");
        } finally {
            bus.stop();
        }
    }

    @Test
    void aSubscriberThatFailsCostsItsOwnEventAndNotTheFlusher() throws Exception {
        AtomicBoolean failedOnce = new AtomicBoolean();
        List<String> delivered = new CopyOnWriteArrayList<>();
        CountDownLatch later = new CountDownLatch(1);
        ExecutionEventBroadcaster broadcaster =
                new ExecutionEventBroadcaster() {
                    @Override
                    public void deliver(String executionId, ExecutionEvent event) {
                        if (failedOnce.compareAndSet(false, true)) {
                            throw new IllegalStateException("subscriber failed");
                        }
                        delivered.add(((ExecutionEvent.ExecutionError) event).message());
                        later.countDown();
                    }
                };
        PgEventBus bus = new PgEventBus(unreachable(), objectMapper, broadcaster, Duration.ZERO);
        bus.start();
        try {
            bus.publish("exec-failing", error("first"));
            bus.publish("exec-failing", error("second"));

            assertThat(later.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delivered).containsExactly("second");
        } finally {
            bus.stop();
        }
    }

    private static ExecutionEvent error(String message) {
        return ExecutionEvent.ExecutionError.now("exec", "test", message, "node");
    }

    /// Reads `count` notifications and returns each event's message in arrival order.
    private static List<String> receive(Connection listening, int count) throws Exception {
        PGConnection pg = listening.unwrap(PGConnection.class);
        List<String> messages = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (messages.size() < count && System.nanoTime() < deadline) {
            PGNotification[] notifications = pg.getNotifications(500);
            if (notifications == null) {
                continue;
            }
            for (PGNotification notification : notifications) {
                String json = notification.getParameter().split("\t", 3)[2];
                messages.add(objectMapper.readTree(json).path("message").asText());
            }
        }
        return messages;
    }

    /// The test database, counting the connections taken: the bus takes one per commit.
    private static DataSource counting(AtomicInteger connections) {
        return (DataSource)
                Proxy.newProxyInstance(
                        DataSource.class.getClassLoader(),
                        new Class<?>[] {DataSource.class},
                        (_, method, args) -> {
                            if (method.getName().equals("getConnection")) {
                                connections.incrementAndGet();
                            }
                            try {
                                return method.invoke(dataSource, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
    }

    /// A database that cannot be reached.
    private static DataSource unreachable() {
        return (DataSource)
                Proxy.newProxyInstance(
                        DataSource.class.getClassLoader(),
                        new Class<?>[] {DataSource.class},
                        (_, method, _) -> {
                            if (method.getName().equals("getConnection")) {
                                throw new SQLException("Connection refused");
                            }
                            throw new UnsupportedOperationException(method.getName());
                        });
    }
}
