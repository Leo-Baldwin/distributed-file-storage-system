package com.leo.dfss.integration;

import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.coordinator.NodeInfo;
import com.leo.dfss.coordinator.RepairPlanner;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 3: the cluster keeps every chunk at its required number of copies by itself.
 */
class ReplicationEngineTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    @Test
    void lostHost_itsCopiesAreRecreatedElsewhere() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 4);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        Path input = randomFile("a.bin", 500_000, 1);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input); // 3 copies on 4 hosts

        NodeServer victim = holdingNode();
        killAndAwaitLost(victim);

        // Every chunk gets back to 3 copies on the 3 surviving hosts
        awaitHealthy(3, "copies were not restored after losing a host");
        assertEveryChunkHasLiveCopies(3);
        assertTrue(cluster.coordinator.health().repairsCompleted() > 0);

        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void losingHostsOneAfterAnother_neverLosesData() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 5);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        Path input = randomFile("b.bin", 400_000, 2);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input);

        killAndAwaitLost(holdingNode());
        awaitHealthy(3, "first loss not repaired");
        killAndAwaitLost(holdingNode());
        awaitHealthy(3, "second loss not repaired");

        // Two of the original holders are gone, yet every chunk still has 3 live copies
        assertEveryChunkHasLiveCopies(3);
        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void aNewHost_receivesTheCopiesThatCouldNotBePlacedBefore() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        new UploadOrchestratorClient(client).uploadFile(randomFile("c.bin", 200_000, 3)); // wants 3, only 2 hosts

        cluster.coordinator.runRepairCycle();
        RepairPlanner.Health before = cluster.coordinator.health();
        assertEquals(before.chunks(), before.underReplicated(), "only 2 of 3 copies possible so far");

        NodeServer newcomer = cluster.addNode("test-domain-new");
        cluster.awaitActiveNodes(3);

        awaitHealthy(3, "the new host was not given the missing copies");
        assertEquals(before.chunks(), cluster.coordinator.getChunkLocations().chunkCount(newcomer.getNodeId()));
    }

    @Test
    void corruptCopy_foundByScrubbing_isReplaced() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        Path input = randomFile("d.bin", 300_000, 4);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input, 2);

        NodeServer node = cluster.nodes.get(0);
        Path chunk = chunkFiles(node).get(0);
        byte[] good = Files.readAllBytes(chunk);
        byte[] bad = good.clone();
        bad[bad.length / 2] ^= 0x01; // a single flipped bit, as from a failing disk
        Files.write(chunk, bad);

        assertEquals(1, node.scrubNow(), "scrubbing should find exactly the one corrupt chunk");
        assertFalse(Files.exists(chunk), "the corrupt copy is deleted");

        // The repair loop restores the missing copy from the healthy one on the other node
        TestCluster.awaitTrue(() -> Files.exists(chunk), () -> "the corrupt copy was not replaced");
        assertArrayEquals(good, Files.readAllBytes(chunk));
        awaitHealthy(2, "cluster not healthy after the repair");
        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void eachFile_getsTheNumberOfCopiesItAskedFor() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 4);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        UploadOrchestratorClient uploader = new UploadOrchestratorClient(client);

        uploader.uploadFile(randomFile("two.bin", 100_000, 5), 2);
        assertEquals(2, holderCount(chunkHashesOf("two.bin")));

        uploader.uploadFile(randomFile("four.bin", 100_000, 6), 4);
        assertEquals(4, holderCount(chunkHashesOf("four.bin")));
    }

    @Test
    void repairs_neverPutTwoCopiesOnTheSameMachine() throws Exception {
        // Three machines (domains 1-3), and a second node on machine 1 (e.g. a second disk)
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        NodeServer secondDiskOnMachine1 = cluster.addNode("test-domain-1");
        cluster.awaitActiveNodes(4);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        new UploadOrchestratorClient(client).uploadFile(randomFile("f.bin", 200_000, 8)); // one copy per machine

        // Lose machine 2. Only machines 1 and 3 remain, and both already hold a copy
        NodeServer machine2 = cluster.nodes.get(1);
        killAndAwaitLost(machine2);
        for (int i = 0; i < 10; i++) {
            cluster.coordinator.runRepairCycle();
            Thread.sleep(50);
        }

        // Correct behaviour: stay at 2 copies (on 2 machines) rather than fake a third copy on
        // machine 1's second disk, which would fail together with the first
        RepairPlanner.Health h = cluster.coordinator.health();
        assertEquals(h.chunks(), h.underReplicated(), "copies can't be restored without a third machine");
        assertEquals(0, cluster.coordinator.getChunkLocations().chunkCount(secondDiskOnMachine1.getNodeId()));
    }

    @Test
    void briefOutage_withinTheGracePeriod_triggersNoRepairs() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 4, 60_000); // a host may be down for a minute
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        new UploadOrchestratorClient(client).uploadFile(randomFile("e.bin", 200_000, 7));

        NodeServer victim = holdingNode();
        victim.shutdown();
        TestCluster.awaitTrue(() -> cluster.coordinator.getNodes().get(victim.getNodeId()).getStatus() == NodeInfo.Status.DOWN,
                () -> "node was never marked down");
        for (int i = 0; i < 5; i++) {
            cluster.coordinator.runRepairCycle();
        }

        RepairPlanner.Health h = cluster.coordinator.health();
        assertEquals(0, h.tasksInFlight() + h.repairsCompleted(), "a node rebooting shouldn't trigger re-replication");
        assertEquals(h.chunks(), h.healthy(), "copies on a node within its grace period still count");
    }

    @Test
    void aReturningHost_hasItsSurplusCopiesCleanedUp() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 4);
        ClientConfig client = cluster.client().withChunkSize(64 * 1024);
        Path input = randomFile("g.bin", 300_000, 9);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input);

        NodeServer traveller = holdingNode();
        killAndAwaitLost(traveller);
        awaitHealthy(3, "loss not repaired"); // the 4th host now holds the copies instead

        // The lost host comes back with its old copies: 4 live copies of each chunk
        cluster.restartNode(traveller);
        cluster.awaitActiveNodes(4);

        // Wait for the removal itself: "exactly 3 copies" is also briefly true before the returning
        // host has reported its old copies, when nothing has been removed yet
        TestCluster.awaitTrue(() -> cluster.coordinator.health().surplusRemoved() > 0
                        && everyChunkHasExactlyLiveCopies(3) && cluster.coordinator.health().tasksInFlight() == 0,
                () -> "surplus copies were not removed: " + cluster.coordinator.health());
        assertTrue(cluster.coordinator.health().surplusRemoved() > 0);
        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void aNewEmptyHost_takesOverDataUntilStorageIsBalanced() throws Exception {
        long quota = 10_000_000; // each node may store 10 MB
        cluster = TestCluster.start(tempDir.resolve("cluster"), 0);
        NodeServer first = cluster.addNode("machine-a", quota);
        cluster.awaitActiveNodes(1);
        ClientConfig client = cluster.client().withChunkSize(256 * 1024);
        Path input = randomFile("h.bin", 6_000_000, 10);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input, 1); // 60% of the first node

        NodeServer second = cluster.addNode("machine-b", quota);
        cluster.awaitActiveNodes(2);

        // Chunks move until the two nodes are within the 10-point threshold (allowing one chunk of slack)
        TestCluster.awaitTrue(() -> {
            double gap = Math.abs(fill(first, quota) - fill(second, quota));
            return gap <= 0.10 + 0.03 && cluster.coordinator.health().tasksInFlight() == 0;
        }, () -> "not balanced: " + fill(first, quota) + " vs " + fill(second, quota));

        RepairPlanner.Health h = cluster.coordinator.health();
        assertTrue(h.movesCompleted() > 0, "rebalancing should move chunks");
        assertEquals(h.chunks(), h.healthy(), "a move never leaves a chunk short of copies");
        assertTrue(first.getConfig().quotaBytes() >= first.usedBytes());
        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void rebalancing_neverDropsAChunkBelowItsCopyCount() throws Exception {
        long quota = 10_000_000;
        cluster = TestCluster.start(tempDir.resolve("cluster"), 0);
        NodeServer a = cluster.addNode("machine-a", quota);
        NodeServer b = cluster.addNode("machine-b", quota);
        cluster.awaitActiveNodes(2);
        ClientConfig client = cluster.client().withChunkSize(256 * 1024);
        Path input = randomFile("i.bin", 4_000_000, 12);
        String fileId = new UploadOrchestratorClient(client).uploadFile(input, 2); // both machines 40% full

        // Watch every chunk's live copy count throughout the rebalancing that follows
        List<String> hashes = chunkHashesOf("i.bin", 256 * 1024);
        java.util.concurrent.atomic.AtomicLong minCopies = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        java.util.concurrent.atomic.AtomicBoolean watching = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread watcher = new Thread(() -> {
            while (watching.get()) {
                for (String h : hashes) {
                    minCopies.accumulateAndGet(liveHolders(h), Math::min);
                }
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        });
        watcher.start();

        NodeServer c = cluster.addNode("machine-c", quota); // empty: should take a share
        cluster.awaitActiveNodes(3);
        try {
            TestCluster.awaitTrue(() -> cluster.coordinator.health().movesCompleted() >= 3
                            && cluster.coordinator.health().surplusRemoved() >= 3
                            && cluster.coordinator.health().tasksInFlight() == 0,
                    () -> "no rebalancing happened: " + cluster.coordinator.health());
        } finally {
            watching.set(false);
            watcher.join();
        }

        assertEquals(2, minCopies.get(), "copy first, delete after: never fewer than 2 live copies");
        assertTrue(cluster.coordinator.getChunkLocations().chunkCount(c.getNodeId()) > 0);
        assertTrue(a.usedBytes() < 4_000_000 || b.usedBytes() < 4_000_000, "a full machine gave up some data");
        assertArrayEquals(Files.readAllBytes(input), download(client, fileId));
    }

    @Test
    void aNodeAtItsQuota_refusesMoreData() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 0);
        cluster.addNode("tiny", 100_000);
        cluster.awaitActiveNodes(1);

        RuntimeException e = assertThrows(RuntimeException.class, () -> new UploadOrchestratorClient(
                cluster.client().withChunkSize(64 * 1024)).uploadFile(randomFile("big.bin", 1_000_000, 11), 1));
        assertTrue(String.valueOf(e.getMessage()).contains("full"), e.getMessage());
    }

    // ----------------------------------------------------------------- helpers

    private static double fill(NodeServer node, long quota) {
        return (double) node.usedBytes() / quota;
    }

    private boolean everyChunkHasExactlyLiveCopies(int copies) {
        return allChunkHashesHeldByLiveNodes().stream().allMatch(h -> liveHolders(h) == copies);
    }

    /** Hashes of chunks on running nodes (stopped nodes' leftover files are ignored). */
    private List<String> allChunkHashesHeldByLiveNodes() {
        return cluster.nodes.stream()
                .filter(n -> cluster.coordinator.getNodes().get(n.getNodeId()).getStatus() == NodeInfo.Status.UP)
                .flatMap(n -> cluster.coordinator.getChunkLocations().hashesOf(n.getNodeId()).stream())
                .distinct()
                .toList();
    }

    /** A node that currently holds at least one chunk (and is still running). */
    private NodeServer holdingNode() {
        CoordinatorServer c = cluster.coordinator;
        return cluster.nodes.stream()
                .filter(n -> c.getNodes().get(n.getNodeId()).getStatus() == NodeInfo.Status.UP)
                .filter(n -> c.getChunkLocations().chunkCount(n.getNodeId()) > 0)
                .findFirst().orElseThrow();
    }

    /**
     * Stops a node and waits until the Coordinator has declared it lost. Without this wait, a
     * "copies are restored" check could pass before the failure was even noticed.
     */
    private void killAndAwaitLost(NodeServer node) throws InterruptedException {
        node.shutdown();
        TestCluster.awaitTrue(() -> cluster.coordinator.getNodes().get(node.getNodeId())
                        .isLost(System.currentTimeMillis(), TestCluster.FAST_LOST_AFTER_MS),
                () -> "node " + node.getNodeId() + " was never declared lost");
        assertFalse(everyChunkHasLiveCopies(3), "losing a holder must leave some chunk short of copies");
    }

    private void awaitHealthy(int copies, String message) throws InterruptedException {
        TestCluster.awaitTrue(() -> {
            RepairPlanner.Health h = cluster.coordinator.health();
            return h.chunks() > 0 && h.healthy() == h.chunks() && h.tasksInFlight() == 0
                    && everyChunkHasLiveCopies(copies);
        }, () -> message + ": " + cluster.coordinator.health());
    }

    private boolean everyChunkHasLiveCopies(int copies) {
        return allChunkHashes().stream().allMatch(h -> liveHolders(h) >= copies);
    }

    private void assertEveryChunkHasLiveCopies(int copies) {
        for (String hash : allChunkHashes()) {
            assertTrue(liveHolders(hash) >= copies, "chunk " + hash + " has only " + liveHolders(hash) + " live copies");
        }
    }

    private long liveHolders(String hash) {
        return cluster.coordinator.getChunkLocations().nodesFor(hash).stream()
                .map(id -> cluster.coordinator.getNodes().get(id))
                .filter(n -> n != null && n.getStatus() == NodeInfo.Status.UP)
                .count();
    }

    /** Distinct holder count, asserting every chunk of the file has the same number. */
    private int holderCount(List<String> hashes) {
        int count = cluster.coordinator.getChunkLocations().nodesFor(hashes.get(0)).size();
        for (String h : hashes) {
            assertEquals(count, cluster.coordinator.getChunkLocations().nodesFor(h).size());
        }
        return count;
    }

    private List<String> allChunkHashes() {
        return cluster.nodes.stream()
                .flatMap(n -> {
                    try {
                        return chunkFiles(n).stream();
                    } catch (IOException e) {
                        return Stream.empty();
                    }
                })
                .map(p -> p.getFileName().toString())
                .distinct()
                .toList();
    }

    private List<String> chunkHashesOf(String fileName) throws IOException {
        return chunkHashesOf(fileName, 64 * 1024);
    }

    private List<String> chunkHashesOf(String fileName, int chunkSize) throws IOException {
        byte[] data = Files.readAllBytes(tempDir.resolve(fileName));
        List<String> hashes = new java.util.ArrayList<>();
        for (int off = 0; off < data.length; off += chunkSize) {
            hashes.add(com.leo.dfss.common.ChunkHashes.sha256Hex(
                    java.util.Arrays.copyOfRange(data, off, Math.min(data.length, off + chunkSize))));
        }
        return hashes;
    }

    private byte[] download(ClientConfig client, String fileId) throws IOException {
        return Files.readAllBytes(new DownloadOrchestratorClient(client).downloadFile(fileId, tempDir.resolve("out")));
    }

    private Path randomFile(String name, int size, long seed) throws IOException {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return Files.write(tempDir.resolve(name), bytes);
    }

    private static List<Path> chunkFiles(NodeServer node) throws IOException {
        Path chunks = node.getDataDir().resolve("chunks");
        if (!Files.exists(chunks)) return List.of();
        try (Stream<Path> files = Files.walk(chunks)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().length() == 64)
                    .sorted()
                    .toList();
        }
    }
}
