package com.leo.dfss.raft;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A deterministic simulated cluster for testing {@link RaftNode}: it owns time and the network,
 * so it can crash nodes (even halfway through a disk write), partition the network, and drop,
 * delay, duplicate and reorder messages, all reproducibly from one random seed. After every step
 * it checks Raft's safety properties.
 */
final class RaftSimulation {

    /** Network misbehaviour, as probabilities per message (delays in ticks). */
    record Faults(double drop, double duplicate, int minDelay, int maxDelay) {
        static final Faults NONE = new Faults(0, 0, 1, 1);
        static final Faults HOSTILE = new Faults(0.10, 0.05, 1, 8);
    }

    /** Thrown inside a node to simulate power loss. */
    static final class SimulatedCrash extends RuntimeException {
        SimulatedCrash() {
            super("simulated crash", null, false, false);
        }
    }

    /**
     * Wraps a node's storage. When armed, the node loses power during its Nth write: that write
     * either reaches the disk or doesn't, and the node dies before doing anything else.
     */
    static final class CrashingStorage implements RaftStorage {
        final RaftStorage disk;
        private final Random random;
        int writesUntilCrash = -1;

        CrashingStorage(RaftStorage disk, Random random) {
            this.disk = disk;
            this.random = random;
        }

        private void write(Runnable w) {
            if (writesUntilCrash > 0 && --writesUntilCrash == 0) {
                writesUntilCrash = -1;
                if (random.nextBoolean()) w.run();
                throw new SimulatedCrash();
            }
            w.run();
        }

        @Override public long currentTerm() { return disk.currentTerm(); }
        @Override public String votedFor() { return disk.votedFor(); }
        @Override public void saveTermAndVote(long term, String v) { write(() -> disk.saveTermAndVote(term, v)); }
        @Override public List<LogEntry> entries() { return disk.entries(); }
        @Override public void append(List<LogEntry> e) { write(() -> disk.append(e)); }
        @Override public void truncateFrom(long index) { write(() -> disk.truncateFrom(index)); }
        @Override public long snapshotIndex() { return disk.snapshotIndex(); }
        @Override public long snapshotTerm() { return disk.snapshotTerm(); }
        @Override public byte[] snapshotData() { return disk.snapshotData(); }
        @Override public void saveSnapshot(long i, long t, byte[] d, boolean k) { write(() -> disk.saveSnapshot(i, t, d, k)); }
        @Override public boolean catchingUp() { return disk.catchingUp(); }
        @Override public void setCatchingUp(boolean c) { write(() -> disk.setCatchingUp(c)); }
    }

    /**
     * A state machine that records what it applies. It fails loudly if any index is applied twice
     * or out of order, or if it is ever rolled back to an older snapshot. A "persistent" one
     * survives crashes and reports how far it got, like the coordinator's SQLite catalog.
     */
    static final class RecordingStateMachine implements StateMachine {
        final List<String> applied = new ArrayList<>(); // in order (no-ops are never applied)
        final Map<Long, String> byIndex = new LinkedHashMap<>();
        final boolean persistent;
        long lastIndex;

        RecordingStateMachine() {
            this(false);
        }

        RecordingStateMachine(boolean persistent) {
            this.persistent = persistent;
        }

        @Override
        public void apply(long index, byte[] command) {
            if (index <= lastIndex) {
                throw new AssertionError("index " + index + " applied again (already applied up to " + lastIndex + ")");
            }
            lastIndex = index;
            String c = new String(command, StandardCharsets.UTF_8);
            applied.add(c);
            byIndex.put(index, c);
        }

