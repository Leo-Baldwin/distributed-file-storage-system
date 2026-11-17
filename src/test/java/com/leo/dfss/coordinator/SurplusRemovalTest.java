package com.leo.dfss.coordinator;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.protocol.NodeTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Removing copies is the one place the replication engine destroys data, so its safety rules are
 * tested directly against the planner.
 */
class SurplusRemovalTest {

    @TempDir
    Path tempDir;

    private CoordinatorServer c;
    private final Map<String, String> sessions = new HashMap<>();
    private final String hash = ChunkHashes.sha256Hex(new byte[]{42});

    @BeforeEach
    void setUp() {
        // Long grace period: a DOWN node's copies keep counting during these tests
        c = new CoordinatorServer(new CoordinatorConfig(0, tempDir, 3, 15_000, 5_000, 600_000, 5_000));
    }

    @AfterEach
    void tearDown() {
        c.shutdown();
    }

    private void node(String id, String domain, long free) {
        String s = c.registerNode(id, "127.0.0.1", 9101, 1_000, domain);
        sessions.put(id, s);
        c.handleHeartbeat(id, s, System.currentTimeMillis(), free);
    }

    /** Commits a 1-chunk file wanting {@code copies} copies, held by {@code holders}. */
    private void chunkHeldBy(int copies, String... holders) {
        String fileId = c.initFileUpload("f.bin", 1, 1, copies).file().fileId();
        for (String h : holders) {
            assertTrue(c.chunksAdded(h, sessions.get(h), List.of(hash)));
        }
        assertTrue(c.commitFile(fileId, List.of(hash)).ok());
    }

    private List<String> deletesScheduled(String... nodeIds) {
        List<String> deleting = new ArrayList<>();
        for (String id : nodeIds) {
            for (NodeTask t : c.takeRepairTasks(id)) {
                if (NodeTask.DELETE.equals(t.action())) deleting.add(id);
            }
        }
        return deleting;
    }

    @Test
    void anExtraCopy_isRemovedFromTheFullestNode() {
        node("a", "d1", 900);
        node("b", "d2", 100); // fullest
        node("c", "d3", 500);
        chunkHeldBy(2, "a", "b", "c");

        c.runRepairCycle();

        assertEquals(List.of("b"), deletesScheduled("a", "b", "c"));
    }

    @Test
    void aCopyInADuplicatedDomain_isRemovedFirst() {
        node("a1", "machine-a", 100);  // fullest overall...
        node("a2", "machine-a", 800);  // ...but this domain holds two copies
        node("b", "machine-b", 50);
        chunkHeldBy(2, "a1", "a2", "b");

        c.runRepairCycle();

        List<String> deleting = deletesScheduled("a1", "a2", "b");
        assertEquals(1, deleting.size());
        assertTrue(deleting.get(0).startsWith("a"), "remove one of machine-a's two copies, got " + deleting);
    }

    @Test
    void nothingIsRemoved_whileAnyHolderIsDown() {
        node("a", "d1", 500);
        node("b", "d2", 500);
        node("c", "d3", 500);
        node("d", "d4", 500);
        chunkHeldBy(2, "a", "b", "c", "d");
        c.getNodes().get("d").markDown(); // within its grace period: might come back, might not

        c.runRepairCycle();

        // 3 live copies for 2 required, but removing one would rely on d, which might never return
        assertEquals(List.of(), deletesScheduled("a", "b", "c", "d"));
    }

    @Test
    void exactlyEnoughCopies_areNeverTouched() {
        node("a", "d1", 500);
        node("b", "d2", 500);
        chunkHeldBy(2, "a", "b");

        c.runRepairCycle();

        assertEquals(List.of(), deletesScheduled("a", "b"));
    }
}
