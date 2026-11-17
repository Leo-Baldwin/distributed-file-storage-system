package com.leo.dfss.protocol;

import java.util.List;

/**
 * Work the Coordinator hands a node in NODE_HEARTBEAT_ACK, so it never needs to open connections
 * to nodes and chunk data never passes through it.
 *
 * - {@code REPLICATE}: push your copy of {@code hash} to {@code target} (repair and rebalancing).
 * - {@code DELETE}: remove your copy of {@code hash}; the chunk has more copies than it needs.
 * - {@code RECONSTRUCT}: rebuild erasure-coded shard {@code shardIndex} (whose hash is
 *   {@code hash}) of a k+m stripe from any k of the {@code sources}, verify it, and store it.
 *
 * @param target       destination for REPLICATE; null otherwise
 * @param ttlMs        the node must discard the task if it can't start it within this long of
 *                     receiving it. The Coordinator relies on this: it never issues a second
 *                     DELETE for a chunk until any earlier one has certainly expired.
 * @param shardIndex   RECONSTRUCT: which shard to rebuild
 * @param dataShards   RECONSTRUCT: k
 * @param parityShards RECONSTRUCT: m
 * @param sources      RECONSTRUCT: surviving shards of the stripe and a node holding each
 */
public record NodeTask(String action, String hash, NodeEndpoint target, long ttlMs,
                       int shardIndex, int dataShards, int parityShards, List<ShardSource> sources) {

    public static final String REPLICATE = "REPLICATE";
    public static final String DELETE = "DELETE";
    public static final String RECONSTRUCT = "RECONSTRUCT";

    /** One surviving shard of a stripe, and a node it can be fetched from. */
    public record ShardSource(int shardIndex, String hash, NodeEndpoint node) {
    }

    public static NodeTask replicate(String hash, NodeEndpoint target, long ttlMs) {
        return new NodeTask(REPLICATE, hash, target, ttlMs, 0, 0, 0, null);
    }

    public static NodeTask delete(String hash, long ttlMs) {
        return new NodeTask(DELETE, hash, null, ttlMs, 0, 0, 0, null);
    }

    public static NodeTask reconstruct(String hash, int shardIndex, int dataShards, int parityShards,
                                       List<ShardSource> sources, long ttlMs) {
        return new NodeTask(RECONSTRUCT, hash, null, ttlMs, shardIndex, dataShards, parityShards, sources);
    }
}
