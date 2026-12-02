package com.leo.dfss.protocol;

/** Every snapshot, oldest first. */
public record SnapshotsListResponse(java.util.List<SnapshotInfo> snapshots) {
}
