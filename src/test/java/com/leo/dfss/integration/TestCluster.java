package com.leo.dfss.integration;

import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.node.NodeServer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Starts a Coordinator and N storage nodes in-process on free ports, for integration tests.
 * Each node gets its own data directory and failure domain, and heartbeats quickly so restarts
 * are noticed fast.
 */
final class TestCluster implements AutoCloseable {

    static final long FAST_HEARTBEAT_MS = 200;
    static final long FAST_LOST_AFTER_MS = 1_000;

    private final Path baseDir;
    private final long lostAfterMs;

    // Every test cluster is authenticated, so the whole suite exercises the handshake
    final com.leo.dfss.crypto.ClusterToken token = com.leo.dfss.crypto.ClusterToken.generate();
    Path tokenFile;
    CoordinatorServer coordinator;
    final List<NodeServer> nodes = new ArrayList<>();
    private int coordinatorPort;

    private TestCluster(Path baseDir, long lostAfterMs) {
        this.baseDir = baseDir;
        this.lostAfterMs = lostAfterMs;
    }

    static TestCluster start(Path baseDir, int nodeCount) throws Exception {
        return start(baseDir, nodeCount, FAST_LOST_AFTER_MS);
    }

    /**
     * @param lostAfterMs how long a node may be down before its copies are recreated elsewhere
     */
    static TestCluster start(Path baseDir, int nodeCount, long lostAfterMs) throws Exception {
        TestCluster cluster = new TestCluster(baseDir, lostAfterMs);
        cluster.tokenFile = baseDir.resolve("cluster-token");
        cluster.token.save(cluster.tokenFile);
        cluster.coordinator = cluster.startCoordinator(0);
        cluster.coordinatorPort = cluster.coordinator.getPort();
        for (int i = 1; i <= nodeCount; i++) {
            cluster.addNode("test-domain-" + i);
        }
        cluster.awaitActiveNodes(nodeCount);
        return cluster;
    }

    /** Starts one more node in the given failure domain. */
    NodeServer addNode(String failureDomain) throws Exception {
        return addNode(failureDomain, 0);
    }

    /** Starts one more node in the given failure domain, storing at most {@code quotaBytes} (0 = no quota). */
    NodeServer addNode(String failureDomain, long quotaBytes) throws Exception {
        Path dataDir = baseDir.resolve("node-" + (nodes.size() + 1));
        NodeConfig config = new NodeConfig(0, dataDir, null, "localhost", coordinatorPort, failureDomain,
                FAST_HEARTBEAT_MS, 0 /* tests trigger scrubs explicitly */, Long.MAX_VALUE, quotaBytes, token);
        NodeServer node = startNode(config, nodes.size() + 1);
        nodes.add(node);
        return node;
    }

    /**
     * Starts a stopped node again with the same data directory, ID and domain, as when a host
     * that was down comes back. Replaces it in {@link #nodes}.
     */
    NodeServer restartNode(NodeServer stopped) throws Exception {
        int index = nodes.indexOf(stopped);
        NodeServer node = startNode(stopped.getConfig(), index + 1);
        nodes.set(index, node);
        return node;
    }

    private static NodeServer startNode(NodeConfig config, int number) throws Exception {
        NodeServer node = new NodeServer(config);
        startDaemon("IT-Node-" + number, node::start);
        node.awaitReady(5, TimeUnit.SECONDS);
        return node;
    }

    /**
     * Stops the Coordinator and starts a fresh one on the same port and data directory, as after
     * a crash or reboot. Its in-memory state is gone; only what it persisted remains.
     */
    void restartCoordinator() throws Exception {
        coordinator.shutdown();
        coordinator = startCoordinator(coordinatorPort);
    }

    /**
     * The Coordinator's machine is lost: its data directory is destroyed, and a replacement starts
     * on the same address with an empty data directory and {@code --recover-catalog}.
     */
    void replaceCoordinatorAfterLosingItsData(boolean recoverCatalog) throws Exception {
        coordinator.shutdown();
        Path dir = baseDir.resolve("coordinator");
        try (var files = java.nio.file.Files.walk(dir)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        recover = recoverCatalog;
        coordinator = startCoordinator(coordinatorPort);
        recover = false;
    }

    private boolean recover;

    /** Fast timings so failures are noticed and repaired within a second or two. */
    private CoordinatorServer startCoordinator(int port) throws Exception {
        CoordinatorConfig config = new CoordinatorConfig(port, baseDir.resolve("coordinator"),
                CoordinatorConfig.DEFAULT_REPLICATION_FACTOR, 1_000, 100, lostAfterMs, 100, 500, token)
                .withCatalog(CoordinatorConfig.DEFAULT_CATALOG_INTERVAL_MS, recover);
        CoordinatorServer coordinator = new CoordinatorServer(config);
        startDaemon("IT-Coordinator", coordinator::start);
        coordinator.awaitReady(5, TimeUnit.SECONDS);
        return coordinator;
    }

    /** Client config pointing at this cluster's Coordinator, with small chunks for fast tests. */
    ClientConfig client() {
        return ClientConfig.local(coordinatorPort).withClusterToken(token);
    }

    void awaitActiveNodes(int expected) throws InterruptedException {
        awaitTrue(() -> coordinator.countActiveNodes() >= expected,
                () -> "Only " + coordinator.countActiveNodes() + " of " + expected + " nodes registered in time");
    }

    static void awaitTrue(BooleanSupplier condition, java.util.function.Supplier<String> message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException(message.get());
            }
            Thread.sleep(20);
        }
    }

    private static void startDaemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void close() {
        for (NodeServer node : nodes) {
            try { node.shutdown(); } catch (Exception ignored) {}
        }
        try { coordinator.shutdown(); } catch (Exception ignored) {}
    }
}
