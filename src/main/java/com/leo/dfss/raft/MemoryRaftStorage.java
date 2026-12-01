package com.leo.dfss.raft;

import java.util.ArrayList;
import java.util.List;

/**
 * In-memory {@link RaftStorage}. Used by the simulator: the object outlives a simulated crash, so
 * it plays the part of the disk.
 */
public final class MemoryRaftStorage implements RaftStorage {

    private long currentTerm;
    private String votedFor;
    private final List<LogEntry> entries = new ArrayList<>();
    private long snapshotIndex;
    private long snapshotTerm;
    private byte[] snapshotData;
    private boolean catchingUp;

    @Override public synchronized long currentTerm() { return currentTerm; }
    @Override public synchronized String votedFor() { return votedFor; }

    @Override
    public synchronized void saveTermAndVote(long term, String votedFor) {
        this.currentTerm = term;
        this.votedFor = votedFor;
    }

    @Override public synchronized List<LogEntry> entries() { return new ArrayList<>(entries); }

    @Override
    public synchronized void append(List<LogEntry> newEntries) {
        entries.addAll(newEntries);
    }

    @Override
    public synchronized void truncateFrom(long index) {
        entries.removeIf(e -> e.index() >= index);
    }

    @Override public synchronized boolean catchingUp() { return catchingUp; }
    @Override public synchronized void setCatchingUp(boolean c) { catchingUp = c; }

    @Override public synchronized long snapshotIndex() { return snapshotIndex; }
    @Override public synchronized long snapshotTerm() { return snapshotTerm; }
    @Override public synchronized byte[] snapshotData() { return snapshotData; }

    @Override
    public synchronized void saveSnapshot(long index, long term, byte[] data, boolean keepFollowingEntries) {
        snapshotIndex = index;
        snapshotTerm = term;
        snapshotData = data;
        if (keepFollowingEntries) {
            entries.removeIf(e -> e.index() <= index);
        } else {
            entries.clear();
        }
    }
}
