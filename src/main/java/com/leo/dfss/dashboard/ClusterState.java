package com.leo.dfss.dashboard;

import com.leo.dfss.protocol.StatusResponse;

import java.util.List;

/**
 * One reading of the cluster, as the dashboard page shows it (sent to the page as JSON).
 *
 * @param updatedEpochMs     when this reading was taken
 * @param problem            why no figures could be fetched this time, or null
 * @param coordinators       every configured coordinator and what it said
 * @param leader             the leading coordinator, or null if none answered as leader
 * @param statusEpochMs      when the node and health figures were fetched (older than
 *                           {@code updatedEpochMs} while no leader can answer); 0 if never
 * @param status             the leader's latest status, or null if it has never answered
 * @param snapshots          snapshot summary, or null if not fetched yet
 * @param events             what changed recently, newest first
 */
public record ClusterState(long updatedEpochMs, String problem, List<Coordinator> coordinators, String leader,
                           long statusEpochMs, StatusResponse status, Snapshots snapshots, List<Event> events) {

    /** @param role "leader", "follower" or "unreachable" */
    public record Coordinator(String address, String role) {
    }

    /**
     * @param count  how many snapshots exist
     * @param recent the newest few, newest first (labels are encrypted, so only times and sizes)
     */
    public record Snapshots(int count, List<Snapshot> recent) {
    }

    public record Snapshot(long createdEpochMs, int chunks, int copies) {
    }

    public record Event(long epochMs, String level, String text) {
    }
}
