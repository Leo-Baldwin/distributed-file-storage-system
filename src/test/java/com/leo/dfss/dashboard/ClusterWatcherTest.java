package com.leo.dfss.dashboard;

import com.leo.dfss.config.HostPort;
import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClusterWatcherTest {

    private static final List<HostPort> COORDS = List.of(new HostPort("a", 1), new HostPort("b", 1), new HostPort("c", 1));

    private static ClusterWatcher.Probe leader() {
        return new ClusterWatcher.Probe("leader", new ClusterWatcher.Conn(new Socket(), null, null), null, null);
    }

    private static ClusterWatcher.Probe follower(String hint) {
        return new ClusterWatcher.Probe("follower", null, hint, null);
    }

    private static final ClusterWatcher.Probe DOWN = new ClusterWatcher.Probe("unreachable", null, null, "refused");

    @Test
    void oneClaimant_isTheLeader_noneMeansNoLeader() {
        assertEquals(1, ClusterWatcher.chooseLeader(COORDS, List.of(follower("b:1"), leader(), DOWN)));
        assertEquals(-1, ClusterWatcher.chooseLeader(COORDS, List.of(follower(null), DOWN, DOWN)));
    }

    @Test
    void twoClaimants_theFollowersDecide_orNeither() {
        // a was cut off and hasn't noticed; c (the follower) names b
        assertEquals(1, ClusterWatcher.chooseLeader(COORDS, List.of(leader(), leader(), follower("b:1"))));
        assertEquals(-2, ClusterWatcher.chooseLeader(COORDS, List.of(leader(), leader(), DOWN)));
    }
}
