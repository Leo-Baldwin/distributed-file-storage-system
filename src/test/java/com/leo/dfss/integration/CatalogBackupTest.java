package com.leo.dfss.integration;

import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.DataKeys;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4: the Coordinator's catalog is backed up into the cluster, so losing the Coordinator's
 * machine doesn't lose the map of which chunks make up which files.
 */
class CatalogBackupTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private final DataKeys keys = DataKeys.generate();

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    private ClientConfig client(DataKeys k) {
        return cluster.client().withChunkSize(64 * 1024).withKeys(k);
    }

    private Path randomFile(String name, int size, long seed) throws IOException {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return Files.write(tempDir.resolve(name), b);
    }

    private long pointerGeneration(NodeServer n) {
        String json = n.readCatalogPointer();
        if (json == null) return 0;
        return new com.google.gson.Gson().fromJson(json, com.google.gson.JsonObject.class).get("generation").getAsLong();
    }

    private void backUpAndWaitForPointers(long generation) throws InterruptedException {
        cluster.coordinator.backUpCatalogNow();
        TestCluster.awaitTrue(() -> cluster.nodes.stream().allMatch(n -> pointerGeneration(n) >= generation),
                () -> "nodes didn't all receive catalog pointer generation " + generation);
    }

    @Test
    void afterLosingTheCoordinatorsData_everyFileIsRecoveredFromTheNodes() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path enc = randomFile("encrypted.bin", 300_000, 1);
        Path coded = randomFile("coded.bin", 200_000, 2);
        Path plain = Files.writeString(tempDir.resolve("public-notes.txt"), "not secret");
        String encId = new UploadOrchestratorClient(client(keys)).uploadFile(enc);
        String codedId = new UploadOrchestratorClient(client(keys)).uploadErasureCoded(coded, 2, 1);
        String plainId = new UploadOrchestratorClient(client(null)).uploadFile(plain);
        backUpAndWaitForPointers(1);

        // The Coordinator's machine dies with its disk; a replacement starts empty and recovers
        cluster.replaceCoordinatorAfterLosingItsData(true);
        cluster.awaitActiveNodes(3);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "catalog was never recovered");

        // Every file reads back exactly. Encrypted files also pass their manifest check, so the
        // restored catalog is genuine
        assertArrayEquals(Files.readAllBytes(enc), download(keys, encId, "e"));
        assertArrayEquals(Files.readAllBytes(coded), download(keys, codedId, "c"));
        assertEquals("not secret", new String(download(null, plainId, "p"), StandardCharsets.UTF_8));
        TestCluster.awaitTrue(() -> {
            var h = cluster.coordinator.health();
            return h.chunks() > 0 && h.healthy() == h.chunks();
        }, () -> "not healthy after recovery: " + cluster.coordinator.health());
    }

    @Test
    void aReplacementStartedWithoutTheFlag_adoptsTheClustersCatalog_ratherThanOverwritingIt() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        Path f = randomFile("f.bin", 1000, 3);
        String id = new UploadOrchestratorClient(client(keys)).uploadFile(f);
        backUpAndWaitForPointers(1);

        cluster.replaceCoordinatorAfterLosingItsData(false); // operator forgot --recover-catalog
        cluster.awaitActiveNodes(2);
        Path g = randomFile("g.bin", 1000, 30);
        String newId = new UploadOrchestratorClient(client(keys)).uploadFile(g);

        // The old catalog is merged in, the new file kept, and the next backup holds both
        TestCluster.awaitTrue(() -> {
            try {
                download(keys, id, "poll-" + System.nanoTime());
                return true;
            } catch (IOException e) {
                return false;
            }
        }, () -> "the cluster's catalog was not adopted");
        cluster.coordinator.backUpCatalogNow();
        backUpAndWaitForPointers(2);
        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "not recovered");
        assertArrayEquals(Files.readAllBytes(f), download(keys, id, "f"));
        assertArrayEquals(Files.readAllBytes(g), download(keys, newId, "g"));
    }

    @Test
    void aNodeWithANewerBackupThatRegistersLate_isStillMergedIn() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path a = randomFile("a.bin", 1000, 10);
        String aId = new UploadOrchestratorClient(client(keys)).uploadFile(a);
        backUpAndWaitForPointers(1);

        // Two nodes go down; a new file and a newer backup reach only the third
        NodeServer late = cluster.nodes.get(0);
        cluster.nodes.get(1).shutdown();
        cluster.nodes.get(2).shutdown();
        TestCluster.awaitTrue(() -> cluster.coordinator.countActiveNodes() == 1, () -> "nodes not marked down");
        Path b = randomFile("b.bin", 1000, 11);
        String bId = new UploadOrchestratorClient(client(keys)).uploadFile(b, 1);
        cluster.coordinator.backUpCatalogNow();
        TestCluster.awaitTrue(() -> pointerGeneration(late) >= 2, () -> "newer pointer not delivered");

        // The Coordinator is lost; the two older nodes return first and recovery completes
        late.shutdown();
        cluster.replaceCoordinatorAfterLosingItsData(true);
        cluster.restartNode(cluster.nodes.get(1));
        cluster.restartNode(cluster.nodes.get(2));
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "not recovered");
        assertArrayEquals(Files.readAllBytes(a), download(keys, aId, "a"));

        // Then the node holding the newest backup comes back: its newer files are merged in
        cluster.restartNode(late);
        TestCluster.awaitTrue(() -> {
            try {
                return Arrays.equals(Files.readAllBytes(b), download(keys, bId, "b-" + System.nanoTime()));
            } catch (IOException e) {
                return false;
            }
        }, () -> "the newer backup on the late node was never merged");
    }

    @Test
    void filesCommittedJustBeforeARestart_areStillBackedUp() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        new UploadOrchestratorClient(client(keys)).uploadFile(randomFile("x.bin", 1000, 12));
        backUpAndWaitForPointers(1);
        Path y = randomFile("y.bin", 1000, 13);
        String yId = new UploadOrchestratorClient(client(keys)).uploadFile(y);

        cluster.restartCoordinator(); // before the next scheduled backup
        cluster.awaitActiveNodes(2);
        backUpAndWaitForPointers(2);

        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "not recovered");
        assertArrayEquals(Files.readAllBytes(y), download(keys, yId, "y"));
    }

    @Test
    void recoveringWithNoBackupAnywhere_givesUpWithAWarning_ratherThanWaitingForever() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "still waiting forever");
        // and it works normally afterwards
        cluster.awaitActiveNodes(1);
        assertNotNull(new UploadOrchestratorClient(client(keys)).uploadFile(randomFile("z.bin", 100, 14)));
    }

    @Test
    void aForgedPointerWithAHigherGeneration_isIgnored() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        Path f = randomFile("f.bin", 100_000, 4);
        String id = new UploadOrchestratorClient(client(keys)).uploadFile(f);
        backUpAndWaitForPointers(1);

        // Someone without the cluster token plants a "newer" pointer on one node's disk
        Path pointers = cluster.nodes.get(0).getDataDir().resolve("catalog-pointers.json");
        String forged = Files.readString(pointers).replaceFirst("generation\\\\\":\\d+", "generation\\\\\":999");
        assertNotEquals(Files.readString(pointers), forged, "the forgery must actually change the file");
        Files.writeString(pointers, forged);

        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "catalog was never recovered");
        assertArrayEquals(Files.readAllBytes(f), download(keys, id, "f"));

        // The targeted node isn't left stuck behind the forgery: it accepts the next genuine backup
        new UploadOrchestratorClient(client(keys)).uploadFile(randomFile("after.bin", 1000, 40));
        cluster.coordinator.backUpCatalogNow();
        TestCluster.awaitTrue(() -> pointerGeneration(cluster.nodes.get(0)) >= 2, () -> "node stuck behind a forged pointer");
    }

    @Test
    void aBackupIsOnlyMadeWhenSomethingChanged_andNodesNeverGoBackwards() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        new UploadOrchestratorClient(client(keys)).uploadFile(randomFile("a.bin", 1000, 5));
        backUpAndWaitForPointers(1);
        cluster.coordinator.backUpCatalogNow(); // nothing changed
        Thread.sleep(500);
        assertEquals(1, pointerGeneration(cluster.nodes.get(0)));

        new UploadOrchestratorClient(client(keys)).uploadFile(randomFile("b.bin", 1000, 6));
        backUpAndWaitForPointers(2);
    }

    @Test
    void theBackup_isEncrypted_soItCantBeReadWithoutTheClusterToken() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        new UploadOrchestratorClient(client(null)).uploadFile(
                Files.writeString(tempDir.resolve("my-unencrypted-file-name.txt"), "x"));
        backUpAndWaitForPointers(1);

        // Reassemble the backup straight from a node's disk, as someone holding the disk could
        NodeServer node = cluster.nodes.get(0);
        var pointer = new com.google.gson.Gson().fromJson(node.readCatalogPointer(), com.google.gson.JsonObject.class);
        assertTrue(pointer.get("encrypted").getAsBoolean());
        java.io.ByteArrayOutputStream blob = new java.io.ByteArrayOutputStream();
        for (var h : pointer.getAsJsonArray("chunkHashes")) {
            String hash = h.getAsString();
            blob.writeBytes(Files.readAllBytes(node.getDataDir().resolve("chunks")
                    .resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash)));
        }
        // Compressed but unencrypted, it would simply decompress and reveal the catalog
        String readable;
        try (var gz = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(blob.toByteArray()))) {
            readable = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException expected) {
            return; // not a gzip stream: it's ciphertext
        }
        fail("the catalog backup is readable without the cluster token: " + readable.substring(0, Math.min(80, readable.length())));
    }

    private byte[] download(DataKeys k, String id, String dir) throws IOException {
        Path out = new DownloadOrchestratorClient(client(k), k == null).downloadFile(id, tempDir.resolve("out-" + dir));
        return Files.readAllBytes(out);
    }
}
