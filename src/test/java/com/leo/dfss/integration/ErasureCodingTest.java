package com.leo.dfss.integration;

import com.leo.dfss.cli.Dfs;
import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.coordinator.NodeInfo;
import com.leo.dfss.coordinator.RepairPlanner;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Erasure-coded storage: each chunk is k data + m parity shards on k + m different machines.
 */
class ErasureCodingTest {

    static final int CHUNK = 256 * 1024;

    @TempDir
    Path tempDir;

    private TestCluster cluster;

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    @Test
    void eachShardGoesToADifferentMachine_atOneAndAHalfTimesTheStorage() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 6);
        Path input = randomFile("a.bin", 3_000_000, 1); // 12 chunks
        String fileId = uploader().uploadErasureCoded(input, 4, 2);

        // Every machine holds exactly one shard of every stripe
        for (NodeServer n : cluster.nodes) {
            assertEquals(12, cluster.coordinator.getChunkLocations().chunkCount(n.getNodeId()));
        }
        long stored = cluster.nodes.stream().mapToLong(NodeServer::usedBytes).sum();
        double overhead = (double) stored / Files.size(input);
        assertTrue(overhead > 1.49 && overhead < 1.52, "4+2 should cost 1.5x, was " + overhead);

        assertArrayEquals(Files.readAllBytes(input), download(fileId));
    }

    @Test
    void anyTwoMachinesCanBeLost_andTheFileIsStillReadable() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 6);
        Path input = randomFile("b.bin", 2_000_000, 2);
        String fileId = uploader().uploadErasureCoded(input, 4, 2);

        // Stop two machines holding data shards, so reading needs parity and decoding
        List<String> dataShardHolders = holdersOfShards(fileId, 0, 1);
        for (NodeServer n : cluster.nodes) {
            if (dataShardHolders.contains(n.getNodeId())) n.shutdown();
        }

        assertArrayEquals(Files.readAllBytes(input), download(fileId));
    }

    @Test
    void lostShards_areRebuiltOnOtherMachines() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 8); // 6 for the stripe + 2 spare
        Path input = randomFile("c.bin", 1_500_000, 3);
        String fileId = uploader().uploadErasureCoded(input, 4, 2);
        List<String> original = cluster.nodes.stream()
                .filter(n -> cluster.coordinator.getChunkLocations().chunkCount(n.getNodeId()) > 0)
                .map(NodeServer::getNodeId).toList();
        assertEquals(6, original.size());

        // Lose two machines for good: their shards must be rebuilt on the two spares
        killAndAwaitLost(original.get(0));
        killAndAwaitLost(original.get(1));
        TestCluster.awaitTrue(() -> {
            RepairPlanner.Health h = cluster.coordinator.health();
            return h.chunks() > 0 && h.healthy() == h.chunks() && h.tasksInFlight() == 0;
        }, () -> "shards were not rebuilt: " + cluster.coordinator.health());
        assertEveryStripeOnSixDistinctLiveMachines(fileId);

        // Prove the rebuilt shards are real: lose two MORE original machines. Only 4 shards per
        // stripe remain, and two of them exist only because they were rebuilt
        stop(original.get(2));
        stop(original.get(3));
        assertArrayEquals(Files.readAllBytes(input), download(fileId));
    }

    @Test
    void identicalShards_eachNeedTheirOwnMachine() throws Exception {
        // An all-zero chunk encodes to six identical all-zero shards: one hash for the whole stripe
        cluster = TestCluster.start(tempDir.resolve("cluster"), 8);
        Path zeros = Files.write(tempDir.resolve("sparse.bin"), new byte[CHUNK]);
        String fileId = uploader().uploadErasureCoded(zeros, 4, 2);
        String shardHash = cluster.coordinator.getFileShards(fileId).get(0).get(0);
        assertEquals(1, new HashSet<>(cluster.coordinator.getFileShards(fileId).get(0)).size());
        assertEquals(6, liveDomainsHolding(shardHash));

        // Lose two machines. The surviving copies are the same blob, but each covers only ONE shard
        // index, so two indexes are uncovered and must be rebuilt on the spare machines
        List<String> holders = new ArrayList<>(cluster.coordinator.getChunkLocations().nodesFor(shardHash));
        killAndAwaitLost(holders.get(0));
        killAndAwaitLost(holders.get(1));
        TestCluster.awaitTrue(() -> liveDomainsHolding(shardHash) == 6 && cluster.coordinator.health().healthy() == 1,
                () -> "only " + liveDomainsHolding(shardHash) + " machines hold the stripe: " + cluster.coordinator.health());

        assertArrayEquals(new byte[CHUNK], download(fileId));
    }

    private long liveDomainsHolding(String hash) {
        return cluster.coordinator.getChunkLocations().nodesFor(hash).stream()
                .map(id -> cluster.coordinator.getNodes().get(id))
                .filter(n -> n.getStatus() == NodeInfo.Status.UP)
                .map(NodeInfo::getFailureDomain)
                .distinct().count();
    }

    @Test
    void aCorruptShard_isDetected_andTheChunkIsDecodedFromOthers() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 6);
        Path input = randomFile("d.bin", 1_000_000, 4);
        String fileId = uploader().uploadErasureCoded(input, 4, 2);

        // Flip a bit in every data shard 0 (on whichever machine holds them)
        Set<String> shard0 = new HashSet<>();
        for (List<String> stripe : cluster.coordinator.getFileShards(fileId)) shard0.add(stripe.get(0));
        int corrupted = 0;
        for (NodeServer n : cluster.nodes) {
            for (Path p : chunkFiles(n)) {
                if (shard0.contains(p.getFileName().toString())) {
                    byte[] b = Files.readAllBytes(p);
                    b[0] ^= 1;
                    Files.write(p, b);
                    corrupted++;
                }
            }
        }
        assertEquals(shard0.size(), corrupted);

        assertArrayEquals(Files.readAllBytes(input), download(fileId));
    }

    @Test
    void tooFewMachines_isAClearError() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> uploader().uploadErasureCoded(randomFile("e.bin", 1000, 5), 4, 2));
        assertTrue(e.getMessage().contains("needs 6 machines"), e.getMessage());
    }

    @Test
    void stripesSurviveACoordinatorRestart() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path input = randomFile("f.bin", 700_000, 6);
        String fileId = uploader().uploadErasureCoded(input, 2, 1);

        cluster.restartCoordinator();
        cluster.awaitActiveNodes(3);

        assertArrayEquals(Files.readAllBytes(input), download(fileId));
        TestCluster.awaitTrue(() -> cluster.coordinator.health().healthy() == 3,
                () -> "stripes not counted after restart: " + cluster.coordinator.health());
    }

    @Test
    void theCli_canStoreAFileWithErasureCoding() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        String coordinator = "localhost:" + cluster.coordinator.getPort();
        Path input = randomFile("g.bin", 500_000, 7);

        assertEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "--chunk-size-kib", "256",
                "--erasure", "2+1", input.toString()));
        assertNotEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "--erasure", "nonsense", input.toString()));
        assertNotEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "--erasure", "2+1", "--copies", "2",
                input.toString()));
        assertEquals(2, cluster.coordinator.health().chunks(), "2 chunks of 256 KiB, each a 2+1 stripe");
    }

    // ----------------------------------------------------------------- helpers

    private UploadOrchestratorClient uploader() {
        return new UploadOrchestratorClient(client());
    }

    private ClientConfig client() {
        return cluster.client().withChunkSize(CHUNK);
    }

    private byte[] download(String fileId) throws IOException {
        Path out = new DownloadOrchestratorClient(client()).downloadFile(fileId, tempDir.resolve("out-" + System.nanoTime()));
        return Files.readAllBytes(out);
    }

    /** IDs of the nodes holding the given shard indexes of the file's first stripe. */
    private List<String> holdersOfShards(String fileId, int... indexes) {
        List<String> stripe = cluster.coordinator.getFileShards(fileId).get(0);
        List<String> holders = new ArrayList<>();
        for (int i : indexes) {
            holders.addAll(cluster.coordinator.getChunkLocations().nodesFor(stripe.get(i)));
        }
        return holders;
    }

    private void assertEveryStripeOnSixDistinctLiveMachines(String fileId) {
        for (List<String> stripe : cluster.coordinator.getFileShards(fileId)) {
            Set<String> domains = new HashSet<>();
            for (String shard : stripe) {
                cluster.coordinator.getChunkLocations().nodesFor(shard).stream()
                        .map(id -> cluster.coordinator.getNodes().get(id))
                        .filter(n -> n.getStatus() == NodeInfo.Status.UP)
                        .forEach(n -> domains.add(n.getFailureDomain()));
            }
            assertEquals(6, domains.size(), "a stripe's shards must sit on 6 different live machines");
        }
    }

    private NodeServer node(String id) {
        return cluster.nodes.stream().filter(n -> n.getNodeId().equals(id)).findFirst().orElseThrow();
    }

    private void stop(String nodeId) {
        node(nodeId).shutdown();
    }

    private void killAndAwaitLost(String nodeId) throws InterruptedException {
        stop(nodeId);
        TestCluster.awaitTrue(() -> cluster.coordinator.getNodes().get(nodeId)
                        .isLost(System.currentTimeMillis(), TestCluster.FAST_LOST_AFTER_MS),
                () -> "node " + nodeId + " was never declared lost");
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
                    .filter(p -> ChunkHashes.isValid(p.getFileName().toString()))
                    .toList();
        }
    }
}
