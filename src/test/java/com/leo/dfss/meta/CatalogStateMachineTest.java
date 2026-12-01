package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.coordinator.FileMetadata;
import com.leo.dfss.raft.MemoryRaftStorage;
import com.leo.dfss.raft.RaftDriver;
import com.leo.dfss.raft.RaftNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** The catalog as the state machine of the coordinators' replicated log. */
class CatalogStateMachineTest {

    @TempDir
    Path dir;

    private static String h(int i) {
        return ChunkHashes.sha256Hex(new byte[]{(byte) i, (byte) (i >> 8)});
    }

    private static FileMetadata uploading(String id) {
        return new FileMetadata(id, id + ".bin", 10, 4, FileMetadata.Status.UPLOADING, 1000, 3);
    }

    private static CatalogCommand.CommitFile commit(String id) {
        return new CatalogCommand.CommitFile(id, List.of(h(1), h(2), h(1)), null, "mac-" + id, 2000);
    }

    private static Object apply(MetadataStore s, long index, CatalogCommand c) {
        // through the encoding, exactly as the log carries it
        return s.apply(index, CatalogCommand.decode(CatalogCommand.encode(c)));
    }

    @Test
    void everyCommandApplies_andTheLogPositionSurvivesARestart() {
        Path db = dir.resolve("c.db");
        try (MetadataStore s = MetadataStore.open(db)) {
            assertEquals(true, apply(s, 1, new CatalogCommand.InsertFile(uploading("f1"))));
            assertEquals(true, apply(s, 2, commit("f1")));
            apply(s, 3, new CatalogCommand.UpsertNode(new MetadataStore.StoredNode("n1", "10.0.0.5", 9101, "d1", 100, 50, 5000)));
            apply(s, 5, new CatalogCommand.NodesSeen(Map.of("n1", 9000L, "unknown", 1L)));
            apply(s, 6, new CatalogCommand.NodesSeen(Map.of("n1", 7000L))); // never moves back
            apply(s, 7, new CatalogCommand.PutSetting("k", "v"));
        }
        try (MetadataStore s = MetadataStore.open(db)) {
            assertEquals(7, s.appliedIndex());
            assertEquals(FileMetadata.Status.COMPLETE, s.getFile("f1").orElseThrow().status());
            assertEquals(List.of(h(1), h(2), h(1)), s.getFileChunks("f1"));
            assertEquals("mac-f1", s.getManifestMac("f1"));
            assertEquals(9000L, s.loadNodes().get(0).lastSeenEpochMs());
            assertEquals("v", s.getSetting("k"));
            assertThrows(IllegalStateException.class, () -> apply(s, 7, new CatalogCommand.PutSetting("k", "again")),
                    "an index can never be applied twice");
        }
    }

    @Test
    void commandsThatCantTakeEffect_changeNothing_butStillAdvanceTheLogPosition() {
        try (MetadataStore s = MetadataStore.open(dir.resolve("c.db"))) {
            apply(s, 1, new CatalogCommand.InsertFile(uploading("f1")));
            assertEquals(false, apply(s, 2, new CatalogCommand.InsertFile(uploading("f1"))), "duplicate file ID");
            assertEquals(true, apply(s, 3, commit("f1")));
            assertEquals(false, apply(s, 4, new CatalogCommand.CommitFile("f1", List.of(h(9), h(9), h(9)), null, null, 3000)),
                    "a file commits only once");
            assertEquals(List.of(h(1), h(2), h(1)), s.getFileChunks("f1"));

            CatalogSnapshot.FileEntry bad = new CatalogSnapshot.FileEntry("x", "x.bin", 10, 4, 3, 0, 0, false, null, 1,
                    List.of(h(1)), List.of()); // 10 bytes in 4-byte chunks needs 3 hashes
            CatalogSnapshot.FileEntry good = new CatalogSnapshot.FileEntry("y", "y.bin", 4, 4, 3, 0, 0, false, null, 1,
                    List.of(h(2)), List.of());
            Object r = apply(s, 5, new CatalogCommand.ImportCatalog(List.of(good, bad), 4000));
            assertInstanceOf(IllegalArgumentException.class, r);
            assertTrue(s.getFile("y").isEmpty(), "a backup with a bad entry is rejected whole");
            assertEquals(5, s.appliedIndex());
            assertEquals(1, apply(s, 6, new CatalogCommand.ImportCatalog(List.of(good), 4000)));
        }
    }

    @Test
    void erasureCodedCommits_surviveTheEncoding() {
        try (MetadataStore s = MetadataStore.open(dir.resolve("c.db"))) {
            FileMetadata ec = new FileMetadata("e", "e.bin", 8, 4, FileMetadata.Status.UPLOADING, 1, 1, 2, 1, true);
            apply(s, 1, new CatalogCommand.InsertFile(ec));
            List<List<String>> shards = List.of(List.of(h(10), h(11), h(12)), List.of(h(20), h(21), h(22)));
            assertEquals(true, apply(s, 2, new CatalogCommand.CommitFile("e", List.of(h(1), h(2)), shards, "m", 5)));
            assertEquals(shards, s.getFileShards("e"));
            assertTrue(s.getFile("e").orElseThrow().encrypted());
        }
    }

