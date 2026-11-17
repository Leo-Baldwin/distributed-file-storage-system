package com.leo.dfss.meta;

import java.util.List;

/**
 * Everything needed to rebuild the Coordinator's file catalog: every committed file with its
 * chunk (and shard) lists. Chunk locations aren't included; nodes report those themselves.
 *
 * @param generation increases with every snapshot, so the newest copy in the cluster wins
 */
public record CatalogSnapshot(long generation, long createdEpochMs, List<FileEntry> files) {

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
