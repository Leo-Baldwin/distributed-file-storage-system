package com.leo.dfss.dashboard;

import com.leo.dfss.protocol.StatusResponse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Turns successive readings of the cluster into a short story of what happened: a coordinator
 * stopped answering, a new leader took over, a node went down, copies were repaired. Keeps the
 * newest {@link #MAX_EVENTS}.
 */
final class EventLog {

    static final int MAX_EVENTS = 100;

    private final Deque<ClusterState.Event> events = new ArrayDeque<>();
    private ClusterState previous;
    private final java.util.Set<String> everAnswered = new java.util.HashSet<>();

    /** Records what changed between the previous reading and this one. */
    synchronized void observe(ClusterState now) {
        ClusterState before = previous;
        previous = now;
        long t = now.updatedEpochMs();
        if (before == null) {
            add(t, "info", "Watching " + now.coordinators().size() + " coordinator(s)");
            if (now.leader() != null) add(t, "info", now.leader() + " is the leader");
            for (ClusterState.Coordinator c : now.coordinators()) {
                if (!"unreachable".equals(c.role()) && !"unknown".equals(c.role())) everAnswered.add(c.address());
            }
            return;
        }

        if (!Objects.equals(before.leader(), now.leader())) {
            if (now.leader() == null) {
                add(t, "bad", "No coordinator is leading" + (before.leader() == null ? "" : " (" + before.leader()
                        + " stopped)") + ": the others hold an election");
            } else {
                add(t, before.leader() == null ? "good" : "warn", now.leader() + " is now the leader");
            }
        }
        Map<String, String> wasRole = new HashMap<>();
        for (ClusterState.Coordinator c : before.coordinators()) wasRole.put(c.address(), c.role());
        for (ClusterState.Coordinator c : now.coordinators()) {
            String was = wasRole.get(c.address());
            boolean answers = !"unreachable".equals(c.role()) && !"unknown".equals(c.role());
            if (was != null && !was.equals(c.role())) {
                if (!answers && "unreachable".equals(c.role()) && everAnswered.contains(c.address())) {
                    add(t, "bad", "Coordinator " + c.address() + " stopped answering");
                } else if (answers && "unreachable".equals(was)) {
                    add(t, "good", "Coordinator " + c.address() + (everAnswered.contains(c.address())
                            ? " is answering again" : " is up"));
                }
            }
            if (answers) everAnswered.add(c.address());
        }

        // Node and health changes only between two fresh sets of figures from the same leader
        // (a new leader starts its counts afresh, and its first figures are already settled)
        StatusResponse a = before.status(), b = now.status();
        if (a == null || b == null || now.statusEpochMs() == before.statusEpochMs()
                || !Objects.equals(before.statusFrom(), now.statusFrom()) || a.settling() || b.settling()) return;
        Map<String, StatusResponse.NodeStatus> wasNode = new HashMap<>();
        for (StatusResponse.NodeStatus n : a.nodes()) wasNode.put(n.nodeId(), n);
        for (StatusResponse.NodeStatus n : b.nodes()) {
            StatusResponse.NodeStatus w = wasNode.get(n.nodeId());
            String name = "Node " + shortId(n.nodeId()) + " (" + n.failureDomain() + ")";
            if (w == null) {
                add(t, "info", name + " joined");
            } else if (!w.state().equals(n.state())) {
                switch (n.state()) {
                    case "UP" -> add(t, "good", name + " is back");
                    case "DOWN" -> add(t, "warn", name + " is down: waiting to see if it returns");
                    case "LOST" -> add(t, "bad", name + " is considered lost: its copies are being recreated elsewhere");
                    default -> add(t, "info", name + " is " + n.state());
                }
            }
        }
        long repaired = b.repairsCompleted() - a.repairsCompleted();
        if (repaired > 0) add(t, "good", repaired + " missing cop" + (repaired == 1 ? "y" : "ies") + " recreated");
        if (a.unavailable() == 0 && b.unavailable() > 0) {
            add(t, "bad", b.unavailable() + " chunk(s) have no reachable copy right now");
        } else if (a.unavailable() > 0 && b.unavailable() == 0) {
            add(t, "good", "Every chunk is readable again");
        }
        if (a.underReplicated() + a.unavailable() > 0 && b.underReplicated() + b.unavailable() == 0) {
            add(t, "good", "Every chunk has all its copies again");
        }
        if (before.snapshots() != null && now.snapshots() != null && now.snapshots().count() > before.snapshots().count()) {
            add(t, "info", "New snapshot taken");
        }
    }

    /** @return the events, newest first */
    synchronized List<ClusterState.Event> recent() {
        return new ArrayList<>(events);
    }

    private void add(long t, String level, String text) {
        events.addFirst(new ClusterState.Event(t, level, text));
        while (events.size() > MAX_EVENTS) events.removeLast();
    }

    static String shortId(String id) {
        return id.length() <= 8 ? id : id.substring(0, 8);
    }
}
