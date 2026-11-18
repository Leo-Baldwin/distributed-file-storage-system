package com.leo.dfss.raft;

import java.util.List;

/** The messages Raft nodes exchange. Every message carries the sender's current term. */
public sealed interface RaftMessage {

    long term();

    String from();

    String to();

    /**
     * A candidate asks for a vote.
     *
     * @param preVote a "could I win?" poll sent before a real election, for the term the sender
     *                would move to; it changes nobody's term or vote, so a node that can't win
     *                (e.g. one returning from a network split) can't disrupt a working leader
     */
    record VoteRequest(long term, String from, String to, long lastLogIndex, long lastLogTerm,
                       boolean preVote) implements RaftMessage {
    }

    /** @param preVote answers a pre-vote; when granted, {@code term} is the prospective term */
    record VoteResponse(long term, String from, String to, boolean granted, boolean preVote) implements RaftMessage {
    }

    /**
     * The leader replicates entries (or, with none, sends a heartbeat).
     *
     * @param prevLogIndex index of the entry just before {@code entries}
     * @param prevLogTerm  its term; the follower must have exactly that entry to accept
     * @param leaderCommit how far the leader knows the log is committed
     */
    record AppendRequest(long term, String from, String to, long prevLogIndex, long prevLogTerm,
                         List<LogEntry> entries, long leaderCommit) implements RaftMessage {
    }

    /**
     * @param matchIndex   on success, the follower's log matches the leader's up to here; on
     *                     failure, a hint: how far back the leader should look
     * @param rejectedPrev on failure, the request's prevLogIndex, so the leader can tell an
     *                     answer to an old request from a current one
     */
    record AppendResponse(long term, String from, String to, boolean success, long matchIndex,
                          long rejectedPrev) implements RaftMessage {
    }

    /**
     * One piece of the leader's snapshot, for a follower too far behind for the log. Large
     * snapshots travel in pieces so no single message exceeds the transport's size limit.
     *
     * @param offset where {@code data} starts within the snapshot
     * @param done   whether this is the last piece
     */
    record SnapshotRequest(long term, String from, String to, long lastIncludedIndex, long lastIncludedTerm,
                           long offset, byte[] data, boolean done) implements RaftMessage {
    }

    /**
     * @param nextOffset how many bytes of that snapshot the follower holds (the next piece it wants)
     * @param matchIndex the follower's log is known to match the leader's up to here; at or past
     *                   {@code lastIncludedIndex} once the snapshot is installed
     */
    record SnapshotResponse(long term, String from, String to, long lastIncludedIndex, long nextOffset,
                            long matchIndex) implements RaftMessage {
    }
}
