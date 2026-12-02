package com.leo.dfss.protocol;

/** A snapshot as listed: its label and manifest MAC are the client's (encrypted / keyed). */
public record SnapshotInfo(String snapshotId, long createdEpochMs, String label, String manifestMac, int copies, int manifestChunks, int dataChunks) {
}
