package com.leo.dfss.protocol;

/**
 * Work the Coordinator hands a node in NODE_HEARTBEAT_ACK, so it never needs to open connections
 * to nodes and chunk data never passes through it.
 *
 * - {@code REPLICATE}: push your copy of {@code hash} to the target node (repair and rebalancing).
 * - {@code DELETE}: remove your copy of {@code hash}; the chunk has more copies than it needs.
 *
 * @param target the destination node for REPLICATE; null for DELETE
 */
public record NodeTask(String action, String hash, NodeEndpoint target) {

    public static final String REPLICATE = "REPLICATE";
    public static final String DELETE = "DELETE";

    public static NodeTask replicate(String hash, NodeEndpoint target) {
        return new NodeTask(REPLICATE, hash, target);
    }

    public static NodeTask delete(String hash) {
        return new NodeTask(DELETE, hash, null);
    }
}
