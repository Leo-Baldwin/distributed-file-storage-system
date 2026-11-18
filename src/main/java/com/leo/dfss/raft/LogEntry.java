package com.leo.dfss.raft;

/**
 * One entry in the replicated log.
 *
 * @param term    the leader's term when the entry was created
 * @param index   position in the log (1-based)
 * @param command the change to apply, or null for the no-op a new leader appends
 */
public record LogEntry(long term, long index, byte[] command) {
}
