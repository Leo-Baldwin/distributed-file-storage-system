package com.leo.dfss.node;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.protocol.NodeTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Coordinator only issues a second DELETE for a chunk once the first has certainly expired,
 * so nodes must really discard expired tasks.
 */
class NodeTaskExpiryTest {

    @TempDir
    Path tempDir;

    @Test
    void anExpiredDelete_isIgnored_andAFreshOneRuns() throws Exception {
        NodeServer node = new NodeServer(NodeConfig.local(0, tempDir, 9000));
        ChunkStore store = new ChunkStore(tempDir);
        byte[] data = {1, 2, 3};
        String hash = ChunkHashes.sha256Hex(data);
        store.put(hash, data);

        long receivedTwoSecondsAgo = System.nanoTime() - 2_000_000_000L;
        node.perform(NodeTask.delete(hash, 1_000), receivedTwoSecondsAgo);
        assertTrue(store.has(hash), "a DELETE past its time-to-live must not run");

        node.perform(NodeTask.delete(hash, 1_000), System.nanoTime());
        assertFalse(store.has(hash));
    }
}
