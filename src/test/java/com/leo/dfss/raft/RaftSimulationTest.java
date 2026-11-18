package com.leo.dfss.raft;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Raft under a deterministic simulator. Every run checks after every step that there is never
 * more than one leader per term and that every node applies the same command at each position;
 * at the end of a run the network is healed and every acknowledged command must be everywhere.
 */
class RaftSimulationTest {

    private static final RaftNode.Settings FAST = new RaftNode.Settings(10, 20, 2, 1000, 16);
    private static final RaftNode.Settings TINY_SNAPSHOTS = new RaftNode.Settings(10, 20, 2, 5, 4);
    private static final RaftNode.Settings SMALL_BATCHES = new RaftNode.Settings(6, 12, 2, 1000, 2);

    /** Event rates per step: how often each kind of trouble happens. */
    private record Weather(double propose, double crash, double bounce, double restart, double crashLeader,
                           double partition, double heal) {
        static final Weather NORMAL = new Weather(0.15, 0.005, 0, 0.01, 0, 0.005, 0.01);
        /** Far more frequent failures, aimed at the rare interleavings that break incorrect Raft. */
        static final Weather STORM = new Weather(0.30, 0.01, 0.03, 0.03, 0.01, 0.02, 0.03);
    }

    @Test
    void aLeaderIsElected_andCommandsReplicateToEveryone() {
        RaftSimulation sim = new RaftSimulation(3, 1, FAST);
        sim.run(60);
        assertNotNull(sim.leader(), "a leader within 60 ticks");
        for (int i = 0; i < 20; i++) {
            sim.proposeToLeader();
            sim.run(3);
        }
        sim.healAndCheckConvergence(500);
        assertTrue(sim.acknowledgedCount() >= 20);
        for (RaftSimulation.SimNode n : sim.nodes.values()) {
            assertTrue(n.sm.applied.containsAll(sim.acknowledged.keySet()), n.id + " is missing commands");
        }
    }

    @Test
    void whenTheLeaderCrashes_anotherTakesOver_andNothingConfirmedIsLost() {
        RaftSimulation sim = new RaftSimulation(3, 2, FAST);
        sim.run(60);
        for (int i = 0; i < 10; i++) {
            sim.proposeToLeader();
            sim.run(3);
        }
        sim.run(20);
        int confirmed = sim.acknowledgedCount();
        assertTrue(confirmed >= 10);
        String old = sim.leader().id;
        long oldTerm = sim.leader().node.currentTerm();

        sim.crash(old);
        sim.run(80);
        RaftSimulation.SimNode next = sim.leader();
        assertNotNull(next, "a new leader without the old one");
        assertNotEquals(old, next.id);
        assertTrue(next.node.currentTerm() > oldTerm);

        sim.proposeToLeader();
        sim.healAndCheckConvergence(1000);
    }

    @Test
    void withoutAMajority_nothingIsCommitted_andTheCutOffLeaderStepsDown() {
        RaftSimulation sim = new RaftSimulation(3, 3, FAST);
        sim.run(60);
        RaftSimulation.SimNode leader = sim.leader();
        sim.partition(Set.of(leader.id)); // the leader alone on one side
        long before = leader.node.commitIndex();
        sim.proposeToLeader();
        sim.run(60);
        assertEquals(before, leader.node.commitIndex(), "one node out of three must not commit anything");
        assertNotEquals(RaftNode.Role.LEADER, leader.node.role(), "a leader that can't reach a majority steps down");
        assertNotNull(sim.leader(), "the majority side elects its own leader");
        sim.healAndCheckConvergence(1000);
    }

