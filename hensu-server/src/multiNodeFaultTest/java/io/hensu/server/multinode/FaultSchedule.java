package io.hensu.server.multinode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/// A seeded, randomized list of faults for one run.
///
/// Each fault starts 3 to 8 s after the previous one has ended, so every scheduled fault
/// applies to a cluster with one node impaired at most; faults may hit the same node twice.
/// Durations of pauses and partitions always exceed the lease period, since a shorter one
/// exercises nothing.
/// Relay faults (F4, F5) need no entry: the relay holds no connection, and every one of
/// its requests is routed on its own. A relay image under test also has its replicas
/// killed or stopped ({@link #relayFaults}), on a schedule of its own so that a seed's node
/// faults are the same with either relay.
final class FaultSchedule {

    enum Kind {
        /// `docker pause` for longer than the lease (F2).
        PAUSE,
        /// Node–DB route disabled in Toxiproxy (F3).
        PARTITION,
        /// SIGKILL, replaced a few seconds later under a new node id (F1).
        CRASH,
        /// SIGTERM with a drain window, replaced under a new node id (F6).
        DEPLOY,
        /// SIGKILL of one relay replica, replaced a few seconds later: whatever the replica
        /// held is lost with it, and the other replica of its relay keeps serving.
        KILL_RELAY_REPLICA,
        /// SIGTERM of one relay replica, as a rolling update sends, replaced a few seconds
        /// after it exits: it must finish and complete every call it acknowledged first,
        /// so nothing it held is excused.
        STOP_RELAY_REPLICA
    }

    /// @param atMillis offset from the start of the active period
    /// @param kind the fault
    /// @param target the node slot
    /// @param durationMillis how long a pause or partition lasts, or the replacement delay
    record Fault(long atMillis, Kind kind, String target, long durationMillis) {}

    /// How long a replaced node takes to drain or die and boot again, on top of the fault's
    /// own duration.
    private static final long REPLACEMENT_MILLIS = 15_000;

    private FaultSchedule() {}

    static List<Fault> generate(long seed, int activeSeconds) {
        Random random = new Random(seed * 7919L);
        List<Fault> faults = new ArrayList<>();
        long end = (activeSeconds - 6) * 1000L;
        long at = 4000;
        while (true) {
            at += 3000 + random.nextInt(5000);
            if (at > end) {
                break;
            }
            int roll = random.nextInt(7);
            Kind kind =
                    roll < 3
                            ? Kind.PAUSE
                            : roll < 5 ? Kind.PARTITION : roll < 6 ? Kind.CRASH : Kind.DEPLOY;
            String target = Cluster.SLOTS.get(random.nextInt(Cluster.SLOTS.size()));
            long duration =
                    switch (kind) {
                        case PAUSE, PARTITION ->
                                FaultTestConfig.CLAIM_TTL.toMillis() + 2000 + random.nextInt(5000);
                        case CRASH, DEPLOY -> 2000 + random.nextInt(3000);
                        case KILL_RELAY_REPLICA, STOP_RELAY_REPLICA ->
                                throw new IllegalStateException("not a node fault");
                    };
            faults.add(new Fault(at, kind, target, duration));
            at += duration + (kind == Kind.CRASH || kind == Kind.DEPLOY ? REPLACEMENT_MILLIS : 0);
        }
        faults.sort(Comparator.comparingLong(Fault::atMillis));
        return faults;
    }

    /// Kills and stops of relay replicas, as many of each, one every 6 to 12 s after the
    /// previous one was replaced, so at most one replica is down at a time and its relay
    /// keeps a live one.
    ///
    /// @param replicas the replicas to choose from, not empty
    /// @return the faults, each lasting until its replica is replaced, in time order
    static List<Fault> relayFaults(long seed, int activeSeconds, List<String> replicas) {
        Random random = new Random(seed * 6151L);
        List<Fault> faults = new ArrayList<>();
        long end = (activeSeconds - 6) * 1000L;
        long at = 4000;
        while (true) {
            at += 6000 + random.nextInt(6000);
            if (at > end) {
                break;
            }
            long replacedAfter = 2000 + random.nextInt(3000);
            faults.add(
                    new Fault(
                            at,
                            faults.size() % 2 == 0
                                    ? Kind.KILL_RELAY_REPLICA
                                    : Kind.STOP_RELAY_REPLICA,
                            replicas.get(random.nextInt(replicas.size())),
                            replacedAfter));
            at += replacedAfter;
        }
        return faults;
    }
}
