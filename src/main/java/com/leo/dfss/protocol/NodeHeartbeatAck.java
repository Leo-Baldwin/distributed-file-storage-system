package com.leo.dfss.protocol;

import java.util.List;

/**
 * NODE_HEARTBEAT_ACK (coordinator → node).
 *
 * @param tasks repair, rebalancing and cleanup work for this node (possibly empty)
 */
public record NodeHeartbeatAck(String status, long serverTimeEpochMs, List<NodeTask> tasks) {
}
