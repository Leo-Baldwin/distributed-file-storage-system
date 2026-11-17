package com.leo.dfss.node;

import com.leo.dfss.config.NodeConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CatalogPointerTest {

    @TempDir
    Path tempDir;

    @Test
    void aNodeKeepsTheNewestPointer_andNeverGoesBackwards() {
        NodeServer node = new NodeServer(NodeConfig.local(0, tempDir, 9000));
        assertNull(node.readCatalogPointer());

        node.storeCatalogPointer("{\"generation\":5,\"chunkHashes\":[]}");
        node.storeCatalogPointer("{\"generation\":3,\"chunkHashes\":[]}"); // a stale task arriving late
        assertTrue(node.readCatalogPointer().contains("\"generation\":5"));

        node.storeCatalogPointer("{\"generation\":6,\"chunkHashes\":[]}");
        assertTrue(node.readCatalogPointer().contains("\"generation\":6"));
    }
}