    @Test
    void aNodeThatFellFarBehind_catchesUpFromASnapshot() {
        RaftSimulation sim = new RaftSimulation(3, 4, TINY_SNAPSHOTS);
        sim.run(60);
        String follower = sim.nodes.values().stream()
                .filter(n -> n.node.role() != RaftNode.Role.LEADER).findFirst().orElseThrow().id;
        sim.crash(follower);
        for (int i = 0; i < 40; i++) {
            sim.proposeToLeader();
            sim.run(2);
        }
        assertTrue(sim.leader().node.snapshotIndex() > 10, "the leader compacted its log");
        sim.restart(follower);
        sim.healAndCheckConvergence(2000);
        assertTrue(sim.nodes.get(follower).node.snapshotIndex() > 0, "the lagging node received a snapshot");
    }

    @Test
    void chaos_threeNodes() {
        chaos(3, 150, 1500, FAST, Weather.NORMAL, 1000);
    }

    @Test
    void chaos_fiveNodes() {
        chaos(5, 100, 1500, FAST, Weather.NORMAL, 2000);
    }

    @Test
    void chaos_withConstantLogCompaction() {
        chaos(3, 100, 1500, TINY_SNAPSHOTS, Weather.NORMAL, 3000);
    }

    @Test
    void storm_threeNodes() {
        chaos(3, 300, 2000, SMALL_BATCHES, Weather.STORM, 4000);
    }

    @Test
    void storm_fiveNodes() {
        chaos(5, 300, 2000, SMALL_BATCHES, Weather.STORM, 5000);
    }

    /**
     * Many independent runs, each with a different seed: a hostile network (drops, duplicates,
     * delays, reordering) plus random crashes, restarts and partitions. Safety is checked after
     * every step; recovery and durability at the end.
     */
    private static void chaos(int size, int runs, int steps, RaftNode.Settings settings, Weather w, long seedBase) {
        int totalAcknowledged = 0;
        for (int run = 0; run < runs; run++) {
            long seed = seedBase + run;
            RaftSimulation sim = new RaftSimulation(size, seed, settings);
            sim.faults = RaftSimulation.Faults.HOSTILE;
            Random events = new Random(seed * 31);
            try {
                for (int s = 0; s < steps; s++) {
                    // Every kind of event can happen in the same step, independently
                    if (events.nextDouble() < w.propose()) {
                        sim.proposeToAnyLeader(events);
                    }
                    if (events.nextDouble() < w.crash()) {
                        List<String> up = sim.nodes.values().stream().filter(n -> n.up).map(n -> n.id).toList();
                        if (up.size() > 1) sim.crash(up.get(events.nextInt(up.size())));
                    }
                    if (events.nextDouble() < w.bounce()) {
                        // Crash and come straight back: the restarted node must remember its vote
                        List<String> up = sim.nodes.values().stream().filter(n -> n.up).map(n -> n.id).toList();
                        if (!up.isEmpty()) {
                            String id = up.get(events.nextInt(up.size()));
                            sim.crash(id);
                            sim.restart(id);
                        }
                    }
                    if (events.nextDouble() < w.crashLeader() && sim.leader() != null) {
                        sim.crash(sim.leader().id);
                    }
                    if (events.nextDouble() < w.restart()) {
                        List<String> down = sim.nodes.values().stream().filter(n -> !n.up).map(n -> n.id).toList();
                        if (!down.isEmpty()) sim.restart(down.get(events.nextInt(down.size())));
                    }
                    if (events.nextDouble() < w.partition()) {
                        Set<String> side = new HashSet<>();
                        for (String id : sim.ids) if (events.nextBoolean()) side.add(id);
                        sim.partition(side);
                    }
                    if (events.nextDouble() < w.heal()) {
                        sim.heal();
                    }
                    sim.step();
                }
                sim.healAndCheckConvergence(5000);
                totalAcknowledged += sim.acknowledgedCount();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("seed " + seed + " (" + size + " nodes): " + e.getMessage(), e);
            }
        }
        // Storms are about safety, so they only need some progress; normal weather needs plenty
        int expected = w == Weather.STORM ? runs : runs * 10;
        assertTrue(totalAcknowledged > expected, "the cluster made real progress despite the chaos: " + totalAcknowledged);
    }
}
