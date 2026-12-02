package com.leo.dfss.protocol;

/** Files and snapshots that can't be fully read (no copy of some chunk is held), at most 1,000 of each listed. */
public record CheckResponse(int files, java.util.List<String> damagedFiles, int snapshots,
                            java.util.List<String> damagedSnapshots, int unavailableChunks) {
}
