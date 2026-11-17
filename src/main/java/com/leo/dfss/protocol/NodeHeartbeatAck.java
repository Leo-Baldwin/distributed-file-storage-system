package com.leo.dfss.protocol;

import java.util.List;

/**
 * NODE_HEARTBEAT_ACK (coordinator → node).
 *
 * @param tasks repair work for this node (possibly empty)
 */
public record NodeHeartbeatAck(String status, long serverTimeEpochMs, List<ReplicateTask> tasks) {
}
