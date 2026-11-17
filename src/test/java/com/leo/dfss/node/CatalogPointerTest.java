package com.leo.dfss.node;

import com.leo.dfss.common.CatalogPointer;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.crypto.ClusterToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CatalogPointerTest {

    @TempDir
    Path tempDir;

    private final ClusterToken token = ClusterToken.generate();
    private final List<String> hashes = List.of(ChunkHashes.sha256Hex(new byte[]{1}));

    private NodeServer node() {
        return new NodeServer(NodeConfig.local(0, tempDir, 9000).withClusterToken(token));
    }

    private String pointer(long generation, ClusterToken signer) {
        return CatalogPointer.sign(signer, generation, 1000 + generation, true, hashes).toJson();
    }

    private long newest(NodeServer n) {
        return CatalogPointer.fromJson(n.readCatalogPointer()).generation();
    }

    @Test
    void aNodeKeepsItsNewestValidPointers() {
        NodeServer n = node();
        assertNull(n.readCatalogPointer());
        n.storeCatalogPointer(pointer(5, token));
        n.storeCatalogPointer(pointer(3, token)); // a stale task arriving late: kept in history, not newest
        assertEquals(5, newest(n));
        n.storeCatalogPointer(pointer(6, token));
        n.storeCatalogPointer(pointer(7, token));
        assertEquals(7, newest(n));
        assertEquals(NodeServer.POINTERS_KEPT, n.readCatalogPointers().size());
        assertEquals(List.of(7L, 6L, 5L), n.readCatalogPointers().stream()
                .map(j -> CatalogPointer.fromJson(j).generation()).toList());
    }

    @Test
    void pointersNotSignedWithTheClusterToken_areRejected_andCantBlockGenuineOnes() {
        NodeServer n = node();
        n.storeCatalogPointer(pointer(Long.MAX_VALUE, ClusterToken.generate())); // forged "newest"
        assertNull(n.readCatalogPointer());
        n.storeCatalogPointer(pointer(2, token));
        assertEquals(2, newest(n), "a genuine pointer is still accepted");
        n.storeCatalogPointer("{not json");
        assertEquals(2, newest(n));
    }
}
