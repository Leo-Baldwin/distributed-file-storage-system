package com.leo.dfss.config;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Settings for a storage Node process.
 *
 * @param port                TCP port to listen on for chunk traffic (0 picks a free port)
 * @param dataDir             where chunks and the node's persistent ID are stored
 * @param advertiseHost       address clients should use to reach this node; null lets the
 *                            Coordinator use the address the node connected from
 * @param coordinatorHost     Coordinator address
 * @param coordinatorPort     Coordinator port
 * @param failureDomain       label for what fails together (usually one per machine); copies of
 *                            a file should land in different domains
 * @param heartbeatIntervalMs how often to send heartbeats
 * @param scrubIntervalMs     pause between full background integrity scans (0 disables scrubbing)
 * @param scrubBytesPerSecond read-rate limit for scrubbing, so it never starves real traffic
 * @param quotaBytes          most chunk data this node may store (0 = limited only by the disk)
 * @param clusterToken        secret proving membership, for every connection in and out;
 *                            null disables authentication (explicitly insecure setups only)
 */
public record NodeConfig(int port,
                         Path dataDir,
                         String advertiseHost,
                         String coordinatorHost,
                         int coordinatorPort,
                         String failureDomain,
                         long heartbeatIntervalMs,
                         long scrubIntervalMs,
                         long scrubBytesPerSecond,
                         long quotaBytes,
                         com.leo.dfss.crypto.ClusterToken clusterToken,
                         List<HostPort> moreCoordinators) {

    /** With a single coordinator. */
    public NodeConfig(int port, Path dataDir, String advertiseHost, String coordinatorHost, int coordinatorPort,
                      String failureDomain, long heartbeatIntervalMs, long scrubIntervalMs, long scrubBytesPerSecond,
                      long quotaBytes, com.leo.dfss.crypto.ClusterToken clusterToken) {
        this(port, dataDir, advertiseHost, coordinatorHost, coordinatorPort, failureDomain, heartbeatIntervalMs,
                scrubIntervalMs, scrubBytesPerSecond, quotaBytes, clusterToken, List.of());
    }

    /** @return every coordinator to try, the configured one first */
    public List<HostPort> coordinators() {
        List<HostPort> all = new java.util.ArrayList<>();
        all.add(new HostPort(coordinatorHost, coordinatorPort));
        all.addAll(moreCoordinators);
        return all;
    }

    /** Returns a copy that tries these coordinators (the first is tried first). */
    public NodeConfig withCoordinators(List<HostPort> coordinators) {
        return new NodeConfig(port, dataDir, advertiseHost, coordinators.get(0).host(), coordinators.get(0).port(),
                failureDomain, heartbeatIntervalMs, scrubIntervalMs, scrubBytesPerSecond, quotaBytes, clusterToken,
                List.copyOf(coordinators.subList(1, coordinators.size())));
    }

    /** Without authentication. */
    public NodeConfig(int port, Path dataDir, String advertiseHost, String coordinatorHost, int coordinatorPort,
                      String failureDomain, long heartbeatIntervalMs, long scrubIntervalMs, long scrubBytesPerSecond,
                      long quotaBytes) {
        this(port, dataDir, advertiseHost, coordinatorHost, coordinatorPort, failureDomain, heartbeatIntervalMs,
                scrubIntervalMs, scrubBytesPerSecond, quotaBytes, null);
    }

    public NodeConfig withClusterToken(com.leo.dfss.crypto.ClusterToken token) {
        return new NodeConfig(port, dataDir, advertiseHost, coordinatorHost, coordinatorPort, failureDomain,
                heartbeatIntervalMs, scrubIntervalMs, scrubBytesPerSecond, quotaBytes, token, moreCoordinators);
    }

    public static final int DEFAULT_PORT = 9100;
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 5_000;
    public static final long DEFAULT_SCRUB_INTERVAL_MS = 6 * 60 * 60_000;   // 6 hours between scans
    public static final long DEFAULT_SCRUB_BYTES_PER_SECOND = 20L * 1024 * 1024; // 20 MiB/s

    public NodeConfig {
        if (port < 0 || port > 65_535) throw new IllegalArgumentException("port out of range: " + port);
        moreCoordinators = moreCoordinators == null ? List.of() : List.copyOf(moreCoordinators);
        if (coordinatorPort <= 0 || coordinatorPort > 65_535) {
            throw new IllegalArgumentException("coordinatorPort out of range: " + coordinatorPort);
        }
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(coordinatorHost, "coordinatorHost");
        if (heartbeatIntervalMs <= 0) throw new IllegalArgumentException("heartbeatIntervalMs must be positive");
        if (scrubIntervalMs < 0) throw new IllegalArgumentException("scrubIntervalMs must not be negative");
        if (scrubBytesPerSecond <= 0) throw new IllegalArgumentException("scrubBytesPerSecond must be positive");
        if (quotaBytes < 0) throw new IllegalArgumentException("quotaBytes must not be negative");
        if (advertiseHost != null && advertiseHost.isBlank()) advertiseHost = null;
        if (failureDomain == null || failureDomain.isBlank()) failureDomain = localHostName();
    }

    /** A node on the given port and data directory, talking to a Coordinator on localhost. */
    public static NodeConfig local(int port, Path dataDir, int coordinatorPort) {
        return new NodeConfig(port, dataDir, null, "localhost", coordinatorPort, null,
                DEFAULT_HEARTBEAT_INTERVAL_MS, DEFAULT_SCRUB_INTERVAL_MS, DEFAULT_SCRUB_BYTES_PER_SECOND, 0);
    }

    /** Returns a copy with a different failure domain. */
    public NodeConfig withFailureDomain(String domain) {
        return new NodeConfig(port, dataDir, advertiseHost, coordinatorHost, coordinatorPort, domain,
                heartbeatIntervalMs, scrubIntervalMs, scrubBytesPerSecond, quotaBytes, clusterToken, moreCoordinators);
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-host";
        }
    }
}
