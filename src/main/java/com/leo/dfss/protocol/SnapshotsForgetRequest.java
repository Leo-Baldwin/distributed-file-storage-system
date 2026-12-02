package com.leo.dfss.protocol;

/** Forget these snapshots (their data is freed later, by garbage collection). */
public record SnapshotsForgetRequest(java.util.List<String> snapshotIds) {
}
