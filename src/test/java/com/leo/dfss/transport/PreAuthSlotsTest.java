package com.leo.dfss.transport;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class PreAuthSlotsTest {

    @Test
    void oneHostCantTakeEverySlot_butOthersStillGetIn() throws Exception {
        PreAuthSlots slots = new PreAuthSlots(2, 5);
        InetAddress greedy = InetAddress.getByName("10.0.0.66"), other = InetAddress.getByName("10.0.0.7");
        assertTrue(slots.tryAcquire(greedy));
        assertTrue(slots.tryAcquire(greedy));
        assertFalse(slots.tryAcquire(greedy), "a third pending connection from the same host is refused");
        assertTrue(slots.tryAcquire(other), "another host still gets in");
        slots.release(greedy);
        assertTrue(slots.tryAcquire(greedy), "a slot is freed when a handshake ends");
    }

    @Test
    void theOverallLimitStillApplies_andLoopbackOnlyCountsTowardsIt() throws Exception {
        PreAuthSlots slots = new PreAuthSlots(2, 3);
        InetAddress local = InetAddress.getLoopbackAddress();
        assertTrue(slots.tryAcquire(local));
        assertTrue(slots.tryAcquire(local));
        assertTrue(slots.tryAcquire(local), "loopback isn't capped per host");
        assertFalse(slots.tryAcquire(InetAddress.getByName("10.0.0.1")), "but the total is");
    }
}
