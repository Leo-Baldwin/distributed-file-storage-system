package com.leo.dfss.coordinator;

/**
 * In-memory record of a storage Node registered with the Coordinator.
 *
 * The Coordinator uses NodeInfo to:
 * - Track where file chunks can be stored/retrieved (host/port).
 * - Track node health using heartbeats (lastSeenEpochMs).
 * - Mark nodes UP/DOWN for simple availability checks.
 *
 * Thread-safety:
 * - Instances may be accessed by multiple Coordinator threads.
 * - {@link #lastSeenEpochMs} and {@link #status} are {@code volatile} so updates are visible across threads.
 */
public class NodeInfo {

    /**
     * Simple health status derived from heartbeats.
     */
    public enum Status {
        UP,
        DOWN
    }

    private final String nodeId;
    private final String host;
    private final int port;
    private final long capacityBytes;
    private final String failureDomain;
    private final String sessionId; // identifies the current registration (null for a restored node)

    private volatile long freeBytes; // Free space last reported by the node's heartbeat

    private volatile long lastSeenEpochMs; // Last heartbeat time (epoch millis)
    private volatile Status status; // Current availability state

    // True once this registration's full chunk inventory has arrived
    private volatile boolean inventoryComplete;

    /**
     * Creates a new NodeInfo record.
     * Newly registered nodes default to {@link Status#UP}.
     */
    public NodeInfo(String nodeId,
                    String host,
                    int port,
                    long capacityBytes,
                    String failureDomain,
                    String sessionId,
                    long freeBytes,
                    long lastSeenEpochMs) {

        this.nodeId = nodeId;
        this.host = host;
        this.port = port;
        this.capacityBytes = capacityBytes;
        this.failureDomain = failureDomain;
        this.sessionId = sessionId;
        // Unknown (negative) free space is treated as unknown-but-empty only until the first heartbeat
        this.freeBytes = freeBytes >= 0 ? freeBytes : capacityBytes;
        this.lastSeenEpochMs = lastSeenEpochMs;
        this.status = Status.UP;
    }

    /**
     * Recreates a node remembered from a previous Coordinator run. It starts DOWN and only
     * becomes UP when the node itself registers again.
     */
    public static NodeInfo restored(String nodeId, String host, int port, long capacityBytes,
                                    String failureDomain, long freeBytes, long lastSeenEpochMs) {
        NodeInfo node = new NodeInfo(nodeId, host, port, capacityBytes, failureDomain, null, freeBytes, lastSeenEpochMs);
        node.freeBytes = freeBytes;
        node.status = Status.DOWN;
        return node;
    }

    /**
     * @return unique identifier of the node
     */
    public String getNodeId() {
        return nodeId;
    }

    /**
     * @return hostname/IP address where the node is reachable
     */
    public String getHost() {
        return host;
    }

    /**
     * @return TCP port where the node server listens
     */
    public int getPort() {
        return port;
    }

    /**
     * @return advertised capacity in bytes (informational in the current prototype)
     */
    public long getCapacityBytes() {
        return capacityBytes;
    }

    /**
     * @return label for what fails together with this node (usually its machine)
     */
    public String getFailureDomain() {
        return failureDomain;
    }

    /** @return true once the node's full inventory for its current registration has arrived */
    public boolean isInventoryComplete() {
        return inventoryComplete;
    }

    public void markInventoryComplete() {
        this.inventoryComplete = true;
    }

    /** @return the current registration's session ID (null for a node restored from disk) */
    public String getSessionId() {
        return sessionId;
    }

    /** @return true if {@code sessionId} identifies this node's current registration */
    public boolean isSession(String sessionId) {
        return this.sessionId != null && this.sessionId.equals(sessionId);
    }

    /**
     * @return free space most recently reported by the node
     */
    public long getFreeBytes() {
        return freeBytes;
    }

    /**
     * @return timestamp of the most recent heartbeat seen by the Coordinator (epoch millis)
     */
    public long getLastSeenEpochMs() {
        return lastSeenEpochMs;
    }

    /**
     * @return current health status (UP/DOWN)
     */
    public Status getStatus() {
        return status;
    }

    /**
     * Updates the last-seen timestamp from a heartbeat and marks the node as {@link Status#UP}.
     */
    public void updateHeartbeat(long epochMs, long freeBytes) {
        this.lastSeenEpochMs = epochMs;
        if (freeBytes >= 0) { // 0 means full and must be believed; negative means "unknown"
            this.freeBytes = freeBytes;
        }
        this.status = Status.UP;
    }

    /**
     * @return true if the node has been DOWN for longer than {@code lostAfterMs}: its copies no
     * longer count and are recreated elsewhere
     */
    public boolean isLost(long nowEpochMs, long lostAfterMs) {
        return status == Status.DOWN && nowEpochMs - lastSeenEpochMs > lostAfterMs;
    }

    /**
     * @return true if copies on this node count towards a chunk's copy target: it is UP, or DOWN
     * but still within the grace period (so a reboot doesn't trigger a flood of repairs)
     */
    public boolean copiesCount(long nowEpochMs, long lostAfterMs) {
        return !isLost(nowEpochMs, lostAfterMs);
    }

    /**
     * Marks the node as {@link Status#DOWN}. Typically called by the heartbeat sweeper.
     */
    public void markDown() {
        this.status = Status.DOWN;
    }

    @Override
    public String toString() {
        return "NodeInfo{" +
                "nodeId=" + nodeId +
                ", host=" + host +
                ", port=" + port +
                ", capacityBytes=" + capacityBytes +
                ", freeBytes=" + freeBytes +
                ", failureDomain=" + failureDomain +
                ", lastSeenEpochMs=" + lastSeenEpochMs +
                ", status=" + status +
                '}';
    }
}
