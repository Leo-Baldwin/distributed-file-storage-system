package com.leo.dfss.raft;

import com.leo.dfss.raft.RaftMessage.AppendRequest;
import com.leo.dfss.raft.RaftMessage.AppendResponse;
import com.leo.dfss.raft.RaftMessage.SnapshotRequest;
import com.leo.dfss.raft.RaftMessage.SnapshotResponse;
import com.leo.dfss.raft.RaftMessage.VoteRequest;
import com.leo.dfss.raft.RaftMessage.VoteResponse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * One member of a Raft group: the rules of the algorithm, with no clock and no network of its own.
 *
 * The owner drives it: {@link #tick()} when a unit of time passes, {@link #receive} when a message
 * arrives, {@link #propose} to add a command; it collects outgoing messages with
 * {@link #drainOutbox()}. Committed commands are applied to the {@link StateMachine} in order.
 * Keeping time and I/O outside makes the node deterministic, so a simulator can test it under
 * crashes, partitions and message loss with full control and reproducible runs.
 *
 * Follows the Raft paper (Ongaro &amp; Ousterhout, 2014), including two details that are easy to
 * miss: a leader only commits entries from its own term by counting replicas (it commits older
 * ones indirectly, via the no-op it appends on election), and a leader that loses contact with a
 * majority steps down ("check quorum") so a cut-off leader doesn't keep acting as one.
 *
 * Not thread-safe: the owner calls it from one thread (or synchronises).
 */
public final class RaftNode {

    public enum Role { FOLLOWER, CANDIDATE, LEADER }

    /**
     * Timing, in ticks.
     *
     * @param electionTimeoutMin a follower that hears no leader for a random time in
     *                           [min, max) starts an election
     * @param heartbeatInterval  how often a leader contacts followers (much less than min)
     * @param snapshotThreshold  compact the log once this many applied entries follow the snapshot
     * @param maxBatch           most entries sent in one AppendRequest
     */
    public record Settings(int electionTimeoutMin, int electionTimeoutMax, int heartbeatInterval,
                           int snapshotThreshold, int maxBatch) {
        public static final Settings DEFAULT = new Settings(10, 20, 2, 1000, 64);
    }

    private final String id;
    private final List<String> peers; // everyone else
    private final int clusterSize;
    private final RaftStorage storage;
    private final StateMachine stateMachine;
    private final Random random;
    private final Settings settings;

    // Persistent (mirrored in storage)
    private long currentTerm;
    private String votedFor;
    private final List<LogEntry> log = new ArrayList<>(); // entries after the snapshot
    private long snapshotIndex;
    private long snapshotTerm;

    // Volatile
    private Role role = Role.FOLLOWER;
    private String leaderId;
    private long commitIndex;
    private long lastApplied;
    private int electionElapsed;
    private int electionTimeout;
    private int heartbeatElapsed;
    private final Set<String> votes = new HashSet<>();
    private final Map<String, Long> nextIndex = new HashMap<>();
    private final Map<String, Long> matchIndex = new HashMap<>();
    private final Set<String> heardFromThisRound = new HashSet<>(); // check quorum
    private final List<RaftMessage> outbox = new ArrayList<>();
    private final Map<Long, Pending> pending = new HashMap<>();

    private record Pending(long term, CompletableFuture<Boolean> result) {
    }

    /**
     * @param members every member's ID, including this one
     */
    public RaftNode(String id, List<String> members, RaftStorage storage, StateMachine stateMachine,
                    Random random, Settings settings) {
        if (!members.contains(id)) {
            throw new IllegalArgumentException("members must include this node");
        }
        this.id = id;
        this.peers = members.stream().filter(m -> !m.equals(id)).toList();
        this.clusterSize = members.size();
        this.storage = storage;
        this.stateMachine = stateMachine;
        this.random = random;
        this.settings = settings;

        currentTerm = storage.currentTerm();
        votedFor = storage.votedFor();
        snapshotIndex = storage.snapshotIndex();
        snapshotTerm = storage.snapshotTerm();
        log.addAll(storage.entries());

        // The state machine may already hold some applied entries (it persists them itself), or
        // may need the snapshot to catch up
        long smApplied = stateMachine.lastAppliedIndex();
        if (snapshotIndex > smApplied && storage.snapshotData() != null) {
            stateMachine.restore(storage.snapshotData());
            smApplied = snapshotIndex;
        }
        lastApplied = Math.max(smApplied, 0);
        commitIndex = lastApplied; // anything applied was committed
        resetElectionTimer();
    }

    // ------------------------------------------------------------------ public API

    public String id() { return id; }
    public Role role() { return role; }
    public long currentTerm() { return currentTerm; }
    public String leaderId() { return leaderId; }
    public long commitIndex() { return commitIndex; }
    public long lastApplied() { return lastApplied; }
    public long lastLogIndex() { return log.isEmpty() ? snapshotIndex : log.get(log.size() - 1).index(); }
    public long snapshotIndex() { return snapshotIndex; }

    /** @return the messages produced since the last call */
    public List<RaftMessage> drainOutbox() {
        List<RaftMessage> out = new ArrayList<>(outbox);
        outbox.clear();
        return out;
    }

    /**
     * Adds a command to the log, if this node is the leader.
     *
     * @return a future completing true once the command is applied, false if it was overwritten
     * by another leader's entry (it will never apply), or exceptionally if its fate can't be
     * known here; null if this node isn't the leader
     */
    public CompletableFuture<Boolean> propose(byte[] command) {
        if (role != Role.LEADER) {
            return null;
        }
        LogEntry entry = new LogEntry(currentTerm, lastLogIndex() + 1, command);
        appendLocal(List.of(entry));
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        pending.put(entry.index(), new Pending(currentTerm, result));
        if (clusterSize == 1) {
            advanceCommitIndex();
        } else {
            for (String p : peers) sendAppend(p);
        }
        return result;
    }

    /** One unit of time passes. */
    public void tick() {
        if (role == Role.LEADER) {
            if (++heartbeatElapsed >= settings.heartbeatInterval()) {
                heartbeatElapsed = 0;
                for (String p : peers) sendAppend(p);
            }
            // Check quorum: a leader that hasn't heard from a majority for an election timeout
            // steps down, rather than carry on as a leader nobody follows
            if (++electionElapsed >= settings.electionTimeoutMin()) {
                electionElapsed = 0;
                if (heardFromThisRound.size() + 1 <= clusterSize / 2) {
                    becomeFollower(currentTerm, null);
                }
                heardFromThisRound.clear();
            }
        } else if (++electionElapsed >= electionTimeout) {
            startElection();
        }
    }

    /** A message arrived. Messages for another node, or from unknown senders, are ignored. */
    public void receive(RaftMessage m) {
        if (!id.equals(m.to()) || !peers.contains(m.from())) {
            return;
        }
        if (m.term() > currentTerm) {
            // Someone is ahead: whatever we were, we're now a follower in their term
            becomeFollower(m.term(), (m instanceof AppendRequest || m instanceof SnapshotRequest) ? m.from() : null);
        }
        switch (m) {
            case VoteRequest r -> onVoteRequest(r);
            case VoteResponse r -> onVoteResponse(r);
            case AppendRequest r -> onAppendRequest(r);
            case AppendResponse r -> onAppendResponse(r);
            case SnapshotRequest r -> onSnapshotRequest(r);
            case SnapshotResponse r -> onSnapshotResponse(r);
        }
    }

    // ------------------------------------------------------------------ roles

    private void becomeFollower(long term, String leader) {
        if (term > currentTerm) {
            currentTerm = term;
            votedFor = null;
            storage.saveTermAndVote(currentTerm, null);
        }
        role = Role.FOLLOWER;
        leaderId = leader;
        votes.clear();
        resetElectionTimer();
    }

    private void startElection() {
        role = Role.CANDIDATE;
        currentTerm++;
        votedFor = id;
        storage.saveTermAndVote(currentTerm, id); // durable before asking anyone
        leaderId = null;
        votes.clear();
        votes.add(id);
        resetElectionTimer();
        if (votes.size() > clusterSize / 2) {
            becomeLeader();
            return;
        }
        for (String p : peers) {
            outbox.add(new VoteRequest(currentTerm, id, p, lastLogIndex(), lastLogTerm()));
        }
    }

    private void becomeLeader() {
        role = Role.LEADER;
        leaderId = id;
        heartbeatElapsed = 0;
        electionElapsed = 0;
        heardFromThisRound.clear();
        for (String p : peers) {
            nextIndex.put(p, lastLogIndex() + 1);
            matchIndex.put(p, 0L);
        }
        // A no-op in our own term: committing it also commits every earlier entry (Raft §5.4.2)
        appendLocal(List.of(new LogEntry(currentTerm, lastLogIndex() + 1, null)));
        if (clusterSize == 1) {
            advanceCommitIndex();
        }
        for (String p : peers) sendAppend(p);
    }

    private void resetElectionTimer() {
        electionElapsed = 0;
        electionTimeout = settings.electionTimeoutMin()
                + random.nextInt(Math.max(1, settings.electionTimeoutMax() - settings.electionTimeoutMin()));
    }

    // ------------------------------------------------------------------ elections

    private void onVoteRequest(VoteRequest r) {
        boolean logOk = r.lastLogTerm() > lastLogTerm()
                || (r.lastLogTerm() == lastLogTerm() && r.lastLogIndex() >= lastLogIndex());
        boolean grant = r.term() == currentTerm && logOk && (votedFor == null || votedFor.equals(r.from()));
        if (grant) {
            votedFor = r.from();
            storage.saveTermAndVote(currentTerm, votedFor); // durable before replying
            resetElectionTimer();
        }
        outbox.add(new VoteResponse(currentTerm, id, r.from(), grant));
    }

    private void onVoteResponse(VoteResponse r) {
        if (role != Role.CANDIDATE || r.term() != currentTerm || !r.granted()) {
            return;
        }
        votes.add(r.from());
        if (votes.size() > clusterSize / 2) {
            becomeLeader();
        }
    }

    // ------------------------------------------------------------------ replication (follower)

    private void onAppendRequest(AppendRequest r) {
        if (r.term() < currentTerm) {
            outbox.add(new AppendResponse(currentTerm, id, r.from(), false, lastLogIndex()));
            return;
        }
        // A valid leader for our term
        if (role != Role.FOLLOWER) {
            becomeFollower(currentTerm, r.from());
        }
        leaderId = r.from();
        resetElectionTimer();

        long prevIndex = r.prevLogIndex();
        List<LogEntry> entries = r.entries();
        if (prevIndex < snapshotIndex) {
            // The start of this batch is already inside our snapshot (committed, so it matches):
            // skip the overlap
            int skip = (int) Math.min(entries.size(), snapshotIndex - prevIndex);
            entries = entries.subList(skip, entries.size());
            prevIndex = snapshotIndex;
            if (!entries.isEmpty() && entries.get(0).index() != snapshotIndex + 1) {
                outbox.add(new AppendResponse(currentTerm, id, r.from(), false, lastLogIndex()));
                return;
            }
        } else if (prevIndex > lastLogIndex() || termAt(prevIndex) != r.prevLogTerm()) {
            // We don't have the entry this batch follows on from: the leader must step back
            long hint = Math.min(lastLogIndex(), prevIndex - 1);
            outbox.add(new AppendResponse(currentTerm, id, r.from(), false, Math.max(hint, snapshotIndex)));
            return;
        }

        // Append, removing any conflicting suffix first (it was never committed)
        List<LogEntry> toAppend = new ArrayList<>();
        for (LogEntry e : entries) {
            if (!toAppend.isEmpty()) {
                toAppend.add(e);
            } else if (e.index() > lastLogIndex()) {
                toAppend.add(e);
            } else if (termAt(e.index()) != e.term()) {
                if (e.index() <= commitIndex) {
                    throw new IllegalStateException("leader tried to overwrite committed entry " + e.index());
                }
                truncateLocal(e.index());
                toAppend.add(e);
            }
            // else: we already have this exact entry
        }
        if (!toAppend.isEmpty()) {
            appendLocal(toAppend);
        }

        long lastNew = prevIndex + entries.size();
        if (r.leaderCommit() > commitIndex) {
            commitIndex = Math.min(r.leaderCommit(), lastNew);
            applyCommitted();
        }
        outbox.add(new AppendResponse(currentTerm, id, r.from(), true, lastNew));
    }

    private void onSnapshotRequest(SnapshotRequest r) {
        if (r.term() < currentTerm) {
            outbox.add(new SnapshotResponse(currentTerm, id, r.from(), lastLogIndex()));
            return;
        }
        if (role != Role.FOLLOWER) {
            becomeFollower(currentTerm, r.from());
        }
        leaderId = r.from();
        resetElectionTimer();

        if (r.lastIncludedIndex() <= commitIndex) {
            // We already have everything it covers
            outbox.add(new SnapshotResponse(currentTerm, id, r.from(), commitIndex));
            return;
        }
        // Keep our log's tail only if it continues exactly from the snapshot's last entry
        boolean keep = r.lastIncludedIndex() <= lastLogIndex() && r.lastIncludedIndex() > snapshotIndex
                && termAt(r.lastIncludedIndex()) == r.lastIncludedTerm();
        storage.saveSnapshot(r.lastIncludedIndex(), r.lastIncludedTerm(), r.data(), keep);
        if (keep) {
            log.removeIf(e -> e.index() <= r.lastIncludedIndex());
        } else {
            log.clear();
        }
        snapshotIndex = r.lastIncludedIndex();
        snapshotTerm = r.lastIncludedTerm();
        stateMachine.restore(r.data());
        // Proposals covered by the snapshot can't be checked individually any more
        pending.entrySet().removeIf(e -> {
            if (e.getKey() <= snapshotIndex) {
                e.getValue().result().completeExceptionally(new IllegalStateException("outcome unknown (snapshot installed)"));
                return true;
            }
            return false;
        });
        commitIndex = snapshotIndex;
        lastApplied = snapshotIndex;
        outbox.add(new SnapshotResponse(currentTerm, id, r.from(), snapshotIndex));
    }

    // ------------------------------------------------------------------ replication (leader)

    private void sendAppend(String peer) {
        long next = nextIndex.getOrDefault(peer, lastLogIndex() + 1);
        if (next <= snapshotIndex) {
            // The entries it needs are compacted away: send the snapshot instead
            outbox.add(new SnapshotRequest(currentTerm, id, peer, snapshotIndex, snapshotTerm, storage.snapshotData()));
            return;
        }
        long prevIndex = next - 1;
        List<LogEntry> batch = new ArrayList<>();
        for (long i = next; i <= lastLogIndex() && batch.size() < settings.maxBatch(); i++) {
            batch.add(entryAt(i));
        }
        outbox.add(new AppendRequest(currentTerm, id, peer, prevIndex, termAt(prevIndex), batch, commitIndex));
    }

    private void onAppendResponse(AppendResponse r) {
        if (role != Role.LEADER || r.term() != currentTerm) {
            return;
        }
        heardFromThisRound.add(r.from());
        if (r.success()) {
            if (r.matchIndex() > matchIndex.getOrDefault(r.from(), 0L)) {
                matchIndex.put(r.from(), r.matchIndex());
            }
            nextIndex.put(r.from(), Math.max(nextIndex.getOrDefault(r.from(), 1L), r.matchIndex() + 1));
            advanceCommitIndex();
            if (nextIndex.get(r.from()) <= lastLogIndex()) {
                sendAppend(r.from()); // more to send
            }
        } else {
            // Step back towards the follower's log, using its hint to skip ahead
            long next = Math.max(1, Math.min(nextIndex.getOrDefault(r.from(), 1L) - 1, r.matchIndex() + 1));
            nextIndex.put(r.from(), next);
            sendAppend(r.from());
        }
    }

    private void onSnapshotResponse(SnapshotResponse r) {
        if (role != Role.LEADER || r.term() != currentTerm) {
            return;
        }
        heardFromThisRound.add(r.from());
        if (r.matchIndex() > matchIndex.getOrDefault(r.from(), 0L)) {
            matchIndex.put(r.from(), r.matchIndex());
        }
        nextIndex.put(r.from(), Math.max(nextIndex.getOrDefault(r.from(), 1L), r.matchIndex() + 1));
        advanceCommitIndex();
    }

    /** The highest index stored on a majority, if it's from our own term, is committed. */
    private void advanceCommitIndex() {
        for (long n = lastLogIndex(); n > commitIndex; n--) {
            if (termAt(n) != currentTerm) {
                break; // only count replicas for our own term's entries (Raft §5.4.2)
            }
            int replicas = 1; // ourselves
            for (String p : peers) {
                if (matchIndex.getOrDefault(p, 0L) >= n) replicas++;
            }
            if (replicas > clusterSize / 2) {
                commitIndex = n;
                applyCommitted();
                return;
            }
        }
    }

    // ------------------------------------------------------------------ applying and compaction

    private void applyCommitted() {
        while (lastApplied < commitIndex) {
            lastApplied++;
            LogEntry e = entryAt(lastApplied);
            if (e.command() != null) {
                stateMachine.apply(e.index(), e.command());
            }
            Pending p = pending.remove(e.index());
            if (p != null) {
                p.result().complete(p.term() == e.term()); // false: another leader's entry took the slot
            }
        }
        if (lastApplied - snapshotIndex >= settings.snapshotThreshold()) {
            compact();
        }
    }

    private void compact() {
        long term = termAt(lastApplied);
        storage.saveSnapshot(lastApplied, term, stateMachine.snapshot(), true);
        long upTo = lastApplied;
        log.removeIf(e -> e.index() <= upTo);
        snapshotIndex = upTo;
        snapshotTerm = term;
    }

    // ------------------------------------------------------------------ log helpers

    private void appendLocal(List<LogEntry> entries) {
        storage.append(entries); // durable before we acknowledge or count ourselves
        log.addAll(entries);
    }

    private void truncateLocal(long fromIndex) {
        storage.truncateFrom(fromIndex);
        log.removeIf(e -> e.index() >= fromIndex);
        // Proposals in the removed range will never apply
        pending.entrySet().removeIf(e -> {
            if (e.getKey() >= fromIndex) {
                e.getValue().result().complete(false);
                return true;
            }
            return false;
        });
    }

    private LogEntry entryAt(long index) {
        return log.get((int) (index - snapshotIndex - 1));
    }

    private long termAt(long index) {
        if (index == 0) return 0;
        if (index == snapshotIndex) return snapshotTerm;
        if (index < snapshotIndex || index > lastLogIndex()) return -1;
        return entryAt(index).term();
    }

    private long lastLogTerm() {
        return termAt(lastLogIndex());
    }
}
