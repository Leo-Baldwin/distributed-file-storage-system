package com.leo.dfss.client;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.protocol.ChunkPlacements;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotClientTest {

    private static final String A = ChunkHashes.sha256Hex(new byte[]{1}), B = ChunkHashes.sha256Hex(new byte[]{2});

    private static ChunkPlacements.Placement at(String h) {
        return new ChunkPlacements.Placement(h, new int[]{0});
    }

    @Test
    void aCoordinatorCantReorderSwapOrDropAFilesChunks() throws IOException {
        List<String> manifest = List.of(A, B);
        assertEquals(2, SnapshotClient.matching(manifest, List.of(at(A), at(B))).size());
        assertThrows(IOException.class, () -> SnapshotClient.matching(manifest, List.of(at(B), at(A))), "reordered");
        assertThrows(IOException.class, () -> SnapshotClient.matching(manifest, List.of(at(A), at(A))), "substituted");
        assertThrows(IOException.class, () -> SnapshotClient.matching(manifest, List.of(at(A))), "dropped");
    }
}
