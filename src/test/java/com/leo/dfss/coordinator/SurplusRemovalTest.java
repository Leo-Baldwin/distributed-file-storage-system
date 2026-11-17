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
        c = coordinator();
    }

    static final long TTL_MS = 50; // so the delete cooldown is 100 ms

    /** Long grace period (a DOWN node's copies keep counting); short task TTL so tests are quick. */
    private CoordinatorServer coordinator() {
        return new CoordinatorServer(new CoordinatorConfig(0, tempDir, 3, 15_000, 5_000, 600_000, 5_000, TTL_MS));
    }

    /** A new Coordinator issues no DELETEs for one cooldown, in case an earlier run's are still live. */
    private static void pastStartupCooldown() throws InterruptedException {
        Thread.sleep(2 * TTL_MS + 20);
    }

    @AfterEach
    void tearDown() {
        c.shutdown();
    }

    private void node(String id, String domain, long free) {
        String s = c.registerNode(id, "127.0.0.1", 9101, 1_000, free, domain);
        sessions.put(id, s);
        assertTrue(c.chunksAdded(id, s, List.of(), true)); // its (empty) inventory is complete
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
        return scheduled(NodeTask.DELETE, nodeIds);
    }

    /** IDs of nodes given a task of this kind (taking the tasks off their queues). */
    private List<String> scheduled(String action, String... nodeIds) {
        List<String> nodes = new ArrayList<>();
        for (String id : nodeIds) {
            for (NodeTask t : c.takeRepairTasks(id)) {
                if (action.equals(t.action())) nodes.add(id);
            }
        }
        return nodes;
    }

    @Test
    void anExtraCopy_isRemovedFromTheFullestNode() throws Exception {
        pastStartupCooldown();
        node("a", "d1", 900);
        node("b", "d2", 100); // fullest
        node("c", "d3", 500);
        chunkHeldBy(2, "a", "b", "c");

        c.runRepairCycle();

        assertEquals(List.of("b"), deletesScheduled("a", "b", "c"));
    }

    @Test
    void aCopyInADuplicatedDomain_isRemovedFirst() throws Exception {
        pastStartupCooldown();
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
    void nothingIsRemoved_whileAnyHolderIsDown() throws Exception {
        pastStartupCooldown();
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
    void exactlyEnoughCopies_areNeverTouched() throws Exception {
        pastStartupCooldown();
        node("a", "d1", 500);
        node("b", "d2", 500);
        chunkHeldBy(2, "a", "b");

        c.runRepairCycle();

        assertEquals(List.of(), deletesScheduled("a", "b"));
    }

    @Test
    void aSecondDeleteForTheSameChunk_waitsUntilTheFirstHasCertainlyExpired() throws Exception {
        pastStartupCooldown();
        node("a", "d1", 900);
        node("b", "d2", 100);
        node("c", "d3", 500);
        chunkHeldBy(2, "a", "b", "c");
        c.runRepairCycle();
        assertEquals(List.of("b"), deletesScheduled("a", "b", "c"));

        // b re-registers before reporting the delete (or never got to it): the Coordinator can't
        // tell whether that DELETE will still run, so it must not plan around it
        String s = c.registerNode("b", "127.0.0.1", 9101, 1_000, 100, "d2");
        sessions.put("b", s);
        c.chunksAdded("b", s, List.of(hash), true);
        c.runRepairCycle();
        assertEquals(List.of(), deletesScheduled("a", "b", "c"), "no second DELETE while the first may be live");

        Thread.sleep(2 * TTL_MS + 20); // the first DELETE has certainly expired now
        c.runRepairCycle();
        assertEquals(1, deletesScheduled("a", "b", "c").size());
    }

    @Test
    void afterARestart_nothingIsRepairedOrRemoved_untilEveryRememberedNodeHasReported() throws Exception {
        node("a", "d1", 500);
        node("b", "d2", 500);
        chunkHeldBy(2, "a", "b");
        c.shutdown();

        // New Coordinator on the same metadata: a and b are remembered, but only a reports back
        c = coordinator();
        sessions.clear();
        node("a", "d1", 500);
        node("fresh", "d3", 500); // a repair target exists (equally full, so rebalancing stays out of it)
        c.chunksAdded("a", sessions.get("a"), List.of(hash), true);
        pastStartupCooldown();

        c.runRepairCycle();
        // The chunk looks like it has 1 copy, but only because b hasn't reported yet
        assertEquals(List.of(), scheduled(NodeTask.REPLICATE, "a", "fresh"));

        node("b", "d2", 500);
        c.chunksAdded("b", sessions.get("b"), List.of(hash), true);
        c.runRepairCycle();
        assertEquals(List.of(), scheduled(NodeTask.REPLICATE, "a", "b", "fresh"), "it had 2 copies all along");
    }

    @Test
    void twoCopiesOnOneMachine_countAsOne() throws Exception {
        node("a1", "machine-a", 500);
        node("a2", "machine-a", 500);
        node("b", "machine-b", 500);
        node("c", "machine-c", 900);
        chunkHeldBy(3, "a1", "a2", "b");

        assertEquals(1, c.health().underReplicated(), "3 copies on 2 machines is not 3 copies");
        c.runRepairCycle();
        assertEquals(1, scheduled(NodeTask.REPLICATE, "a1", "a2", "b").size(), "a third machine gets a copy");
    }

    @Test
    void sameMachineCopies_areKept_whileThereAreTooFewMachines() throws Exception {
        pastStartupCooldown();
        node("a1", "machine-a", 500);
        node("a2", "machine-a", 500);
        node("a3", "machine-a", 500);
        node("b", "machine-b", 500);
        chunkHeldBy(3, "a1", "a2", "a3", "b");

        c.runRepairCycle();
        // 4 copies for 3 required, but on only 2 machines: the extra disk copy is all the extra
        // protection there is until a third machine joins
        assertEquals(List.of(), deletesScheduled("a1", "a2", "a3", "b"));
    }

    @Test
    void afterARebalancingMove_theCopyOnTheSourceIsRemoved_evenWithStaleFreeSpaceFigures() throws Exception {
        pastStartupCooldown();
        node("full", "d1", 100);   // 90% full
        node("empty", "d2", 900);  // 10% full
        chunkHeldBy(1, "full");

        c.runRepairCycle(); // rebalancing: copy the chunk from "full" to "empty"
        List<NodeTask> tasks = c.takeRepairTasks("full");
        assertEquals(1, tasks.size());
        assertEquals("empty", tasks.get(0).target().nodeId());
        assertTrue(c.chunksAdded("empty", sessions.get("empty"), List.of(hash)));

        // Free-space figures lag behind: make "empty" look like the fullest node now
        c.handleHeartbeat("empty", sessions.get("empty"), System.currentTimeMillis(), 50);
        c.handleHeartbeat("full", sessions.get("full"), System.currentTimeMillis(), 950);

        c.runRepairCycle(); // the move is done; the old copy must go, not the new one
        assertEquals(List.of("full"), deletesScheduled("full", "empty"));
    }
}
