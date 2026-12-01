package com.leo.dfss.raft;

import com.leo.dfss.raft.RaftMessage.AppendRequest;
import com.leo.dfss.raft.RaftMessage.AppendResponse;
import com.leo.dfss.raft.RaftMessage.SnapshotRequest;
import com.leo.dfss.raft.RaftMessage.SnapshotResponse;
import com.leo.dfss.raft.RaftMessage.VoteRequest;
import com.leo.dfss.raft.RaftMessage.VoteResponse;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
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
 * Follows the Raft paper (Ongaro &amp; Ousterhout, 2014) and Ongaro's thesis, including:
 * <ul>
 *   <li>a leader only commits entries from its own term by counting replicas, committing older
 *       ones indirectly via the no-op it appends on election (§5.4.2);</li>
 *   <li>"check quorum": a leader that loses contact with a majority steps down;</li>
 *   <li>pre-vote and leader stickiness (thesis §9.6): a node first asks whether it could win,
 *       and nodes that recently heard from a leader say no, so a node returning from a network
 *       split can't depose a working leader;</li>
 *   <li>snapshots sent in pieces, one transfer at a time per follower;</li>
 *   <li>pipelined replication: once a follower is known to be in step, each entry is sent to it
 *       once, rather than everything unacknowledged being resent on every heartbeat.</li>
 * </ul>
 *
 * Not thread-safe: the owner calls it from one thread (or synchronises).
 */
public final class RaftNode {

    public enum Role { FOLLOWER, PRE_CANDIDATE, CANDIDATE, LEADER }

    /**
     * Most command bytes in one AppendRequest (one larger entry still goes alone), so a batch fits
     * the transport's 16 MiB message limit.
     */
    public static final int MAX_APPEND_BYTES = 4 << 20;

    /**
     * Timing, in ticks, and sizes.
     *
     * @param electionTimeoutMin a follower that hears no leader for a random time in
     *                           [min, max) starts an election
     * @param heartbeatInterval  how often a leader contacts followers (much less than min)
     * @param snapshotThreshold  compact the log once this many applied entries follow the snapshot
     * @param maxBatch           most entries sent in one AppendRequest
     * @param snapshotChunkBytes most snapshot bytes sent in one SnapshotRequest
     */
    public record Settings(int electionTimeoutMin, int electionTimeoutMax, int heartbeatInterval,
                           int snapshotThreshold, int maxBatch, int snapshotChunkBytes) {
        public static final Settings DEFAULT = new Settings(10, 20, 2, 1000, 64, 1 << 20);

        public Settings(int electionTimeoutMin, int electionTimeoutMax, int heartbeatInterval,
                        int snapshotThreshold, int maxBatch) {
            this(electionTimeoutMin, electionTimeoutMax, heartbeatInterval, snapshotThreshold, maxBatch, 1 << 20);
        }
    }

    /** What a leader knows about one follower. */
    private static final class Progress {
        long next;                // next index to send
        long match;               // highest index known to be in the follower's log
        boolean probing = true;   // unsure where the logs diverge: one batch at a time until an answer
        boolean probeOutstanding;
        long waitingSince;        // tick since which sent entries have gone unacknowledged
        // A snapshot being sent (kept even if we compact again meanwhile, so it can finish)
        byte[] snapData;
        long snapIndex;
        long snapTerm;
        long snapOffset;
        long snapSentAt;
    }

    private record Pending(long term, CompletableFuture<Boolean> result) {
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
    private boolean catchingUp; // see RaftStorage#catchingUp

    // Volatile
    private long now; // ticks since start
    private Role role = Role.FOLLOWER;
    private String leaderId;
    private long commitIndex;
    private long lastApplied;
    private int electionElapsed;
    private int electionTimeout;
    private int heartbeatElapsed;
    private long termStartIndex; // index of the no-op we appended on becoming leader
    private final Set<String> votes = new HashSet<>();
    private final Map<String, Progress> progress = new HashMap<>();
    private final Set<String> heardFromThisRound = new HashSet<>(); // check quorum
    private final List<RaftMessage> outbox = new ArrayList<>();
    private final Map<Long, Pending> pending = new HashMap<>();
    // A snapshot being received
    private ByteArrayOutputStream incoming;
    private long incomingIndex;
    private long incomingTerm;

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

