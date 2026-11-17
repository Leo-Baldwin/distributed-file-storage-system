package com.leo.dfss.coordinator;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Each shard index must be vouched for by its own machine. */
class ShardMatchingTest {

    @Test
    void identicalShards_onOneMachine_countOnce() {
        // Shards 0 and 1 have identical content, stored once, on machine A
        boolean[] counted = RepairPlanner.matchShardsToDomains(List.of(List.of("A"), List.of("A"), List.of("B")));
        assertEquals(2, count(counted), "machine A can stand in for only one of the two shards");
    }

    @Test
    void augmentingPaths_findAPairingWhenOneExists() {
        // Greedy would give shard 0 machine A and then have nothing for shard 1; a perfect pairing exists
        boolean[] counted = RepairPlanner.matchShardsToDomains(List.of(List.of("A", "B"), List.of("A")));
        assertTrue(counted[0] && counted[1]);
    }

    @Test
    void shardsWithNoCountedHolder_areMissing() {
        boolean[] counted = RepairPlanner.matchShardsToDomains(List.of(List.of("A"), List.of(), List.of("C")));
        assertArrayEquals(new boolean[]{true, false, true}, counted);
    }

    private static int count(boolean[] b) {
        int n = 0;
        for (boolean x : b) if (x) n++;
        return n;
    }
}
