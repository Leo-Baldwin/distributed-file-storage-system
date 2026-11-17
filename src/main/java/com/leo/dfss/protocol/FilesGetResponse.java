package com.leo.dfss.protocol;

import java.util.List;

/**
 * FILES_GET_RESPONSE (coordinator → client). The body lists, for each chunk in order, its hash
 * and which of {@code nodes} hold it, encoded with {@link ChunkPlacements}. For an erasure-coded
 * file each chunk has 1 + k + m entries: the chunk's hash (no holders; used to verify the decoded
 * data), then each shard with its holders.
 */
public record FilesGetResponse(String fileId, String filename, long totalSizeBytes, int totalChunks,
                               int chunkSizeBytes, List<NodeEndpoint> nodes, int dataShards, int parityShards,
                               boolean encrypted, String manifestMac) {
}