        // Set by the owner for a member that lost its disk and rejoins an existing group (it can't
        // tell that apart from a brand-new member by itself, and a brand-new group must be able to
        // elect its first leader): until a leader has given it everything committed so far, it can't
        // tell whether a candidate is missing confirmed changes, so it only votes for empty logs.
        // The state machine has applied entries but Raft's own storage is empty: Raft's directory
        // was lost (with our term and vote), which a brand-new member can never look like. So we
        // must not vote for non-empty logs until caught up, exactly as after a --rejoin.
        boolean raftStorageEmpty = currentTerm == 0 && votedFor == null && log.isEmpty() && snapshotIndex == 0;
        if (raftStorageEmpty && clusterSize > 1 && stateMachine.lastAppliedIndex() > 0 && !storage.catchingUp()) {
            storage.setCatchingUp(true);
        }
        catchingUp = storage.catchingUp();

        // The state machine may already hold some applied entries (it persists them itself), or
        // may need the snapshot to catch up
        long smApplied = stateMachine.lastAppliedIndex();
        if (snapshotIndex > smApplied && storage.snapshotData() != null) {
            stateMachine.restore(storage.snapshotData());
            smApplied = snapshotIndex;
        }
        lastApplied = Math.max(smApplied, 0);
        if (lastApplied > lastLogIndex()) {
            // The state machine kept more than the log did (e.g. the log's directory was lost):
            // treat its contents as a snapshot of everything up to there. Its term is unknown, so 0:
            // such a member can't win an election against one with a real history, and a leader
            // whose log differs here will replace it with a snapshot of its own.
            storage.saveSnapshot(lastApplied, 0, stateMachine.snapshot(), false);
            log.clear();
            snapshotIndex = lastApplied;
            snapshotTerm = 0;
        }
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

    /**
     * @return true if this node is leader and has applied its own first entry of the term, so its
     * state machine holds every committed change: safe to serve reads and act on the state
     */
    public boolean isLeaderReady() {
        return role == Role.LEADER && lastApplied >= termStartIndex;
    }

    /** @return the messages produced since the last call */
    public List<RaftMessage> drainOutbox() {
        List<RaftMessage> out = new ArrayList<>(outbox);
        outbox.clear();
        return out;
    }

    /**
     * Adds a command to the log, if this node is the leader.
     *
     * @return a future completing true once the command is applied, false once a different entry
     * is applied at its position (so it never will be), or exceptionally if its fate can't be
     * known here (e.g. a snapshot covered its position); null if this node isn't the leader.
     * Being overwritten in this node's log proves nothing (another node may still hold and
     * commit it), so the outcome waits until its position is applied.
     */
    public CompletableFuture<Boolean> propose(byte[] command) {
        if (role != Role.LEADER) {
            return null;
        }
        LogEntry entry = new LogEntry(currentTerm, lastLogIndex() + 1, command);
        appendLocal(List.of(entry));
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        Pending replaced = pending.put(entry.index(), new Pending(currentTerm, result));
        if (replaced != null) {
            // An earlier proposal for this position was overwritten here, but could still commit elsewhere
            replaced.result().completeExceptionally(new IllegalStateException("outcome unknown (superseded locally)"));
        }
        if (clusterSize == 1) {
            advanceCommitIndex();
        } else {
            for (String p : peers) replicate(p, false);
        }
        return result;
    }

    /** One unit of time passes. */
    public void tick() {
        now++;
        if (role == Role.LEADER) {
            if (++heartbeatElapsed >= settings.heartbeatInterval()) {
                heartbeatElapsed = 0;
                for (String p : peers) replicate(p, true);
            }
            // Check quorum: a leader that hasn't heard from a majority for an election timeout
            // steps down, rather than carry on as a leader nobody follows
            if (++electionElapsed >= settings.electionTimeoutMin()) {
                electionElapsed = 0;
                if (heardFromThisRound.size() + 1 <= clusterSize / 2) {
                    becomeFollower(currentTerm, null);
                    resetElectionTimer();
                }
                heardFromThisRound.clear();
            }
        } else if (++electionElapsed >= electionTimeout) {
            startPreVote();
        }
    }

