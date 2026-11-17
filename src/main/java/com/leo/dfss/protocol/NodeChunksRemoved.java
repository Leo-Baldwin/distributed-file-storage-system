package com.leo.dfss.protocol;

/**
 * NODE_CHUNKS_REMOVED (node → coordinator): this node no longer holds the chunks whose hashes are
 * packed in the body, e.g. because scrubbing found them corrupt and deleted them.
 */
public record NodeChunksRemoved(String nodeId, String sessionId) {
}
