package com.leo.dfss.raft;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A deterministic simulated cluster for testing {@link RaftNode}: it owns time and the network,
 * so it can crash nodes, partition the network, and drop, delay, duplicate and reorder messages,
 * all reproducibly from one random seed. After every step it checks Raft's safety properties.
 */
final class RaftSimulation {

    /** Network misbehaviour, as probabilities per message (delays in ticks). */
    record Faults(double drop, double duplicate, int minDelay, int maxDelay) {
        static final Faults NONE = new Faults(0, 0, 1, 1);
        static final Faults HOSTILE = new Faults(0.10, 0.05, 1, 8);
    }

    /** A state machine that just records what it applies, in order. */
    static final class RecordingStateMachine implements StateMachine {
        final List<String> applied = new ArrayList<>(); // applied[i] = command at index i+1... (with no-ops skipped)
        final Map<Long, String> byIndex = new LinkedHashMap<>();

        @Override
        public void apply(long index, byte[] command) {
            String c = new String(command, StandardCharsets.UTF_8);
            applied.add(c);
            byIndex.put(index, c);
        }

        @Override
        public byte[] snapshot() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Long, String> e : byIndex.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void restore(byte[] snapshot) {
            applied.clear();
            byIndex.clear();
            for (String line : new String(snapshot, StandardCharsets.UTF_8).split("\n")) {
                if (line.isEmpty()) continue;
                int eq = line.indexOf('=');
                byIndex.put(Long.parseLong(line.substring(0, eq)), line.substring(eq + 1));
                applied.add(line.substring(eq + 1));
            }
        }

        @Override
        public long lastAppliedIndex() {
            return 0; // in memory only: forgets everything on a crash, like a cache
        }
    }

    final class SimNode {
        final String id;
        final MemoryRaftStorage disk = new MemoryRaftStorage();
        RaftNode node;
        RecordingStateMachine sm;
        boolean up = true;

        SimNode(String id) {
            this.id = id;
            boot();
        }

        void boot() {
            sm = new RecordingStateMachine();
            node = new RaftNode(id, ids, disk, sm, new Random(random.nextLong()), settings);
        }
    }

    private record InFlight(long deliverAt, RaftMessage message) {
    }

    final Random random;
    final List<String> ids = new ArrayList<>();
    final Map<String, SimNode> nodes = new LinkedHashMap<>();
    final RaftNode.Settings settings;
    Faults faults = Faults.NONE;
    long time;
    private final List<InFlight> network = new ArrayList<>();
    private final Set<String> cut = new HashSet<>(); // "a|b": no messages between a and b

    // Safety bookkeeping
    final Map<Long, String> leaderOfTerm = new HashMap<>();
    final Map<Long, String> committed = new HashMap<>(); // index -> command, as applied anywhere
    final Map<String, Long> acknowledged = new HashMap<>(); // command -> index, confirmed to its proposer
    private final List<Proposal> proposals = new ArrayList<>();
    private int nextCommand;

    private record Proposal(String command, long index, CompletableFuture<Boolean> result) {
    }

    RaftSimulation(int size, long seed, RaftNode.Settings settings) {
        this.random = new Random(seed);
        this.settings = settings;
        for (int i = 1; i <= size; i++) ids.add("n" + i);
        for (String id : ids) nodes.put(id, new SimNode(id));
    }

    // ------------------------------------------------------------------ driving

    void step() {
        time++;
        for (SimNode n : nodes.values()) {
            if (n.up) n.node.tick();
        }
        collect();
        deliverDue();
        checkSafety();
    }

    void run(int steps) {
        for (int i = 0; i < steps; i++) step();
    }

    /** Proposes a fresh command to whoever believes it is leader (if anyone is up and leading). */
    void proposeToLeader() {
        for (SimNode n : nodes.values()) {
            if (n.up && n.node.role() == RaftNode.Role.LEADER) {
                String command = "c" + (nextCommand++);
                CompletableFuture<Boolean> f = n.node.propose(command.getBytes(StandardCharsets.UTF_8));
                proposals.add(new Proposal(command, n.node.lastLogIndex(), f));
                collect();
                return;
            }
        }
    }

    /**
     * Proposes to a random node that believes it is leader, including a stale leader cut off in
     * a minority: its entries must never commit, and must be safely overwritten later.
     */
    void proposeToAnyLeader(Random r) {
        List<SimNode> leaders = nodes.values().stream()
                .filter(n -> n.up && n.node.role() == RaftNode.Role.LEADER).toList();
        if (leaders.isEmpty()) return;
        SimNode n = leaders.get(r.nextInt(leaders.size()));
        String command = "c" + (nextCommand++);
        CompletableFuture<Boolean> f = n.node.propose(command.getBytes(StandardCharsets.UTF_8));
        proposals.add(new Proposal(command, n.node.lastLogIndex(), f));
        collect();
    }