    /** A message arrived. Messages for another node, or from unknown senders, are ignored. */
    public void receive(RaftMessage m) {
        if (!id.equals(m.to()) || !peers.contains(m.from())) {
            return;
        }
        if (m instanceof VoteRequest vr && vr.term() > currentTerm && inLease()) {
            // We heard from a working leader moments ago: whoever is asking is out of touch, so
            // don't let them pull our term up (that would depose the leader). Refuse pre-votes.
            if (vr.preVote()) outbox.add(new VoteResponse(currentTerm, id, vr.from(), false, true));
            return;
        }
        boolean prospective = (m instanceof VoteRequest q && q.preVote())
                || (m instanceof VoteResponse a && a.preVote() && a.granted());
        if (m.term() > currentTerm && !prospective) {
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

    /** The election timer is deliberately not reset here: only granting a vote or hearing from a leader resets it. */
    private void becomeFollower(long term, String leader) {
        if (term > currentTerm) {
            currentTerm = term;
            votedFor = null;
            storage.saveTermAndVote(currentTerm, null);
        }
        role = Role.FOLLOWER;
        leaderId = leader;
        votes.clear();
    }

    /** True if we heard from a leader within the minimum election timeout (or are the leader). */
    private boolean inLease() {
        return leaderId != null && electionElapsed < settings.electionTimeoutMin();
    }

    /** Asks "would you vote for me?" without changing anyone's term. */
    private void startPreVote() {
        role = Role.PRE_CANDIDATE;
        leaderId = null;
        votes.clear();
        votes.add(id);
        resetElectionTimer();
        if (votes.size() > clusterSize / 2) {
            startElection();
            return;
        }
        for (String p : peers) {
            outbox.add(new VoteRequest(currentTerm + 1, id, p, lastLogIndex(), lastLogTerm(), true));
        }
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
            outbox.add(new VoteRequest(currentTerm, id, p, lastLogIndex(), lastLogTerm(), false));
        }
    }

    private void becomeLeader() {
        role = Role.LEADER;
        leaderId = id;
        heartbeatElapsed = 0;
        electionElapsed = 0;
        heardFromThisRound.clear();
        incoming = null;
        progress.clear();
        for (String p : peers) {
            Progress ps = new Progress();
            ps.next = lastLogIndex() + 1;
            ps.waitingSince = now;
            progress.put(p, ps);
        }
        // A no-op in our own term: committing it also commits every earlier entry (Raft §5.4.2)
        termStartIndex = lastLogIndex() + 1;
        appendLocal(List.of(new LogEntry(currentTerm, termStartIndex, null)));
        if (clusterSize == 1) {
            advanceCommitIndex();
        }
        for (String p : peers) replicate(p, false);
    }

    private void resetElectionTimer() {
        electionElapsed = 0;
        electionTimeout = settings.electionTimeoutMin()
                + random.nextInt(Math.max(1, settings.electionTimeoutMax() - settings.electionTimeoutMin()));
    }

    // ------------------------------------------------------------------ elections

    private boolean candidateLogIsUpToDate(long lastIndex, long lastTerm) {
        return lastTerm > lastLogTerm() || (lastTerm == lastLogTerm() && lastIndex >= lastLogIndex());
    }

    private void onVoteRequest(VoteRequest r) {
        boolean logOk = candidateLogIsUpToDate(r.lastLogIndex(), r.lastLogTerm())
                && (!catchingUp || r.lastLogIndex() == 0);
        if (r.preVote()) {
            // Changes nothing here: just "you could win, as far as I'm concerned"
            boolean grant = r.term() > currentTerm && logOk && !inLease();
            outbox.add(new VoteResponse(grant ? r.term() : currentTerm, id, r.from(), grant, true));
            return;
        }
        boolean grant = r.term() == currentTerm && logOk && (votedFor == null || votedFor.equals(r.from()));
        if (grant) {
            votedFor = r.from();
            storage.saveTermAndVote(currentTerm, votedFor); // durable before replying
            resetElectionTimer();
        }
        outbox.add(new VoteResponse(currentTerm, id, r.from(), grant, false));
    }

    private void onVoteResponse(VoteResponse r) {
        if (r.preVote()) {
            if (role != Role.PRE_CANDIDATE || r.term() != currentTerm + 1 || !r.granted()) {
                return;
            }
            votes.add(r.from());
            if (votes.size() > clusterSize / 2) {
                startElection();
            }
            return;
        }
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
            outbox.add(new AppendResponse(currentTerm, id, r.from(), false, lastLogIndex(), r.prevLogIndex()));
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
        if (prevIndex <= snapshotIndex) {
            // The start of this batch is already inside our snapshot, or follows straight on from
            // it. Everything up to the snapshot is committed, so it matches the leader's log (even
            // if we don't know the snapshot's real term): skip the overlap
            int skip = (int) Math.min(entries.size(), snapshotIndex - prevIndex);
            entries = entries.subList(skip, entries.size());
            prevIndex = snapshotIndex;
            if (!entries.isEmpty() && entries.get(0).index() != snapshotIndex + 1) {
                outbox.add(new AppendResponse(currentTerm, id, r.from(), false, lastLogIndex(), r.prevLogIndex()));
                return;
            }
        } else if (prevIndex > lastLogIndex() || termAt(prevIndex) != r.prevLogTerm()) {
            // We don't have the entry this batch follows on from: the leader must step back
            long hint = Math.min(lastLogIndex(), prevIndex - 1);
            outbox.add(new AppendResponse(currentTerm, id, r.from(), false, Math.max(hint, snapshotIndex),
                    r.prevLogIndex()));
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
        long newCommit = Math.min(r.leaderCommit(), lastNew);
        if (newCommit > commitIndex) { // never backwards: a stale or small batch can't undo commits
            commitIndex = newCommit;
            applyCommitted();
        }
        // The leader's commit index counts only once it has committed an entry of its own term
        // (its no-op): then a majority backs it, and it isn't a deposed leader that doesn't know yet
        if (catchingUp && commitIndex >= r.leaderCommit() && termAt(commitIndex) == r.term()) {
            catchingUp = false; // we now hold everything the leader had committed
            storage.setCatchingUp(false);
        }
        outbox.add(new AppendResponse(currentTerm, id, r.from(), true, lastNew, 0));
    }

    private void onSnapshotRequest(SnapshotRequest r) {
        if (r.term() < currentTerm) {
            outbox.add(new SnapshotResponse(currentTerm, id, r.from(), r.lastIncludedIndex(), 0, 0));
            return;
        }
        if (role != Role.FOLLOWER) {
            becomeFollower(currentTerm, r.from());
        }
        leaderId = r.from();
        resetElectionTimer();

        long have = Math.max(commitIndex, lastApplied);
        if (r.lastIncludedIndex() <= have) {
            // We already have everything it covers (a late or duplicate piece): never roll back
            replySnapshot(r, 0, have);
            return;
        }
        boolean sameTransfer = incoming != null && incomingIndex == r.lastIncludedIndex()
                && incomingTerm == r.lastIncludedTerm();
        if (!sameTransfer) {
            if (r.offset() != 0) {
                replySnapshot(r, 0, have); // ask for it from the start
                return;
            }
            incoming = new ByteArrayOutputStream();
            incomingIndex = r.lastIncludedIndex();
            incomingTerm = r.lastIncludedTerm();
        }
        if (r.offset() != incoming.size()) {
            replySnapshot(r, incoming.size(), have); // a duplicate or a gap: say where we are
            return;
        }
        incoming.writeBytes(r.data());
        if (!r.done()) {
            replySnapshot(r, incoming.size(), have);
            return;
        }
        byte[] data = incoming.toByteArray();
        incoming = null;
        installSnapshot(r.lastIncludedIndex(), r.lastIncludedTerm(), data);
        replySnapshot(r, data.length, snapshotIndex);
    }

    private void replySnapshot(SnapshotRequest r, long nextOffset, long match) {
        outbox.add(new SnapshotResponse(currentTerm, id, r.from(), r.lastIncludedIndex(), nextOffset, match));
    }

    private void installSnapshot(long index, long term, byte[] data) {
        // Keep our log's tail only if it continues exactly from the snapshot's last entry
        boolean keep = index <= lastLogIndex() && index > snapshotIndex && termAt(index) == term;
        storage.saveSnapshot(index, term, data, keep);
        if (keep) {
            log.removeIf(e -> e.index() <= index);
        } else {
            log.clear();
        }
        snapshotIndex = index;
        snapshotTerm = term;
        stateMachine.restore(data);
        // Proposals covered by the snapshot can't be checked individually any more
        pending.entrySet().removeIf(e -> {
            if (e.getKey() <= index) {
                e.getValue().result().completeExceptionally(new IllegalStateException("outcome unknown (snapshot installed)"));
                return true;
            }
            return false;
        });
        commitIndex = index;
        lastApplied = index;
    }

    // ------------------------------------------------------------------ replication (leader)

    /**
     * Sends a follower what it needs next. While probing (after an election or a rejection) one
     * batch at a time, resent on heartbeats. Once in step, each entry is sent once and the
     * follower's acknowledgements say how far it got; if they stop advancing for an election
     * timeout, something was lost and we go back to probing from what it confirmed.
     */
    private void replicate(String peer, boolean heartbeat) {
        Progress ps = progress.get(peer);
        if (ps.snapData != null || ps.next <= snapshotIndex) {
            sendSnapshotChunk(peer, ps, false);
            return;
        }
        if (ps.probing) {
            if (ps.probeOutstanding && !heartbeat) {
                return; // wait for the answer (or the next heartbeat to resend)
            }
            sendEntries(peer, ps.next);
            ps.probeOutstanding = true;
            return;
        }
        if (ps.match < ps.next - 1 && now - ps.waitingSince >= settings.electionTimeoutMin()) {
            ps.probing = true;
            ps.probeOutstanding = false;
            ps.next = ps.match + 1;
            ps.waitingSince = now;
            replicate(peer, true);
            return;
        }
        if (ps.next <= lastLogIndex()) {
            if (ps.match >= ps.next - 1) {
                ps.waitingSince = now; // starting to wait from a fully acknowledged state
            }
            ps.next = sendEntries(peer, ps.next) + 1;
        } else if (heartbeat) {
            // Nothing new: an empty append anchored at what it confirmed carries our commit index
            outbox.add(new AppendRequest(currentTerm, id, peer, ps.match, termAt(ps.match), List.of(), commitIndex));
        }
    }

    /** @return the last index sent */
    private long sendEntries(String peer, long from) {
        List<LogEntry> batch = new ArrayList<>();
        long bytes = 0;
        for (long i = from; i <= lastLogIndex() && batch.size() < settings.maxBatch(); i++) {
            LogEntry e = entryAt(i);
            long size = e.command() == null ? 0 : e.command().length;
            if (!batch.isEmpty() && bytes + size > MAX_APPEND_BYTES) {
                break;
            }
            batch.add(e);
            bytes += size;
        }
        outbox.add(new AppendRequest(currentTerm, id, peer, from - 1, termAt(from - 1), batch, commitIndex));
        return from - 1 + batch.size();
    }

    private void sendSnapshotChunk(String peer, Progress ps, boolean force) {
        if (ps.snapData == null) {
            ps.snapData = storage.snapshotData();
            ps.snapIndex = snapshotIndex;
            ps.snapTerm = snapshotTerm;
            ps.snapOffset = 0;
            force = true;
        }
        int retryAfter = Math.max(settings.heartbeatInterval() * 2, settings.electionTimeoutMin() / 2);
        if (!force && now - ps.snapSentAt < retryAfter) {
            return; // a piece is on its way
        }
        int from = (int) Math.min(ps.snapOffset, ps.snapData.length);
        int to = Math.min(ps.snapData.length, from + settings.snapshotChunkBytes());
        outbox.add(new SnapshotRequest(currentTerm, id, peer, ps.snapIndex, ps.snapTerm, from,
                Arrays.copyOfRange(ps.snapData, from, to), to == ps.snapData.length));
        ps.snapSentAt = now;
    }

    private void onAppendResponse(AppendResponse r) {
        if (role != Role.LEADER || r.term() != currentTerm) {
            return;
        }
        heardFromThisRound.add(r.from());
        Progress ps = progress.get(r.from());
        if (r.success()) {
            ps.probeOutstanding = false;
            if (r.matchIndex() > ps.match) {
                ps.match = r.matchIndex();
                ps.waitingSince = now;
            }
            if (ps.probing) {
                ps.probing = false; // found where we agree: switch to sending each entry once
                ps.waitingSince = now;
            }
            ps.next = Math.max(ps.next, ps.match + 1);
            advanceCommitIndex();
            if (ps.next <= lastLogIndex()) {
                replicate(r.from(), false);
            }
            return;
        }
        if (r.rejectedPrev() >= ps.match && r.matchIndex() < ps.match) {
            // A reply to a current request saying its log is now shorter than what it confirmed
            // before: it lost its data. Start again from what it actually has.
            ps.match = r.matchIndex();
            ps.next = r.matchIndex() + 1;
            ps.probing = true;
            ps.probeOutstanding = false;
            ps.waitingSince = now;
            replicate(r.from(), false);
            return;
        }
        if (r.rejectedPrev() <= ps.match || (ps.probing && r.rejectedPrev() != ps.next - 1)) {
            return; // an answer to an old request
        }
        // Step back towards the follower's log, using its hint to skip ahead
        ps.next = Math.max(ps.match + 1, Math.min(r.rejectedPrev(), r.matchIndex() + 1));
        ps.probing = true;
        ps.probeOutstanding = false;
        ps.waitingSince = now;
        replicate(r.from(), false);
    }

    private void onSnapshotResponse(SnapshotResponse r) {
        if (role != Role.LEADER || r.term() != currentTerm) {
            return;
        }
        heardFromThisRound.add(r.from());
        Progress ps = progress.get(r.from());
        if (r.matchIndex() > ps.match) {
            ps.match = r.matchIndex();
            ps.waitingSince = now;
        }
        ps.next = Math.max(ps.next, ps.match + 1);
        if (ps.snapData != null && ps.match >= ps.snapIndex) {
            ps.snapData = null; // installed (or no longer needed)
            ps.probing = false;
            ps.probeOutstanding = false;
        }
        advanceCommitIndex();
        if (ps.snapData != null) {
            if (r.lastIncludedIndex() == ps.snapIndex) {
                if (r.nextOffset() > ps.snapOffset) {
                    ps.snapOffset = r.nextOffset();
                    sendSnapshotChunk(r.from(), ps, true); // progress: send the next piece now
                } else if (r.nextOffset() < ps.snapOffset) {
                    ps.snapOffset = r.nextOffset(); // it lost pieces (e.g. restarted): resend on the retry timer
                }
            }
        } else if (ps.next <= lastLogIndex()) {
            replicate(r.from(), false);
        }
    }

    /** The highest index stored on a majority, if it's from our own term, is committed. */
    private void advanceCommitIndex() {
        for (long n = lastLogIndex(); n > commitIndex; n--) {
            if (termAt(n) != currentTerm) {
                break; // only count replicas for our own term's entries (Raft §5.4.2)
            }
            int replicas = 1; // ourselves
            for (String p : peers) {
                Progress ps = progress.get(p);
                if (ps != null && ps.match >= n) replicas++;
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
            LogEntry e = entryAt(lastApplied + 1);
            if (e.command() != null) {
                stateMachine.apply(e.index(), e.command()); // if this throws, lastApplied hasn't moved
            }
            lastApplied++;
            Pending p = pending.remove(e.index());
            if (p != null) {
                p.result().complete(p.term() == e.term()); // false: another leader's entry took the slot
            }
        }
        long sinceSnapshot = lastApplied - snapshotIndex;
        // While a follower is receiving our snapshot, keep the log entries after it: compacting them
        // away would leave that follower needing yet another snapshot when this one lands, which on
        // a slow link can repeat forever. Capped, so a follower that never finishes can't make the
        // log grow without limit.
        if (sinceSnapshot >= settings.snapshotThreshold()
                && (!sendingASnapshot() || sinceSnapshot >= 4L * settings.snapshotThreshold())) {
            compact();
        }
    }

    private boolean sendingASnapshot() {
        if (role != Role.LEADER) return false;
        for (Progress ps : progress.values()) {
            if (ps.snapData != null) return true;
        }
        return false;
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
        // Pending proposals in the removed range stay pending: a later leader may still hold and
        // commit them. They resolve when their position is applied (comparing terms).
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