        @Override
        public byte[] snapshot() {
            StringBuilder sb = new StringBuilder("@").append(lastIndex).append('\n');
            for (Map.Entry<Long, String> e : byIndex.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public void restore(byte[] snapshot) {
            String[] lines = new String(snapshot, StandardCharsets.UTF_8).split("\n");
            long index = Long.parseLong(lines[0].substring(1));
            if (index < lastIndex) {
                throw new AssertionError("state machine rolled back from " + lastIndex + " to " + index);
            }
            applied.clear();
            byIndex.clear();
            for (int i = 1; i < lines.length; i++) {
                if (lines[i].isEmpty()) continue;
                int eq = lines[i].indexOf('=');
                byIndex.put(Long.parseLong(lines[i].substring(0, eq)), lines[i].substring(eq + 1));
                applied.add(lines[i].substring(eq + 1));
            }
            lastIndex = index;
        }

        @Override
        public long lastAppliedIndex() {
            return persistent ? lastIndex : 0; // a non-persistent one forgets everything on a crash
        }
    }

    final class SimNode {
        final String id;
        RaftStorage disk;
        CrashingStorage storage;
        RaftNode node;
        RecordingStateMachine sm;
        boolean up = true;
        long seenCommit;
        long seenApplied;

        SimNode(String id) {
            this.id = id;
            boot();
        }

        void boot() {
            if (fileRoot != null) {
                // Real files: a restart re-reads everything from disk
                if (disk instanceof FileRaftStorage f) f.close();
                disk = new FileRaftStorage(fileRoot.resolve(id), false); // formats and re-reading, not fsync
            } else if (disk == null) {
                disk = new MemoryRaftStorage(); // outlives the crash, playing the part of the disk
            }
            storage = new CrashingStorage(disk, new Random(random.nextLong()));
            if (!persistentStateMachines || sm == null) {
                sm = new RecordingStateMachine(persistentStateMachines);
            }
            node = new RaftNode(id, ids, storage, sm, new Random(random.nextLong()), settings);
            seenCommit = node.commitIndex();
            seenApplied = node.lastApplied();
        }
    }

    private record InFlight(long deliverAt, RaftMessage message) {
    }

    private record Proposal(String command, long index, CompletableFuture<Boolean> result) {
    }

    final Random random;
    final List<String> ids = new ArrayList<>();
    final Map<String, SimNode> nodes = new LinkedHashMap<>();
    final RaftNode.Settings settings;
    private final Path fileRoot;
    private final boolean persistentStateMachines;
    Faults faults = Faults.NONE;
    long time;
    long entriesSent;
    long snapshotPiecesSent;
    private final List<InFlight> network = new ArrayList<>();
    private final Set<String> cut = new HashSet<>(); // "a|b": no messages between a and b

    // Safety bookkeeping
    final Map<Long, String> leaderOfTerm = new HashMap<>();
    final Map<Long, String> committed = new HashMap<>(); // index -> command, as applied anywhere
    final Map<String, Long> acknowledged = new HashMap<>(); // command -> index, confirmed to its proposer
    final Map<String, Long> refused = new HashMap<>(); // command -> index, reported as never going to apply
    private final List<Proposal> proposals = new ArrayList<>();
    private int nextCommand;

    RaftSimulation(int size, long seed, RaftNode.Settings settings) {
        this(size, seed, settings, null, false);
    }

    /**
     * @param fileRoot                if not null, nodes use {@link FileRaftStorage} under it
     * @param persistentStateMachines whether state machines survive crashes (like the catalog)
     */
    RaftSimulation(int size, long seed, RaftNode.Settings settings, Path fileRoot, boolean persistentStateMachines) {
        this.random = new Random(seed);
        this.settings = settings;
        this.fileRoot = fileRoot;
        this.persistentStateMachines = persistentStateMachines;
        for (int i = 1; i <= size; i++) ids.add("n" + i);
        for (String id : ids) nodes.put(id, new SimNode(id));
    }

    // ------------------------------------------------------------------ driving

    void step() {
        time++;
        for (SimNode n : nodes.values()) {
            if (n.up) guarded(n, () -> n.node.tick());
        }
        collect();
        deliverDue();
        checkSafety();
        if (time % 25 == 0) checkLogMatching();
    }

    void run(int steps) {
        for (int i = 0; i < steps; i++) step();
    }

    /** Runs an action inside a node; a simulated power cut kills the node. */
    private void guarded(SimNode n, Runnable action) {
        try {
            action.run();
        } catch (SimulatedCrash c) {
            crash(n.id);
        }
    }

    /** Proposes a fresh command to whoever believes it is leader (if anyone is up and leading). */
    void proposeToLeader() {
        SimNode n = leader();
        if (n != null) propose(n);
    }

    /**
     * Proposes to a random node that believes it is leader, including a stale leader cut off in
     * a minority: its entries must never commit, and must be safely overwritten later.
     */
    void proposeToAnyLeader(Random r) {
        List<SimNode> leaders = nodes.values().stream()
                .filter(n -> n.up && n.node.role() == RaftNode.Role.LEADER).toList();
        if (!leaders.isEmpty()) propose(leaders.get(r.nextInt(leaders.size())));
    }

    private void propose(SimNode n) {
        String command = "c" + (nextCommand++);
        try {
            CompletableFuture<Boolean> f = n.node.propose(command.getBytes(StandardCharsets.UTF_8));
            proposals.add(new Proposal(command, n.node.lastLogIndex(), f));
        } catch (SimulatedCrash c) {
            crash(n.id);
        }
        collect();
    }

    private void collect() {
        for (SimNode n : nodes.values()) {
            if (!n.up) {
                n.node.drainOutbox();
                continue;
            }
            for (RaftMessage m : n.node.drainOutbox()) {
                if (m instanceof RaftMessage.AppendRequest a) entriesSent += a.entries().size();
                if (m instanceof RaftMessage.SnapshotRequest) snapshotPiecesSent++;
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
        Collections.shuffle(due, random); // reorder
        for (InFlight f : due) {
            RaftMessage m = f.message();
            SimNode target = nodes.get(m.to());
            if (target == null || !target.up || isCut(m.from(), m.to())) continue;
            guarded(target, () -> target.node.receive(m));
        }
        collect();
    }

    // ------------------------------------------------------------------ faults

    void crash(String id) {
        SimNode n = nodes.get(id);
        n.up = false; // volatile state is gone; the disk (and a persistent state machine) survive
        n.node.drainOutbox();
    }

    void restart(String id) {
        SimNode n = nodes.get(id);
        n.boot();
        n.up = true;
    }

    /**
     * The node's disk is destroyed: it restarts with empty storage (and an empty state machine),
     * marked as rejoining (as an operator does for a replacement).
     * Raft can't promise durability if a majority's disks are lost, but losing one must be safe.
     */
    void wipe(String id) {
        SimNode n = nodes.get(id);
        crash(id);
        if (fileRoot != null) {
            throw new UnsupportedOperationException("wipe is for in-memory runs");
        }
        n.disk = new MemoryRaftStorage();
        n.disk.setCatchingUp(true); // the operator says: this member rejoins after losing its data
        n.sm = null;
        restart(id);
    }

    /**
     * Only Raft's own storage is lost (term, vote, log, snapshot); the state machine, which
     * persists itself, survives. Nobody tells the node: it must notice and act as rejoining.
     */
    void loseRaftLog(String id) {
        SimNode n = nodes.get(id);
        crash(id);
        n.disk = new MemoryRaftStorage();
        restart(id);
    }

    /** The node will lose power during one of its next few disk writes. */
    void crashDuringAWrite(String id, int withinWrites) {
        nodes.get(id).storage.writesUntilCrash = withinWrites;
    }

    void partition(Set<String> side) {
        for (String a : ids) for (String b : ids) {
            if (side.contains(a) != side.contains(b)) cut.add(a + "|" + b);
        }
    }

    /** Cuts just the link between two nodes (both directions); everything else still works. */
    void cutLink(String a, String b) {
        cut.add(a + "|" + b);
        cut.add(b + "|" + a);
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
            // Commit and apply progress only move forwards
            if (n.node.commitIndex() < n.seenCommit || n.node.lastApplied() < n.seenApplied) {
                throw new AssertionError(n.id + " went backwards: commit " + n.seenCommit + "->" + n.node.commitIndex()
                        + ", applied " + n.seenApplied + "->" + n.node.lastApplied());
            }
            n.seenCommit = n.node.commitIndex();
            n.seenApplied = n.node.lastApplied();
            // State machine safety: everyone applies the same command at each index
            for (Map.Entry<Long, String> e : n.sm.byIndex.entrySet()) {
                String other = committed.putIfAbsent(e.getKey(), e.getValue());
                if (other != null && !other.equals(e.getValue())) {
                    throw new AssertionError("index " + e.getKey() + " applied as " + other + " on one node and "
                            + e.getValue() + " on " + n.id);
                }
            }
        }
        // Record outcomes reported to proposers
        for (Iterator<Proposal> it = proposals.iterator(); it.hasNext(); ) {
            Proposal p = it.next();
            if (!p.result().isDone()) continue;
            it.remove();
            if (p.result().isCompletedExceptionally()) continue; // "unknown" is always allowed
            if (p.result().join()) {
                acknowledged.putIfAbsent(p.command(), p.index());
            } else {
                refused.putIfAbsent(p.command(), p.index());
            }
        }
        // A command reported as failed must never be applied
        for (Map.Entry<String, Long> r : refused.entrySet()) {
            if (r.getKey().equals(committed.get(r.getValue()))) {
                throw new AssertionError("command " + r.getKey() + " was reported as failed but applied at " + r.getValue());
            }
        }
    }

    /**
     * Log matching: if two logs (on disk, crashed nodes included) hold an entry with the same index
     * and term, they are identical up to and including it.
     */
    private void checkLogMatching() {
        List<SimNode> all = new ArrayList<>(nodes.values());
        for (int i = 0; i < all.size(); i++) {
            Map<Long, LogEntry> a = byIndex(all.get(i).disk.entries());
            for (int j = i + 1; j < all.size(); j++) {
                Map<Long, LogEntry> b = byIndex(all.get(j).disk.entries());
                List<Long> common = new ArrayList<>(a.keySet());
                common.retainAll(b.keySet());
                common.sort(Collections.reverseOrder());
                boolean agreed = false;
                for (long idx : common) {
                    LogEntry x = a.get(idx), y = b.get(idx);
                    if (!agreed && x.term() == y.term()) agreed = true;
                    if (agreed && (x.term() != y.term() || !Arrays.equals(x.command(), y.command()))) {
                        throw new AssertionError("logs of " + all.get(i).id + " and " + all.get(j).id
                                + " agree at a later index but differ at " + idx);
                    }
                }
            }
        }
    }

    private static Map<Long, LogEntry> byIndex(List<LogEntry> entries) {
        Map<Long, LogEntry> m = new HashMap<>();
        for (LogEntry e : entries) m.put(e.index(), e);
        return m;
    }

    /**
     * Heals everything, restarts crashed nodes and runs until every node has applied the same
     * log, then checks that every acknowledged command is applied everywhere at its index.
     */
    void healAndCheckConvergence(int maxSteps) {
        heal();
        faults = Faults.NONE;
        for (SimNode n : nodes.values()) {
            if (!n.up) restart(n.id);
            n.storage.writesUntilCrash = -1;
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
        checkLogMatching();
        // Durability: every command confirmed to a client is applied everywhere, at its index
        for (Map.Entry<String, Long> a : acknowledged.entrySet()) {
            for (SimNode n : nodes.values()) {
                if (!a.getKey().equals(n.sm.byIndex.get(a.getValue()))) {
                    throw new AssertionError("acknowledged command " + a.getKey() + " (index " + a.getValue()
                            + ") lost on " + n.id + ", which has " + n.sm.byIndex.get(a.getValue()));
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

    /** Closes file-backed storage. */
    void close() {
        for (SimNode n : nodes.values()) {
            if (n.disk instanceof FileRaftStorage f) f.close();
        }
    }
}