    private void collect() {
        for (SimNode n : nodes.values()) {
            if (!n.up) {
                n.node.drainOutbox();
                continue;
            }
            for (RaftMessage m : n.node.drainOutbox()) {
                if (random.nextDouble() < faults.drop()) continue;
                int copies = random.nextDouble() < faults.duplicate() ? 2 : 1;
                for (int c = 0; c < copies; c++) {
                    long delay = faults.minDelay() + random.nextInt(Math.max(1, faults.maxDelay() - faults.minDelay() + 1));
                    network.add(new InFlight(time + delay, m));
                }
            }
        }
    }

    private void deliverDue() {
        List<InFlight> due = new ArrayList<>();
        network.removeIf(f -> {
            if (f.deliverAt() <= time) {
                due.add(f);
                return true;
            }
            return false;
        });
        java.util.Collections.shuffle(due, random); // reorder
        for (InFlight f : due) {
            RaftMessage m = f.message();
            SimNode target = nodes.get(m.to());
            if (target == null || !target.up || isCut(m.from(), m.to())) continue;
            target.node.receive(m);
        }
        collect();
    }

    // ------------------------------------------------------------------ faults

    void crash(String id) {
        SimNode n = nodes.get(id);
        n.up = false; // volatile state is gone; n.disk survives
    }

    void restart(String id) {
        SimNode n = nodes.get(id);
        n.boot();
        n.up = true;
    }

    void partition(Set<String> side) {
        for (String a : ids) for (String b : ids) {
            if (side.contains(a) != side.contains(b)) cut.add(a + "|" + b);
        }
    }

    void heal() {
        cut.clear();
    }

    private boolean isCut(String a, String b) {
        return cut.contains(a + "|" + b);
    }

    // ------------------------------------------------------------------ checks

    private void checkSafety() {
        for (SimNode n : nodes.values()) {
            if (!n.up) continue;
            // Election safety: at most one leader per term
            if (n.node.role() == RaftNode.Role.LEADER) {
                String previous = leaderOfTerm.putIfAbsent(n.node.currentTerm(), n.id);
                if (previous != null && !previous.equals(n.id)) {
                    throw new AssertionError("two leaders in term " + n.node.currentTerm() + ": " + previous + " and " + n.id);
                }
            }
            // State machine safety: everyone applies the same command at each index
            for (Map.Entry<Long, String> e : n.sm.byIndex.entrySet()) {
                String other = committed.putIfAbsent(e.getKey(), e.getValue());
                if (other != null && !other.equals(e.getValue())) {
                    throw new AssertionError("index " + e.getKey() + " applied as " + other + " on one node and "
                            + e.getValue() + " on " + n.id);
                }
            }
        }
        // Record proposals confirmed to their proposer
        for (Proposal p : proposals) {
            if (p.result().isDone() && !p.result().isCompletedExceptionally() && p.result().join()) {
                acknowledged.putIfAbsent(p.command(), p.index());
            }
        }
    }

    /**
     * Heals everything, restarts crashed nodes and runs until every node has applied the same
     * log, then checks that every acknowledged command is in it.
     */
    void healAndCheckConvergence(int maxSteps) {
        heal();
        faults = Faults.NONE;
        for (SimNode n : nodes.values()) {
            if (!n.up) restart(n.id);
        }
        // Give the eventual leader something of its own term to commit, so all prior entries commit
        for (int i = 0; i < maxSteps; i++) {
            step();
            if (i % 20 == 0) proposeToLeader();
            if (converged()) break;
        }
        if (!converged()) {
            StringBuilder sb = new StringBuilder("cluster did not converge:");
            for (SimNode n : nodes.values()) {
                sb.append(' ').append(n.id).append("[").append(n.node.role()).append(" t").append(n.node.currentTerm())
                        .append(" applied ").append(n.node.lastApplied()).append(" log ").append(n.node.lastLogIndex()).append(']');
            }
            throw new AssertionError(sb.toString());
        }
        // Durability: every command confirmed to a client is applied everywhere, where it was confirmed
        for (Map.Entry<String, Long> a : acknowledged.entrySet()) {
            for (SimNode n : nodes.values()) {
                String atIndex = n.sm.byIndex.get(a.getValue());
                if (!a.getKey().equals(atIndex) && !n.sm.applied.contains(a.getKey())) {
                    throw new AssertionError("acknowledged command " + a.getKey() + " lost on " + n.id);
                }
            }
        }
    }

    private boolean converged() {
        long leaders = nodes.values().stream().filter(n -> n.node.role() == RaftNode.Role.LEADER).count();
        if (leaders != 1) return false;
        long applied = -1;
        for (SimNode n : nodes.values()) {
            if (applied == -1) applied = n.node.lastApplied();
            if (n.node.lastApplied() != applied || n.node.lastApplied() != n.node.lastLogIndex()) return false;
        }
        return applied > 0;
    }

    SimNode leader() {
        return nodes.values().stream().filter(n -> n.up && n.node.role() == RaftNode.Role.LEADER).findFirst().orElse(null);
    }

    int acknowledgedCount() {
        return acknowledged.size();
    }
}
