package com.leo.dfss.dashboard;

import com.leo.dfss.protocol.StatusResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EventLogTest {

    private static StatusResponse status(String nodeState, int under, int unavailable, long repairs) {
        return new StatusResponse(List.of(new StatusResponse.NodeStatus("node-aaaa-bbbb", "h", 1, "shed", nodeState,
                10, 0, 0, 0)), 10, 10 - under - unavailable, under, unavailable, 0, repairs, 0, 0, 0, null);
    }

    private static ClusterState reading(long t, String leader, String bRole, StatusResponse s) {
        return new ClusterState(t, null, List.of(new ClusterState.Coordinator("a:1", "a:1".equals(leader) ? "leader" : "unreachable"),
                new ClusterState.Coordinator("b:1", bRole)), leader, s == null ? 0 : t, s, null, List.of());
    }

    private static List<String> texts(EventLog log) {
        return log.recent().stream().map(ClusterState.Event::text).toList();
    }

    @Test
    void tellsTheStoryOfAFailover() {
        EventLog log = new EventLog();
        log.observe(reading(1, "a:1", "follower", status("UP", 0, 0, 0)));
        log.observe(reading(2, null, "follower", status("UP", 0, 0, 0)));
        log.observe(reading(3, "b:1", "leader", status("DOWN", 0, 0, 0)));
        log.observe(reading(4, "b:1", "leader", status("LOST", 4, 0, 0)));
        log.observe(reading(5, "b:1", "leader", status("LOST", 0, 0, 4)));
        List<String> t = texts(log);
        assertTrue(t.get(t.size() - 2).contains("a:1 is the leader"), t.toString());
        assertTrue(t.stream().anyMatch(x -> x.startsWith("No coordinator is leading (a:1 stopped)")), t.toString());
        assertTrue(t.stream().anyMatch(x -> x.equals("Coordinator a:1 stopped answering")), t.toString());
        assertTrue(t.stream().anyMatch(x -> x.equals("b:1 is now the leader")), t.toString());
        assertTrue(t.stream().anyMatch(x -> x.startsWith("Node node-aaa (shed) is down")), t.toString());
        assertTrue(t.stream().anyMatch(x -> x.startsWith("Node node-aaa (shed) is considered lost")), t.toString());
        assertEquals("Every chunk has all its copies again", t.get(0));
        assertEquals("4 missing copies recreated", t.get(1));
    }

    @Test
    void unchangedFigures_logNothing_andTheLogIsBounded() {
        EventLog log = new EventLog();
        StatusResponse s = status("UP", 0, 0, 0);
        log.observe(reading(1, "a:1", "follower", s));
        int start = log.recent().size();
        log.observe(reading(2, "a:1", "follower", s));
        assertEquals(start, log.recent().size());
        for (int i = 0; i < 3 * EventLog.MAX_EVENTS; i++) {
            log.observe(reading(10 + i, i % 2 == 0 ? null : "a:1", "follower", s));
        }
        assertEquals(EventLog.MAX_EVENTS, log.recent().size());
    }

    @Test
    void readingsWithoutFreshFigures_dontInventNodeChanges() {
        EventLog log = new EventLog();
        StatusResponse up = status("UP", 0, 0, 0);
        log.observe(reading(1, "a:1", "follower", up));
        // Same figures carried over (no leader answered): statusEpochMs unchanged
        ClusterState stale = new ClusterState(2, "no leader", List.of(), null, 1, status("DOWN", 0, 0, 0), null, List.of());
        log.observe(stale);
        assertTrue(texts(log).stream().noneMatch(x -> x.contains("is down")), texts(log).toString());
    }
}