    @Test
    void aSnapshot_replacesAnotherCatalogCompletely_andOnDisk() {
        byte[] snapshot;
        try (MetadataStore a = MetadataStore.open(dir.resolve("a.db"))) {
            apply(a, 1, new CatalogCommand.InsertFile(uploading("kept")));
            apply(a, 2, commit("kept"));
            apply(a, 3, new CatalogCommand.UpsertNode(new MetadataStore.StoredNode("n1", "h", 1, "d", 1, 1, 1)));
            apply(a, 4, new CatalogCommand.PutSetting("generation", "7"));
            snapshot = a.snapshot();
        }
        Path bFile = dir.resolve("b.db");
        try (MetadataStore b = MetadataStore.open(bFile)) {
            apply(b, 1, new CatalogCommand.InsertFile(uploading("stale"))); // from a different history
            b.restore(snapshot);
            assertTrue(b.getFile("stale").isEmpty());
            assertEquals(List.of(h(1), h(2), h(1)), b.getFileChunks("kept"));
            assertEquals(4, b.appliedIndex());
            apply(b, 5, new CatalogCommand.PutSetting("after", "restore")); // still usable
        }
        try (MetadataStore b = MetadataStore.open(bFile)) { // and it really is on disk
            assertTrue(b.getFile("stale").isEmpty());
            assertEquals("7", b.getSetting("generation"));
            assertEquals("restore", b.getSetting("after"));
            assertEquals(5, b.appliedIndex());
            assertEquals(1, b.loadNodes().size());
            assertThrows(IllegalArgumentException.class, () -> b.restore(new byte[]{1, 2, 3}), "not a database");
        }
    }

    @Test
    void invalidHashes_neverEnterTheLog_andGarbageIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> CatalogCommand.encode(
                new CatalogCommand.CommitFile("f", List.of(h(1).toUpperCase()), null, null, 1)));
        byte[] good = CatalogCommand.encode(commit("f1"));
        for (int cut = 0; cut < good.length; cut++) {
            byte[] truncated = java.util.Arrays.copyOf(good, cut);
            assertThrows(IllegalArgumentException.class, () -> CatalogCommand.decode(truncated));
        }
    }

    // ------------------------------------------------------------------ three coordinators

    @Test
    void threeCatalogs_onRaft_stayIdentical_andALateMemberCatchesUpFromASnapshot() throws Exception {
        List<String> members = List.of("c1", "c2", "c3");
        // Compact often and send snapshots in small pieces, so the late member must use them
        RaftNode.Settings settings = new RaftNode.Settings(10, 20, 2, 5, 16, 4096);
        Map<String, RaftDriver> drivers = new ConcurrentHashMap<>();
        Map<String, MetadataStore> stores = new ConcurrentHashMap<>();
        Map<String, MemoryRaftStorage> disks = new ConcurrentHashMap<>();
        java.util.function.Consumer<String> start = id -> {
            MetadataStore store = MetadataStore.open(dir.resolve(id + ".db"));
            stores.put(id, store);
            disks.putIfAbsent(id, new MemoryRaftStorage());
            CatalogStateMachine sm = new CatalogStateMachine(store, new CatalogStateMachine.Listener() {
                @Override public void applied(CatalogCommand c, Object r) { }
                @Override public void replaced() { }
            });
            RaftDriver d = new RaftDriver(id, members, disks.get(id), sm, settings, 10, m -> {
                RaftDriver t = drivers.get(m.to());
                if (t != null) t.receive(m);
            }, leader -> { });
            drivers.put(id, d);
            d.start();
        };
        try {
            start.accept("c1");
            start.accept("c2"); // c3 joins later
            await(() -> leader(drivers) != null, "a leader");
            for (int i = 0; i < 30; i++) {
                RaftDriver leader = leader(drivers);
                leader.proposeAndWait(CatalogCommand.encode(new CatalogCommand.InsertFile(uploading("f" + i))), 5_000);
                leader.proposeAndWait(CatalogCommand.encode(commit("f" + i)), 5_000);
            }
            start.accept("c3");
            await(() -> stores.get("c3").getFile("f29").map(f -> f.status() == FileMetadata.Status.COMPLETE).orElse(false),
                    "the late member to catch up");
            await(() -> drivers.values().stream().allMatch(d -> d.lastApplied() == drivers.get("c1").lastApplied()),
                    "everyone at the same position");
            assertTrue(disks.get("c3").snapshotIndex() > 0, "c3 caught up from a snapshot, not just the log");
            List<CatalogSnapshot.FileEntry> expected = stores.get("c1").exportCatalog();
            assertEquals(30, expected.size());
            for (MetadataStore s : stores.values()) {
                assertEquals(expected, s.exportCatalog());
            }
        } finally {
            drivers.values().forEach(RaftDriver::close);
            stores.values().forEach(MetadataStore::close);
        }
    }

    private static RaftDriver leader(Map<String, RaftDriver> drivers) {
        return drivers.values().stream().filter(RaftDriver::isLeaderReady).findFirst().orElse(null);
    }

    private static void await(BooleanSupplier c, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for: " + what);
            Thread.sleep(10);
        }
    }
}
