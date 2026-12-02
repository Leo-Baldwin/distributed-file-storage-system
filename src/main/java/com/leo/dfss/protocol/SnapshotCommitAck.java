package com.leo.dfss.protocol;

/** Outcome of a snapshot commit (OK, MISSING_CHUNKS or ERROR). */
public record SnapshotCommitAck(String status, String message, int missingChunks) {
}
