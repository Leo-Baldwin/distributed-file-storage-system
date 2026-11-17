package com.leo.dfss.protocol;

/**
 * A repair instruction from the Coordinator to a node that holds a chunk: push your copy of
 * {@code hash} to the target node. Delivered in NODE_HEARTBEAT_ACK, so the Coordinator never needs
 * to open connections to nodes, and the chunk travels node-to-node without touching the Coordinator.
 */
public record ReplicateTask(String hash, String targetNodeId, String targetHost, int targetPort) {
}
