package com.leo.dfss.coordinator;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.protocol.NodeTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GcTaskExpiryTest {

    @TempDir
    Path tempDir;

    @Test
    void aNewLeader_waitsOneGracePeriodBeforeCollecting() {
        CoordinatorServer c = new CoordinatorServer(new CoordinatorConfig(0, tempDir, 3, 15_000, 5_000, 600_000, 5_000, 30_000)
                .withGcGrace(60_000));
        try {
            CoordinatorServer.GcResult r = c.collectGarbage(false);
            assertFalse(r.ran());
            assertTrue(r.message().contains("became leader"), r.message());
        } finally {
            c.shutdown();
        }
    }

    @Test
    void aGarbageCollectionDeleteNotDeliveredInTime_isDropped_notHandedOutLater() {
        CoordinatorServer c = new CoordinatorServer(new CoordinatorConfig(0, tempDir, 3, 15_000, 5_000, 600_000, 5_000, 30_000));
        try {
            c.registerNode("n1", "127.0.0.1", 9101, 1000, "d1");
            String old = ChunkHashes.sha256Hex(new byte[]{1});
            String fresh = ChunkHashes.sha256Hex(new byte[]{2});
            // e.g. the node was offline when the delete was issued, and comes back an hour later
            c.enqueueTask("n1", new NodeTask(NodeTask.GC_DELETE, old, null, 30_000, 0, 0, 0, null, null, 1_000,
                    System.currentTimeMillis() - 3_600_000));
            c.enqueueTask("n1", NodeTask.gcDelete(fresh, 1_000, 30_000));
            List<NodeTask> handed = c.takeRepairTasks("n1");
            assertEquals(List.of(fresh), handed.stream().map(NodeTask::hash).toList());
        } finally {
            c.shutdown();
        }
    }
}
