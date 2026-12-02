package com.leo.dfss.config;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Settings for a Coordinator process.
 *
 * @param port               TCP port to listen on (0 picks a free port, useful in tests)
 * @param dataDir            where the Coordinator keeps its metadata database
 * @param replicationFactor  number of copies of each chunk to place, each on a different failure domain
 * @param heartbeatTimeoutMs a node with no heartbeat for this long is marked DOWN
 * @param sweepIntervalMs    how often the heartbeat sweeper runs
 * @param lostAfterMs        a node DOWN for this long is considered lost: its copies stop counting
 *                           and are recreated elsewhere (a grace period so a reboot doesn't
 *                           trigger a flood of repairs)
 * @param repairIntervalMs   how often the repair loop looks for chunks with too few copies
 * @param taskTtlMs          how long a node may hold a task before it must discard it. A second
 *                           DELETE for the same chunk is only issued after twice this, so two
 *                           deletes can never both be live.
 * @param clusterToken       secret every peer must prove it holds; null disables authentication
 *                           (explicitly insecure setups only)
 * @param catalogIntervalMs  how often to back up the catalog into the cluster, if it changed
 * @param recoverCatalog     rebuild the catalog from the newest backup the nodes report (for a
 *                           replacement Coordinator with an empty data directory)
 */
