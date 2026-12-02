package com.leo.dfss.protocol;

/**
 * Files and snapshots that can't be fully read (no copy of some chunk is held): totals, and at most
 * {@code LISTED} of each by ID (so the reply always fits in a message header).
 */
public record CheckResponse(int files, java.util.List<String> damagedFiles, int damagedFilesTotal, int snapshots,
                            java.util.List<String> damagedSnapshots, int damagedSnapshotsTotal, int unavailableChunks) {
    public static final int LISTED = 200;
}
