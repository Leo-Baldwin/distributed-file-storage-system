package com.leo.dfss.raft;

import java.util.List;

/**
 * Everything a Raft node must remember across a crash. Raft is only safe if each of these writes
 * is durable before the node acts on it (votes, acknowledgements).
 */
public interface RaftStorage {

    long currentTerm();

    /** @return who this node voted for in {@link #currentTerm()}, or null */
    String votedFor();

    void saveTermAndVote(long term, String votedFor);

    /** @return log entries after the snapshot, in order */
    List<LogEntry> entries();

    void append(List<LogEntry> entries);

    /** Deletes every entry with index &gt;= {@code index}. */
    void truncateFrom(long index);

    long snapshotIndex();

    long snapshotTerm();

    /** @return the snapshot's contents, or null if there is none */
    byte[] snapshotData();

    /**
     * Stores a snapshot covering everything up to {@code index}, and drops log entries up to it.
     * Entries after it are kept only if {@code keepFollowingEntries} (their prefix matched).
     */
    void saveSnapshot(long index, long term, byte[] data, boolean keepFollowingEntries);

    /**
     * Whether this member is rejoining an existing group after losing its data, and hasn't yet
     * received everything a leader had committed. Must survive restarts: such a member mustn't
     * help elect a leader that is missing changes the group already confirmed.
     */
    boolean catchingUp();

    void setCatchingUp(boolean catchingUp);
}
