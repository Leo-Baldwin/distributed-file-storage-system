package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.coordinator.FileMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MetadataStoreTest {

    @TempDir
    Path tempDir;

    private static FileMetadata uploading(String id) {
        return new FileMetadata(id, "a.bin", 10, 4, FileMetadata.Status.UPLOADING, 1000, 3);
    }

    @Test
    void filesAndNodes_surviveReopening() {
        Path db = tempDir.resolve("meta.db");
        List<String> hashes = List.of(ChunkHashes.sha256Hex(new byte[]{1}), ChunkHashes.sha256Hex(new byte[]{2}),
                ChunkHashes.sha256Hex(new byte[]{1}));

        try (MetadataStore store = MetadataStore.open(db)) {
            store.insertFile(uploading("f1"));
            assertTrue(store.commitFile("f1", hashes, 2000));
            store.upsertNode(new MetadataStore.StoredNode("n1", "10.0.0.5", 9101, "host-a", 100, 50, 3000));
        }

        try (MetadataStore store = MetadataStore.open(db)) {
            FileMetadata f = store.getFile("f1").orElseThrow();
            assertEquals(FileMetadata.Status.COMPLETE, f.status());
            assertEquals(hashes, store.getFileChunks("f1"), "order and repeats must be preserved");
            assertEquals(List.of(new MetadataStore.StoredNode("n1", "10.0.0.5", 9101, "host-a", 100, 50, 3000)),
                    store.loadNodes());
        }
    }

    @Test
    void aFileCanOnlyBeCommittedOnce() {
        try (MetadataStore store = MetadataStore.open(tempDir.resolve("meta.db"))) {
            store.insertFile(uploading("f1"));
            assertTrue(store.commitFile("f1", List.of(), 1));
            assertFalse(store.commitFile("f1", List.of(), 2));
            assertFalse(store.commitFile("missing", List.of(), 3));
        }
    }

    @Test
    void importingABackup_isAllOrNothing_andRejectsMalformedEntries() {
        String h = ChunkHashes.sha256Hex(new byte[]{7});
        CatalogSnapshot.FileEntry good = new CatalogSnapshot.FileEntry("g", "a.bin", 4, 4, 3, 0, 0, true, "mac", 1,
                List.of(h), List.of());
        CatalogSnapshot.FileEntry badChunkList = new CatalogSnapshot.FileEntry("b", "b.bin", 10, 4, 3, 0, 0, true, "mac", 1,
                List.of(h), List.of()); // 10 bytes in 4-byte chunks needs 3 hashes
        CatalogSnapshot.FileEntry badShards = new CatalogSnapshot.FileEntry("s", "s.bin", 4, 4, 1, 2, 1, true, "mac", 1,
                List.of(h), List.of(List.of(h, h))); // 2+1 needs 3 shard hashes
        CatalogSnapshot.FileEntry badName = new CatalogSnapshot.FileEntry("n", "../evil", 4, 4, 3, 0, 0, true, "mac", 1,
                List.of(h), List.of());

        try (MetadataStore store = MetadataStore.open(tempDir.resolve("meta.db"))) {
            for (CatalogSnapshot.FileEntry bad : List.of(badChunkList, badShards, badName)) {
                assertThrows(IllegalArgumentException.class, () -> store.importCatalog(List.of(good, bad), 5));
                assertTrue(store.getFile("g").isEmpty(), "nothing from a rejected backup is kept");
            }
            assertEquals(1, store.importCatalog(List.of(good), 5));
            assertEquals(0, store.importCatalog(List.of(good), 6), "importing again merges: nothing new");
            assertEquals(List.of(h), store.getFileChunks("g"));
        }
    }
}
