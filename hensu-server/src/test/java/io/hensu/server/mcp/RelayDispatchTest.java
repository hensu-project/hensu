package io.hensu.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.hensu.core.tool.ToolCall;
import io.hensu.server.execution.Claim;
import io.hensu.server.mcp.RelayDispatch.Poll;
import io.hensu.server.mcp.ToolIntents.Offer;
import io.hensu.server.persistence.InMemoryMcpCatalogs;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// A waiting poll answers as soon as there is something to say, whether or not the signal
/// saying so arrives, and never waits out a drain or an interrupt.
class RelayDispatchTest {

    private static final String TENANT = "t";
    private static final String RELAY = "r";
    private static final String VERSION = "v1";
    private static final Offer OFFER = new Offer("token-1", "x#0#1", "tool", Map.of(), 60_000);
    private static final Duration LONG_WAIT = Duration.ofSeconds(10);

    private final ClusterSignals signals = new ClusterSignals();
    private final InMemoryMcpCatalogs catalogs =
            new InMemoryMcpCatalogs(new ObjectMapper(), Duration.ofMinutes(2), Clock.systemUTC());

    @BeforeEach
    void publishTheCatalog() {
        var tools = new ObjectMapper().createArrayNode();
        tools.addObject().put("name", "tool");
        catalogs.publish(TENANT, RELAY, new McpCatalogs.Catalog(VERSION, tools));
    }

    @Test
    void aSignalLandingBetweenTheReadAndTheWaitEndsTheWait() {
        // The call becomes offerable – and is signalled – just after the first read saw
        // nothing; only a waiter registered before that read hears the signal.
        RelayDispatch dispatch =
                dispatch(
                        read -> {
                            if (read == 1) {
                                signals.intent(TENANT, RELAY);
                                return List.of();
                            }
                            return List.of(OFFER);
                        },
                        () -> false);

        long started = System.nanoTime();
        Poll poll = dispatch.poll(TENANT, RELAY, VERSION, Set.of(), 8, LONG_WAIT);

        assertThat(poll).isEqualTo(new Poll.Answer(List.of(OFFER), Set.of()));
        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isLessThan(RelayDispatch.RECHECK.dividedBy(2));
    }

    @Test
    void aCallWhoseSignalIsLostIsOfferedAtTheNextRecheck() {
        long visibleAt = System.nanoTime() + Duration.ofMillis(100).toNanos();
        RelayDispatch dispatch =
                dispatch(
                        _ -> System.nanoTime() >= visibleAt ? List.of(OFFER) : List.of(),
                        () -> false);

        long started = System.nanoTime();
        Poll poll = dispatch.poll(TENANT, RELAY, VERSION, Set.of(), 8, LONG_WAIT);

        assertThat(poll).isEqualTo(new Poll.Answer(List.of(OFFER), Set.of()));
        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isLessThan(RelayDispatch.RECHECK.multipliedBy(3));
    }

    @Test
    void aPollAskingForNoOfferTakesNoneAndStillAnswersItsCancellations() {
        // A full relay polls with max 0 to keep its version live and learn which of its
        // calls to cancel; an offer made to it would be a call it has no room for.
        ScriptedIntents intents = new ScriptedIntents(_ -> List.of(OFFER), Set.of("held"));
        RelayDispatch dispatch = new RelayDispatch(intents, catalogs, signals, () -> false);

        Poll poll = dispatch.poll(TENANT, RELAY, VERSION, Set.of("held", "kept"), 0, LONG_WAIT);

        assertThat(poll).isEqualTo(new Poll.Answer(List.of(), Set.of("held")));
        assertThat(intents.reads.get()).isZero();
    }

    @Test
    void aDrainingNodeAnswersAtOnce() {
        RelayDispatch dispatch = dispatch(_ -> List.of(), () -> true);

        long started = System.nanoTime();
        Poll poll = dispatch.poll(TENANT, RELAY, VERSION, Set.of(), 8, LONG_WAIT);

        assertThat(poll).isEqualTo(new Poll.Answer(List.of(), Set.of()));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(RelayDispatch.RECHECK);
    }

    @Test
    void anInterruptedPollAnswersEmptyAndKeepsTheInterrupt() {
        RelayDispatch dispatch = dispatch(_ -> List.of(), () -> false);

        Thread.currentThread().interrupt();
        Poll poll = dispatch.poll(TENANT, RELAY, VERSION, Set.of(), 8, LONG_WAIT);

        // Thread.interrupted() also clears the status for the tests that follow.
        assertThat(Thread.interrupted()).isTrue();
        assertThat(poll).isEqualTo(new Poll.Answer(List.of(), Set.of()));
    }

    private RelayDispatch dispatch(IntFunction<List<Offer>> offers, BooleanSupplier draining) {
        return new RelayDispatch(
                new ScriptedIntents(offers, Set.of()), catalogs, signals, draining);
    }

    /// A store whose offers each test scripts by read number, starting at 1, and which
    /// finds the listed tokens unwanted when they are held.
    private static final class ScriptedIntents implements ToolIntents {

        private final IntFunction<List<Offer>> offers;
        private final Set<String> unwanted;
        private final AtomicInteger reads = new AtomicInteger();

        ScriptedIntents(IntFunction<List<Offer>> offers, Set<String> unwanted) {
            this.offers = offers;
            this.unwanted = unwanted;
        }

        @Override
        public List<Offer> offer(String tenantId, String relay, String version, int max) {
            return offers.apply(reads.incrementAndGet());
        }

        @Override
        public Set<String> unwanted(String tenantId, String relay, Set<String> tokens) {
            return tokens.stream()
                    .filter(unwanted::contains)
                    .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public Intent submit(Claim claim, ToolCall call) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Settlement> settlement(Intent intent) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Ack ack(String tenantId, String relay, String token) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Completion complete(
                String tenantId, String relay, String token, Settlement outcome) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void expireDeadlines() {
            throw new UnsupportedOperationException();
        }
    }
}