public record CoordinatorConfig(int port, Path dataDir, int replicationFactor,
                                long heartbeatTimeoutMs, long sweepIntervalMs,
                                long lostAfterMs, long repairIntervalMs, long taskTtlMs,
                                com.leo.dfss.crypto.ClusterToken clusterToken,
                                long catalogIntervalMs, boolean recoverCatalog,
                                HostPort advertise, java.util.List<HostPort> members, boolean rejoin, long gcGraceMs,
                                com.leo.dfss.crypto.ClusterToken coordinatorKey) {

    /**
     * Returns a copy with the coordinators' own key: only connections proving they hold it may send
     * coordinator-to-coordinator (Raft) messages, so a node or client holding just the cluster token
     * can't tamper with the replicated catalog. Required when there are several coordinators.
     */
    public CoordinatorConfig withCoordinatorKey(com.leo.dfss.crypto.ClusterToken key) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog,
                advertise, members, rejoin, gcGraceMs, key);
    }

    /** Garbage collection only removes chunks nothing has needed or touched for this long. */
    public static final long DEFAULT_GC_GRACE_MS = 6 * 60 * 60_000L;

    public CoordinatorConfig(int port, Path dataDir, int replicationFactor, long heartbeatTimeoutMs,
                             long sweepIntervalMs, long lostAfterMs, long repairIntervalMs, long taskTtlMs,
                             com.leo.dfss.crypto.ClusterToken clusterToken, long catalogIntervalMs,
                             boolean recoverCatalog, HostPort advertise, java.util.List<HostPort> members, boolean rejoin) {
        this(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs, lostAfterMs, repairIntervalMs,
                taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog, advertise, members, rejoin, DEFAULT_GC_GRACE_MS, null);
    }

    /** Returns a copy with a different garbage collection grace period (tests use a short one). */
    public CoordinatorConfig withGcGrace(long ms) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog,
                advertise, members, rejoin, ms, coordinatorKey);
    }

    public CoordinatorConfig(int port, Path dataDir, int replicationFactor, long heartbeatTimeoutMs,
                             long sweepIntervalMs, long lostAfterMs, long repairIntervalMs, long taskTtlMs,
                             com.leo.dfss.crypto.ClusterToken clusterToken, long catalogIntervalMs,
                             boolean recoverCatalog, HostPort advertise, java.util.List<HostPort> members) {
        this(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs, lostAfterMs, repairIntervalMs,
                taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog, advertise, members, false);
    }

    /**
     * Returns a copy for a coordinator replacing one whose data was lost: with empty storage it
     * holds back its vote until the leader has caught it up (a brand-new coordinator can't tell
     * the two situations apart by itself).
     */
    public CoordinatorConfig withRejoin(boolean rejoin) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog,
                advertise, members, rejoin, gcGraceMs, coordinatorKey);
    }

    public CoordinatorConfig(int port, Path dataDir, int replicationFactor, long heartbeatTimeoutMs,
                             long sweepIntervalMs, long lostAfterMs, long repairIntervalMs, long taskTtlMs,
                             com.leo.dfss.crypto.ClusterToken clusterToken, long catalogIntervalMs,
                             boolean recoverCatalog) {
        this(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs, lostAfterMs, repairIntervalMs,
                taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog, null, java.util.List.of());
    }

    /**
     * Returns a copy that is one of several coordinators kept in step by the replicated log.
     *
     * @param advertise this coordinator's address, as the others (and clients) reach it
     * @param members   every coordinator's address, including this one
     */
    public CoordinatorConfig withCluster(HostPort advertise, java.util.List<HostPort> members) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, clusterToken, catalogIntervalMs, recoverCatalog,
                advertise, members, rejoin, gcGraceMs, coordinatorKey);
    }

    /** @return true if this coordinator is one of several (else it works alone) */
    public boolean replicated() {
        return members.size() > 1;
    }

    public static final long DEFAULT_CATALOG_INTERVAL_MS = 60_000;

    public CoordinatorConfig(int port, Path dataDir, int replicationFactor, long heartbeatTimeoutMs,
                             long sweepIntervalMs, long lostAfterMs, long repairIntervalMs, long taskTtlMs,
                             com.leo.dfss.crypto.ClusterToken clusterToken) {
        this(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs, lostAfterMs, repairIntervalMs,
                taskTtlMs, clusterToken, DEFAULT_CATALOG_INTERVAL_MS, false);
    }

    public CoordinatorConfig withCatalog(long intervalMs, boolean recover) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, clusterToken, intervalMs, recover, advertise, members, rejoin, gcGraceMs, coordinatorKey);
    }

    /** Without authentication. */
    public CoordinatorConfig(int port, Path dataDir, int replicationFactor, long heartbeatTimeoutMs,
                             long sweepIntervalMs, long lostAfterMs, long repairIntervalMs, long taskTtlMs) {
        this(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs, lostAfterMs, repairIntervalMs,
                taskTtlMs, null);
    }

    public CoordinatorConfig withClusterToken(com.leo.dfss.crypto.ClusterToken token) {
        return new CoordinatorConfig(port, dataDir, replicationFactor, heartbeatTimeoutMs, sweepIntervalMs,
                lostAfterMs, repairIntervalMs, taskTtlMs, token, catalogIntervalMs, recoverCatalog, advertise, members, rejoin, gcGraceMs, coordinatorKey);
    }

    public static final int DEFAULT_PORT = 9000;
    public static final Path DEFAULT_DATA_DIR = Path.of("coordinator-data");
    public static final int DEFAULT_REPLICATION_FACTOR = 3;
    public static final long DEFAULT_HEARTBEAT_TIMEOUT_MS = 15_000;
    public static final long DEFAULT_SWEEP_INTERVAL_MS = 5_000;
    public static final long DEFAULT_LOST_AFTER_MS = 10 * 60_000;      // 10 minutes
    public static final long DEFAULT_REPAIR_INTERVAL_MS = 5_000;
    public static final long DEFAULT_TASK_TTL_MS = 30_000;

    public CoordinatorConfig {
        if (port < 0 || port > 65_535) throw new IllegalArgumentException("port out of range: " + port);
        Objects.requireNonNull(dataDir, "dataDir");
        if (replicationFactor < 1) throw new IllegalArgumentException("replicationFactor must be >= 1");
        if (heartbeatTimeoutMs <= 0 || sweepIntervalMs <= 0 || lostAfterMs < 0 || repairIntervalMs <= 0
                || taskTtlMs <= 0 || catalogIntervalMs <= 0) {
            throw new IllegalArgumentException("timeouts and intervals must be positive");
        }
        members = members == null ? java.util.List.of() : java.util.List.copyOf(members);
        if (gcGraceMs < 0) throw new IllegalArgumentException("gcGraceMs must not be negative");
        if (members.size() > 1) {
            if (advertise == null || !members.contains(advertise)) {
                throw new IllegalArgumentException("this coordinator's address (" + advertise
                        + ") must be one of the coordinators " + members);
            }
            if (new java.util.HashSet<>(members).size() != members.size()) {
                throw new IllegalArgumentException("coordinator addresses must be distinct: " + members);
            }
        }
    }

    public static CoordinatorConfig defaults() {
        return of(DEFAULT_PORT, DEFAULT_DATA_DIR);
    }

    /** Default settings on the given port and data directory. */
    public static CoordinatorConfig of(int port, Path dataDir) {
        return new CoordinatorConfig(port, dataDir, DEFAULT_REPLICATION_FACTOR,
                DEFAULT_HEARTBEAT_TIMEOUT_MS, DEFAULT_SWEEP_INTERVAL_MS,
                DEFAULT_LOST_AFTER_MS, DEFAULT_REPAIR_INTERVAL_MS, DEFAULT_TASK_TTL_MS);
    }

    /** @return the SQLite metadata file inside {@link #dataDir} */
    public Path metadataFile() {
        return dataDir.resolve("metadata.db");
    }
}
