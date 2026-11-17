package com.leo.dfss.protocol;

import java.util.List;

/**
 * FILES_INIT_RESPONSE (coordinator → client): the upload plan.
 *
 * @param uploadTargets with full copies: nodes every chunk is written to. With erasure coding:
 *                      exactly k + m nodes on distinct machines, and shard i goes to target i.
 * @param warning       non-null if fewer copies than requested could be placed
 */
public record FilesInitResponse(String fileId, int totalChunks, int chunkSizeBytes,
                                List<NodeEndpoint> uploadTargets, String warning,
                                int dataShards, int parityShards) {
}
