package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotTableTest {

    private static String h(int i) {
        return ChunkHashes.sha256Hex(new byte[]{(byte) i, (byte) (i >> 8), (byte) (i >> 16)});
    }

    /** 100 daily snapshots of a folder of 1,000 chunks, each changing 10 of them. */
    private static List<CatalogSnapshot.SnapshotEntry> series() {
        List<CatalogSnapshot.SnapshotEntry> out = new ArrayList<>();
        for (int day = 0; day < 100; day++) {
            List<String> data = new ArrayList<>();
            for (int c = 0; c < 1000; c++) data.add(h(c < 10 ? 100_000 + day * 10 + c : c));
            out.add(new CatalogSnapshot.SnapshotEntry(UUID.randomUUID().toString(), day, "label-" + day,
                    "0".repeat(64), 3, List.of(h(200_000 + day)), data));
        }
        return out;
    }

    @Test
    void snapshotsSurviveTheTable_andSharedChunksAreStoredOnce() {
        List<CatalogSnapshot.SnapshotEntry> snapshots = series();
        byte[] packed = SnapshotTable.encode(snapshots);
        assertEquals(snapshots, SnapshotTable.decode(packed));
        // 100,100 references to 2,090 distinct hashes: listing them as hex would take ~6.7 MB
        assertTrue(packed.length < 400_000, "packed size " + packed.length);
    }

    @Test
    void backupsMadeBeforeTheTable_stillRead() {
        List<CatalogSnapshot.SnapshotEntry> snapshots = series().subList(0, 3);
        CatalogSnapshot old = new CatalogSnapshot(1, 0, List.of(), snapshots, List.of(), null);
        assertEquals(snapshots, old.allSnapshots());
        CatalogSnapshot packed = CatalogSnapshot.packed(2, 0, List.of(), snapshots, List.of());
        assertEquals(snapshots, packed.allSnapshots());
        assertEquals(List.of(), new CatalogSnapshot(3, 0, List.of()).allSnapshots());
    }

    @Test
    void damagedTables_areRejected() {
        byte[] packed = SnapshotTable.encode(series().subList(0, 2));
        for (int cut = 0; cut < packed.length; cut += 97) {
            byte[] truncated = java.util.Arrays.copyOf(packed, cut);
            assertThrows(IllegalArgumentException.class, () -> SnapshotTable.decode(truncated));
        }
    }
}
