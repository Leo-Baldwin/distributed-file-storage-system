package com.leo.dfss.meta;

import java.util.List;

/**
 * Everything needed to rebuild the Coordinator's file catalog: every committed file with its
 * chunk (and shard) lists. Chunk locations aren't included; nodes report those themselves.
 *
 * @param generation increases with every snapshot, so the newest copy in the cluster wins
 */
public record CatalogSnapshot(long generation, long createdEpochMs, List<FileEntry> files,
                              List<SnapshotEntry> snapshots, List<String> forgottenSnapshots,
                              String packedSnapshots) {

    /** Without backup snapshots (and as read from backups made before they existed: snapshots null). */
    public CatalogSnapshot(long generation, long createdEpochMs, List<FileEntry> files) {
        this(generation, createdEpochMs, files, List.of(), List.of(), null);
    }

    /**
     * For a new backup: snapshots go in {@code packedSnapshots} (a {@link SnapshotTable}, Base64),
     * much smaller than listing every hash of every snapshot.
     */
    public static CatalogSnapshot packed(long generation, long createdEpochMs, List<FileEntry> files,
                                         List<SnapshotEntry> snapshots, List<String> forgotten) {
        return new CatalogSnapshot(generation, createdEpochMs, files, null, forgotten,
                java.util.Base64.getEncoder().encodeToString(SnapshotTable.encode(snapshots)));
    }

    /** @return the snapshots, from whichever form this backup holds them in (empty if none) */
    public List<SnapshotEntry> allSnapshots() {
        if (packedSnapshots != null) {
            return SnapshotTable.decode(java.util.Base64.getDecoder().decode(packedSnapshots));
        }
        return snapshots == null ? List.of() : snapshots;
    }

    /**
     * One backup snapshot. Its label and manifest are encrypted by the client; the catalog only
     * keeps them, plus which chunks the snapshot needs (to keep them safe and, later, to know
     * which chunks nothing needs any more).
     *
     * @param manifestHashes the chunks holding the snapshot's encrypted manifest, in order
     * @param dataHashes     every distinct data chunk the snapshot's files use
     */
    public record SnapshotEntry(String snapshotId, long createdEpochMs, String label, String manifestMac, int copies,
                                List<String> manifestHashes, List<String> dataHashes, String forgetVerifier) {

        /** Without a forget lock (snapshots made before locks existed: anyone in the cluster may forget them). */
        public SnapshotEntry(String snapshotId, long createdEpochMs, String label, String manifestMac, int copies,
                             List<String> manifestHashes, List<String> dataHashes) {
            this(snapshotId, createdEpochMs, label, manifestMac, copies, manifestHashes, dataHashes, null);
        }
    }

    /**
     * One committed file.
     *
     * @param shardHashes per chunk, its k + m shard hashes (empty for a file with full copies)
     */
    public record FileEntry(String fileId, String name, long sizeBytes, int chunkSizeBytes, int copies,
                            int dataShards, int parityShards, boolean encrypted, String manifestMac,
                            long createdEpochMs, List<String> chunkHashes, List<List<String>> shardHashes) {
    }
}
