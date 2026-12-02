package com.leo.dfss.integration;

import com.leo.dfss.client.BackupClient;
import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.NodeSession;
import com.leo.dfss.client.SnapshotClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.crypto.DataKeys;
import com.leo.dfss.meta.CatalogSnapshot;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Garbage collection frees only what nothing needs, with a 1 s grace period (6 h by default). */
class GarbageCollectionTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private final DataKeys keys = DataKeys.generate();

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private void pastGrace() throws InterruptedException {
        Thread.sleep(TestCluster.GC_GRACE_MS + 300);
    }

    private boolean anyNodeHolds(String hash) {
        return !cluster.coordinator.getChunkLocations().nodesFor(hash).isEmpty();
    }

    @Test
    void freesExactlyWhatOnlyAForgottenSnapshotNeeded() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path plain = Files.write(tempDir.resolve("plain.bin"), random(200_000, 1));
        String fileId = new UploadOrchestratorClient(cluster.client().withChunkSize(64 * 1024)).uploadFile(plain);

        Path folder = Files.createDirectories(tempDir.resolve("folder"));
        Files.write(folder.resolve("kept.bin"), random(1_500_000, 2));
        Files.write(folder.resolve("dropped.bin"), random(1_500_000, 3));
        BackupClient backup = new BackupClient(cluster.client().withKeys(keys));
        String first = backup.backup(folder, "h").snapshotId();
        Files.delete(folder.resolve("dropped.bin"));
        String second = backup.backup(folder, "h").snapshotId();

        CatalogSnapshot.SnapshotEntry s1 = cluster.coordinator.getSnapshot(first).orElseThrow();
        CatalogSnapshot.SnapshotEntry s2 = cluster.coordinator.getSnapshot(second).orElseThrow();
        Set<String> onlyFirst = new HashSet<>(s1.dataHashes());
        onlyFirst.addAll(s1.manifestHashes());
        onlyFirst.removeAll(s2.dataHashes());
        onlyFirst.removeAll(s2.manifestHashes());
        assertFalse(onlyFirst.isEmpty());

        SnapshotClient snapshots = new SnapshotClient(cluster.client().withKeys(keys));
        snapshots.forget(List.of(first));
        pastGrace();
        CoordinatorServer.GcResult dry = cluster.coordinator.collectGarbage(true);
        assertTrue(dry.ran(), dry.message());
        assertEquals(onlyFirst.size(), dry.candidates(), "exactly the forgotten snapshot's own chunks");

        CoordinatorServer.GcResult r = cluster.coordinator.collectGarbage(false);
        assertEquals(onlyFirst.size(), r.candidates());
        TestCluster.awaitTrue(() -> onlyFirst.stream().noneMatch(this::anyNodeHolds), () -> "the freed chunks are still held");

        // Everything still needed is intact
        assertArrayEquals(Files.readAllBytes(plain),
                Files.readAllBytes(new DownloadOrchestratorClient(cluster.client()).downloadFile(fileId, tempDir.resolve("f"))));
        Path out = tempDir.resolve("restored");
        snapshots.restore(second, out, null);
        assertArrayEquals(Files.readAllBytes(folder.resolve("kept.bin")), Files.readAllBytes(out.resolve("kept.bin")));
        CoordinatorServer.CheckReport check = cluster.coordinator.check();
        assertTrue(check.damagedFiles().isEmpty() && check.damagedSnapshots().isEmpty(), check.toString());
        assertEquals(0, cluster.coordinator.collectGarbage(true).candidates(), "nothing more to free");
    }

    @Test
    void aChunkHeldOnlyByAnOfflineNode_isNotReportedPresent() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        NodeServer node = cluster.nodes.get(0);
        byte[] data = random(3000, 7);
        String h = ChunkHashes.sha256Hex(data);
        try (NodeSession s = NodeSession.open("127.0.0.1", node.getPort(), cluster.token)) {
            s.uploadChunk(h, data);
        }
        TestCluster.awaitTrue(() -> anyNodeHolds(h), () -> "not reported");
        assertTrue(cluster.coordinator.chunksPresent(List.of(h))[0]);
        node.shutdown();
        TestCluster.awaitTrue(() -> cluster.coordinator.countActiveNodes() == 1, () -> "node never marked down");
        assertFalse(cluster.coordinator.chunksPresent(List.of(h))[0], "a backup must upload it again, not rely on it");
    }

    @Test
    void refusesRightAfterACoordinatorRestart() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        cluster.restartCoordinator();
        // Straight after: it hasn't heard from the nodes, nor led for a grace period
        CoordinatorServer.GcResult r = cluster.coordinator.collectGarbage(false);
        assertFalse(r.ran(), "must not collect straight after a restart: " + r.message());
    }

    @Test
    void anAbandonedUpload_isReclaimedOnlyAfterTheGracePeriod_andAChunkAClientWasToldAbout_isKept() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        pastGrace(); // past the coordinator's own start-up wait
        NodeServer node = cluster.nodes.get(0);
        byte[] abandoned = random(5000, 4), toldAbout = random(5000, 5);
        String a = ChunkHashes.sha256Hex(abandoned), t = ChunkHashes.sha256Hex(toldAbout);
        try (NodeSession s = NodeSession.open("127.0.0.1", node.getPort(), cluster.token)) {
            s.uploadChunk(a, abandoned); // stored but never committed: nothing refers to it
            s.uploadChunk(t, toldAbout);
        }
        TestCluster.awaitTrue(() -> anyNodeHolds(a) && anyNodeHolds(t), () -> "chunks not reported");
        assertEquals(0, cluster.coordinator.collectGarbage(false).candidates(), "too new to collect");

        pastGrace();
        cluster.coordinator.chunksPresent(List.of(t)); // a backup was told "already stored": it will refer to it
        CoordinatorServer.GcResult r = cluster.coordinator.collectGarbage(false);
        assertEquals(1, r.candidates(), "only the abandoned one");
        assertFalse(cluster.coordinator.chunksPresent(List.of(a))[0], "a chunk being collected is reported absent");
        TestCluster.awaitTrue(() -> !anyNodeHolds(a), () -> "the abandoned chunk was not reclaimed");
        assertTrue(anyNodeHolds(t), "the chunk a client was told about must stay");
    }
}
