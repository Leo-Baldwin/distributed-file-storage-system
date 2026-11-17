package com.leo.dfss.protocol;

/**
 * Work the Coordinator hands a node in NODE_HEARTBEAT_ACK, so it never needs to open connections
 * to nodes and chunk data never passes through it.
 *
 * - {@code REPLICATE}: push your copy of {@code hash} to the target node (repair and rebalancing).
 * - {@code DELETE}: remove your copy of {@code hash}; the chunk has more copies than it needs.
 *
 * @param target the destination node for REPLICATE; null for DELETE
 * @param ttlMs  the node must discard the task if it can't start it within this long of
 *               receiving it. The Coordinator relies on this: it never issues a second DELETE
 *               for a chunk until any earlier one has certainly expired.
 */
public record NodeTask(String action, String hash, NodeEndpoint target, long ttlMs) {

    public static final String REPLICATE = "REPLICATE";
    public static final String DELETE = "DELETE";

    public static NodeTask replicate(String hash, NodeEndpoint target, long ttlMs) {
        return new NodeTask(REPLICATE, hash, target, ttlMs);
    }

    public static NodeTask delete(String hash, long ttlMs) {
        return new NodeTask(DELETE, hash, null, ttlMs);
    }
}
