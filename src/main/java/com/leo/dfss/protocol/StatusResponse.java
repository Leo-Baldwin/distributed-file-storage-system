package com.leo.dfss.protocol;

import java.util.List;

/**
 * STATUS_RESPONSE (coordinator → client): the cluster's health, for {@code dfs status}.
 *
 * @param chunks          distinct chunks used by committed files
 * @param healthy         chunks with at least their required number of copies
 * @param underReplicated chunks with fewer copies than required but at least one readable copy
 * @param unavailable     chunks with no readable copy right now (no holder is UP)
 * @param settling        true while this coordinator has just taken over and storage nodes are
 *                        still reconnecting: node states and copy counts aren't meaningful yet
 */
public record StatusResponse(List<NodeStatus> nodes, int chunks, int healthy, int underReplicated,
                             int unavailable, int tasksInFlight, long repairsCompleted,
                             long movesCompleted, long surplusRemoved, long tasksAbandoned,
                             String catalogBackupWarning, boolean settling) {

    /** @param state "UP", "DOWN" (within the grace period) or "LOST" */
    public record NodeStatus(String nodeId, String host, int port, String failureDomain, String state,
                             int chunks, long freeBytes, long capacityBytes, long lastSeenEpochMs) {
    }
}
