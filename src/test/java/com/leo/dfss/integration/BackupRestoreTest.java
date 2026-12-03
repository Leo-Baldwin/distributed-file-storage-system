package com.leo.dfss.integration;

import com.leo.dfss.client.BackupClient;
import com.leo.dfss.client.SnapshotClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.DataKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Folder backups as snapshots, on a real in-process cluster, with generated data only. */
class BackupRestoreTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private final DataKeys keys = DataKeys.generate();

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    private ClientConfig client() {
        return cluster.client().withKeys(keys);
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    /** A small tree: nested folders, an empty file, a big file, a link, specific permissions and times. */
    private Path makeTree() throws IOException {
        Path src = tempDir.resolve("src");
        Files.createDirectories(src.resolve("docs/deep"));
        Files.createDirectories(src.resolve("empty-dir"));
        Files.write(src.resolve("docs/notes.txt"), "hello backups\n".getBytes());
        Files.write(src.resolve("docs/deep/big.bin"), random(6_000_000, 1));
        Files.write(src.resolve("empty.txt"), new byte[0]);
        Files.write(src.resolve("secret.key"), random(300, 2));
        Files.setPosixFilePermissions(src.resolve("secret.key"), PosixFilePermissions.fromString("rw-------"));
        Files.write(src.resolve("run.sh"), "#!/bin/sh\necho hi\n".getBytes());
        Files.setPosixFilePermissions(src.resolve("run.sh"), PosixFilePermissions.fromString("rwxr-x---"));
        Files.createSymbolicLink(src.resolve("link-to-notes"), Path.of("docs/notes.txt"));
        Files.setLastModifiedTime(src.resolve("docs/notes.txt"), FileTime.fromMillis(1_600_000_000_000L));
        return src;
    }

    /** Asserts two trees match: same entries, bytes, permissions, file times and link targets. */
    private static void assertSameTree(Path expected, Path actual) throws IOException {
        List<String> a = listing(expected), b = listing(actual);
        assertEquals(a, b);
        for (String rel : a) {
            Path x = expected.resolve(rel), y = actual.resolve(rel);
            if (Files.isSymbolicLink(x)) {
                assertTrue(Files.isSymbolicLink(y), rel + " should be a link");
                assertEquals(Files.readSymbolicLink(x), Files.readSymbolicLink(y));
                continue;
            }
            assertEquals(Files.getPosixFilePermissions(x, LinkOption.NOFOLLOW_LINKS),
                    Files.getPosixFilePermissions(y, LinkOption.NOFOLLOW_LINKS), rel + " permissions");
            if (Files.isRegularFile(x, LinkOption.NOFOLLOW_LINKS)) {
                assertArrayEquals(Files.readAllBytes(x), Files.readAllBytes(y), rel + " contents");
                assertEquals(Files.getLastModifiedTime(x).toMillis() / 1000, Files.getLastModifiedTime(y).toMillis() / 1000,
                        rel + " modified time");
            }
        }
    }

    private static List<String> listing(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p -> !p.equals(root)).forEach(p -> out.add(root.relativize(p).toString()));
        }
        out.sort(null);
        return out;
    }

    @Test
    void aFolder_isBackedUpAndRestoredExactly() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        BackupClient.Result r = new BackupClient(client()).backup(src, "test-host");
        assertEquals(5, r.files());
        assertEquals(1, r.symlinks());

        SnapshotClient snapshots = new SnapshotClient(client());
        List<SnapshotClient.Listed> list = snapshots.list();
        assertEquals(1, list.size());
        assertEquals("test-host", list.get(0).label().host());
        assertEquals(src.toRealPath().toString(), list.get(0).label().path());
        assertEquals(r.snapshotId(), snapshots.resolve("latest"));

        Path out = tempDir.resolve("restored");
        snapshots.restore(snapshots.resolve(r.snapshotId().substring(0, 8)), out, null);
        assertSameTree(src, out);

        Path part = tempDir.resolve("only-docs");
        snapshots.restore(r.snapshotId(), part, "docs");
        assertArrayEquals(Files.readAllBytes(src.resolve("docs/deep/big.bin")), Files.readAllBytes(part.resolve("docs/deep/big.bin")));
        assertFalse(Files.exists(part.resolve("secret.key")));
    }

    @Test
    void theNextBackup_onlyReadsAndUploadsWhatChanged() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        BackupClient backup = new BackupClient(client());
        BackupClient.Result first = backup.backup(src, "test-host");

        Files.write(src.resolve("docs/notes.txt"), "hello backups, edited\n".getBytes());
        BackupClient.Result second = backup.backup(src, "test-host");
        assertEquals(1, second.filesRead(), "only the changed file is read again");
        assertTrue(second.chunksUploaded() <= 2, "the edited chunk and the new manifest: " + second.chunksUploaded());

        // An insertion in the middle of a 6 MB file: content-defined chunking re-uploads only around it
        Path big = src.resolve("docs/deep/big.bin");
        byte[] old = Files.readAllBytes(big);
        byte[] edited = new byte[old.length + 50];
        System.arraycopy(old, 0, edited, 0, 3_000_000);
        System.arraycopy(random(50, 9), 0, edited, 3_000_000, 50);
        System.arraycopy(old, 3_000_000, edited, 3_000_050, old.length - 3_000_000);
        Files.write(big, edited);
        BackupClient.Result third = backup.backup(src, "test-host");
        assertTrue(third.chunksUploaded() <= 3, "2 data chunks at most, plus the manifest: " + third.chunksUploaded());
        assertTrue(third.bytesUploaded() < 2_500_000, "far less than the 6 MB file: " + third.bytesUploaded());

        // Every snapshot still restores as it was
        SnapshotClient snapshots = new SnapshotClient(client());
        assertEquals(3, snapshots.list().size());
        Path out = tempDir.resolve("third");
        snapshots.restore(third.snapshotId(), out, null);
        assertSameTree(src, out);
        Path firstOut = tempDir.resolve("first");
        snapshots.restore(first.snapshotId(), firstOut, null);
        assertArrayEquals(old, Files.readAllBytes(firstOut.resolve("docs/deep/big.bin")));
    }

    @Test
    void someoneElsesKey_canNeitherReadTheLabelNorTheManifest() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        BackupClient.Result r = new BackupClient(client()).backup(makeTree(), "test-host");
        SnapshotClient stranger = new SnapshotClient(cluster.client().withKeys(DataKeys.generate()));
        assertNull(stranger.list().get(0).label());
        IOException e = assertThrows(IOException.class, () -> stranger.manifest(r.snapshotId()));
        assertTrue(e.getMessage().contains("authenticity"), e.getMessage());
    }

    @Test
    void forgettingASnapshot_dropsItsUniqueChunks_andTheOthersStillRestore() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        BackupClient backup = new BackupClient(client());
        BackupClient.Result first = backup.backup(src, "test-host");
        Files.write(src.resolve("docs/only-in-second.bin"), random(400_000, 11));
        BackupClient.Result second = backup.backup(src, "test-host");
        int trackedBefore = cluster.coordinator.health().chunks();

        SnapshotClient snapshots = new SnapshotClient(client());
        assertEquals(1, snapshots.forget(List.of(first.snapshotId())));
        assertEquals(List.of(second.snapshotId()), snapshots.list().stream().map(SnapshotClient.Listed::snapshotId).toList());
        assertTrue(cluster.coordinator.health().chunks() < trackedBefore,
                "chunks only the forgotten snapshot needed are no longer kept: " + trackedBefore + " -> "
                        + cluster.coordinator.health().chunks());

        Path out = tempDir.resolve("second");
        snapshots.restore(second.snapshotId(), out, null); // shares most chunks with the forgotten one
        assertSameTree(src, out);
    }

    @Test
    void keepRules_applyToEachFolderSeparately_andNeverTouchAnotherKeysSnapshots() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path a = Files.createDirectories(tempDir.resolve("a"));
        Path b = Files.createDirectories(tempDir.resolve("b"));
        Files.write(a.resolve("f"), random(1000, 1));
        Files.write(b.resolve("f"), random(1000, 2));
        BackupClient backup = new BackupClient(client());
        String a1 = backup.backup(a, "h").snapshotId();
        String b1 = backup.backup(b, "h").snapshotId();
        Thread.sleep(5);
        String a2 = backup.backup(a, "h").snapshotId();
        String b2 = backup.backup(b, "h").snapshotId();
        String other = new BackupClient(cluster.client().withKeys(DataKeys.generate())).backup(a, "h").snapshotId();

        SnapshotClient snapshots = new SnapshotClient(client());
        SnapshotClient.ForgetPlan plan = snapshots.plan(new com.leo.dfss.backup.RetentionPolicy(1, 0, 0, 0, 0),
                null, null, java.time.ZoneId.systemDefault());
        assertEquals(java.util.Set.of(a1, b1), plan.forget().stream().map(SnapshotClient.Listed::snapshotId)
                .collect(java.util.stream.Collectors.toSet()));
        assertEquals(java.util.Set.of(a2, b2), plan.keep().stream().map(SnapshotClient.Listed::snapshotId)
                .collect(java.util.stream.Collectors.toSet()));
        snapshots.forget(plan.forget().stream().map(SnapshotClient.Listed::snapshotId).toList());
        List<String> left = cluster.coordinator.snapshots().stream().map(s -> s.snapshotId()).toList();
        assertTrue(left.containsAll(List.of(a2, b2, other)) && left.size() == 3, left.toString());
    }

    private void backUpCatalogAndWait() throws InterruptedException {
        java.util.Set<String> before = new java.util.HashSet<>(cluster.nodes.get(0).readCatalogPointers());
        cluster.coordinator.backUpCatalogNow();
        TestCluster.awaitTrue(() -> cluster.nodes.stream().allMatch(n -> !before.containsAll(n.readCatalogPointers())),
                () -> "the new catalog backup never reached the nodes");
    }

    /** Lets the coordinator merge every catalog backup the nodes report. */
    private void letMergesSettle() throws InterruptedException {
        cluster.awaitActiveNodes(3);
        long until = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < until) {
            cluster.coordinator.mergeReportedCatalogsNow();
            Thread.sleep(100);
        }
    }

    @Test
    void aForgottenSnapshot_staysForgotten_afterRestartsAndCatalogRecovery() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        BackupClient backup = new BackupClient(client());
        String first = backup.backup(src, "test-host").snapshotId();
        String second = backup.backup(src, "test-host").snapshotId();
        backUpCatalogAndWait(); // a catalog backup listing both: the nodes keep pointing to it

        new SnapshotClient(client()).forget(List.of(first));
        backUpCatalogAndWait(); // a newer catalog backup, carrying the forget
        // On restart only the newest backup is known as merged: the older one, still listing the
        // forgotten snapshot, is reported by the nodes and merged again
        cluster.restartCoordinator();
        letMergesSettle();
        assertTrue(cluster.coordinator.getSnapshot(first).isEmpty(), "merging an older backup must not undo a forget");

        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "catalog not recovered");
        letMergesSettle();
        assertTrue(cluster.coordinator.getSnapshot(first).isEmpty(), "nor rebuilding the catalog from the backups");
        assertTrue(cluster.coordinator.getSnapshot(second).isPresent());
    }

    @Test
    void hundredsOfSnapshots_canStillBeListed() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        byte[] piece = random(1000, 12);
        String h = com.leo.dfss.common.ChunkHashes.sha256Hex(piece);
        try (com.leo.dfss.client.NodeSession s = com.leo.dfss.client.NodeSession.open("127.0.0.1",
                cluster.nodes.get(0).getPort(), cluster.token)) {
            s.uploadChunk(h, piece);
        }
        TestCluster.awaitTrue(() -> !cluster.coordinator.getChunkLocations().nodesFor(h).isEmpty(), () -> "not reported");
        String label = "x".repeat(com.leo.dfss.meta.MetadataStore.MAX_LABEL_CHARS); // the longest allowed
        for (int i = 0; i < 250; i++) {
            assertTrue(cluster.coordinator.commitSnapshot(new com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry(
                    java.util.UUID.randomUUID().toString(), i, label, "0".repeat(64), 1, List.of(h), List.of())).ok());
        }
        assertEquals(250, new SnapshotClient(client()).list().size()); // used to break at about 190
    }

    @Test
    void anUnreadableFile_isSkippedAndReported_notSilentlyMissing() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        Path locked = src.resolve("locked.bin");
        Files.write(locked, random(1000, 13));
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        try {
            BackupClient.Result r = new BackupClient(client()).backup(src, "test-host");
            assertEquals(1, r.skipped(), "the unreadable file is counted, so the command can say so");
            Path out = tempDir.resolve("out");
            new SnapshotClient(client()).restore(r.snapshotId(), out, null);
            assertFalse(Files.exists(out.resolve("locked.bin")));
            assertTrue(Files.exists(out.resolve("docs/notes.txt")), "everything else is there");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void onlyTheDataKeyThatMadeASnapshot_canForgetIt_evenAfterCatalogRecovery() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        String id = new BackupClient(client()).backup(makeTree(), "test-host").snapshotId();

        // A storage node (cluster token, no data key) forging a proof
        assertThrows(IllegalArgumentException.class,
                () -> cluster.coordinator.forgetSnapshots(List.of(id), List.of("00".repeat(32))));
        // Someone else's data key
        assertThrows(IOException.class, () -> new SnapshotClient(cluster.client().withKeys(DataKeys.generate()))
                .forget(List.of(id)));
        assertTrue(cluster.coordinator.getSnapshot(id).isPresent());

        // The lock survives the catalog being rebuilt from its backup
        backUpCatalogAndWait();
        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "catalog not recovered");
        letMergesSettle();
        assertNotNull(cluster.coordinator.getSnapshot(id).orElseThrow().forgetVerifier());
        assertThrows(IllegalArgumentException.class,
                () -> cluster.coordinator.forgetSnapshots(List.of(id), List.of("00".repeat(32))));

        assertEquals(1, new SnapshotClient(client()).forget(List.of(id)), "the owner can");
    }

    @Test
    void restore_refusesANonEmptyTarget() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        BackupClient.Result r = new BackupClient(client()).backup(makeTree(), "test-host");
        Path busy = tempDir.resolve("busy");
        Files.createDirectories(busy);
        Files.write(busy.resolve("keep-me"), new byte[]{1});
        assertThrows(IOException.class, () -> new SnapshotClient(client()).restore(r.snapshotId(), busy, null));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(busy.resolve("keep-me")));
    }

    @Test
    void snapshotsSurvive_theCoordinatorLosingItsData() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        Path src = makeTree();
        BackupClient.Result r = new BackupClient(client()).backup(src, "test-host");
        cluster.coordinator.backUpCatalogNow();
        TestCluster.awaitTrue(() -> cluster.nodes.stream().allMatch(n -> !n.readCatalogPointers().isEmpty()),
                () -> "catalog backup pointers never reached the nodes");

        cluster.replaceCoordinatorAfterLosingItsData(true);
        TestCluster.awaitTrue(() -> !cluster.coordinator.isRecoveringCatalog(), () -> "catalog not recovered");
        Path out = tempDir.resolve("after-loss");
        new SnapshotClient(client()).restore(r.snapshotId(), out, null);
        assertSameTree(src, out);
    }
}
