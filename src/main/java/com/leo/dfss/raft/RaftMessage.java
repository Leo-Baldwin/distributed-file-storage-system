package com.leo.dfss.raft;

import java.util.List;

/** The messages Raft nodes exchange. Every message carries the sender's current term. */
public sealed interface RaftMessage {

    long term();

    String from();

    String to();

    /** A candidate asks for a vote. */
    record VoteRequest(long term, String from, String to, long lastLogIndex, long lastLogTerm) implements RaftMessage {
    }

    record VoteResponse(long term, String from, String to, boolean granted) implements RaftMessage {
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
     * @param matchIndex on success, the follower's log matches the leader's up to here; on
     *                   failure, a hint: the follower's last index (so the leader can skip back)
     */
    record AppendResponse(long term, String from, String to, boolean success, long matchIndex) implements RaftMessage {
    }

    /** The leader sends its snapshot to a follower that is too far behind for the log. */
    record SnapshotRequest(long term, String from, String to, long lastIncludedIndex, long lastIncludedTerm,
                           byte[] data) implements RaftMessage {
    }

    record SnapshotResponse(long term, String from, String to, long matchIndex) implements RaftMessage {
    }
}
