package com.leo.dfss.coordinator;

import com.leo.dfss.protocol.ReplicateTask;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The self-healing loop: keeps every chunk at its required number of copies.
 *
 * Each {@link #runCycle} it
 * 1. settles in-flight repairs: done once the target reports holding the chunk, abandoned (and
 *    retried later) after {@link #TASK_TIMEOUT_MS};
 * 2. finds chunks with fewer counted copies than required (copies on lost nodes don't count;
 *    copies on nodes DOWN within the grace period still do, so a reboot isn't a crisis);
 * 3. schedules repairs, most endangered chunks first: a live holder is told to push its copy to
 *    a node in a failure domain that doesn't already hold one.
 *
 * Repairs are rate-limited per source node and overall, so recovery doesn't saturate the network.
 * Tasks wait in per-node queues and are handed out in heartbeat replies ({@link #drainTasks}).
 *
 * Thread-safety: all public methods are synchronised.
 */
public final class RepairPlanner {

    static final int MAX_NEW_TASKS_PER_SOURCE_PER_CYCLE = 4;
    static final int MAX_IN_FLIGHT = 64;
    static final long TASK_TIMEOUT_MS = 60_000;

    /** A summary of replication health, for {@code dfs status}. */
    public record Health(int chunks, int healthy, int underReplicated, int unavailable,
                  int repairsInFlight, long repairsCompleted, long repairsAbandoned) {
    }

    private record InFlight(String targetNodeId, String sourceNodeId, long deadlineEpochMs) {
    }

    private record Deficit(String hash, int counted, List<NodeInfo> liveHolders, Set<String> excludedDomains,
                           Set<String> holderIds) {
    }

    private final CoordinatorServer coordinator;
    private final long lostAfterMs;

    private final Map<String, InFlight> inFlight = new HashMap<>();
    private final Map<String, Deque<ReplicateTask>> queued = new HashMap<>();
    private long completed;
    private long abandoned;

    RepairPlanner(CoordinatorServer coordinator, long lostAfterMs) {
        this.coordinator = coordinator;
        this.lostAfterMs = lostAfterMs;
    }

    synchronized void runCycle(long now) {
        settleInFlight(now);
        dropTasksForUnavailableSources();

        List<Deficit> deficits = findDeficits(now);
        // Most endangered first: a chunk with one copy left is repaired before one with two
        deficits.sort(Comparator.comparingInt(Deficit::counted));

        Map<String, Integer> newTasksPerSource = new HashMap<>();
        for (Deficit d : deficits) {
            if (inFlight.size() >= MAX_IN_FLIGHT) {
                break;
            }
            List<NodeInfo> target = coordinator.selectPlacement(1, d.excludedDomains(), d.holderIds());
            if (target.isEmpty()) {
                continue; // no eligible host right now; it will be retried when one appears
            }
            NodeInfo source = d.liveHolders().stream()
                    .filter(n -> newTasksPerSource.getOrDefault(n.getNodeId(), 0) < MAX_NEW_TASKS_PER_SOURCE_PER_CYCLE)
                    .min(Comparator.comparingInt(n -> newTasksPerSource.getOrDefault(n.getNodeId(), 0)))
                    .orElse(null);
            if (source == null) {
                continue; // every holder is already busy this cycle
            }

            NodeInfo t = target.get(0);
            queued.computeIfAbsent(source.getNodeId(), k -> new ArrayDeque<>())
                    .add(new ReplicateTask(d.hash(), t.getNodeId(), t.getHost(), t.getPort()));
            inFlight.put(d.hash(), new InFlight(t.getNodeId(), source.getNodeId(), now + TASK_TIMEOUT_MS));
            newTasksPerSource.merge(source.getNodeId(), 1, Integer::sum);
        }
    }

    /** @return the repair tasks waiting for {@code nodeId}, removing them from its queue */
    synchronized List<ReplicateTask> drainTasks(String nodeId) {
        Deque<ReplicateTask> tasks = queued.remove(nodeId);
        return tasks == null ? List.of() : new ArrayList<>(tasks);
    }

    synchronized Health health(long now) {
        int healthy = 0, under = 0, unavailable = 0;
        Map<String, Integer> required = coordinator.requiredCopies();
        for (Map.Entry<String, Integer> e : required.entrySet()) {
            int counted = 0, live = 0;
            for (String id : coordinator.getChunkLocations().nodesFor(e.getKey())) {
                NodeInfo node = coordinator.getNodes().get(id);
                if (node == null) continue;
                if (node.copiesCount(now, lostAfterMs)) counted++;
                if (node.getStatus() == NodeInfo.Status.UP) live++;
            }
            if (live == 0) unavailable++;
            else if (counted < e.getValue()) under++;
            else healthy++;
        }
        return new Health(required.size(), healthy, under, unavailable, inFlight.size(), completed, abandoned);
    }

    private void settleInFlight(long now) {
        Iterator<Map.Entry<String, InFlight>> it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, InFlight> e = it.next();
            if (coordinator.getChunkLocations().nodesFor(e.getKey()).contains(e.getValue().targetNodeId())) {
                completed++;
                it.remove();
            } else if (now > e.getValue().deadlineEpochMs()) {
                abandoned++;
                it.remove();
                System.out.println("Repair of " + e.getKey() + " to " + e.getValue().targetNodeId()
                        + " timed out; will retry");
            }
        }
    }

    /** Tasks queued for a node that has gone DOWN would never be collected; release them now. */
    private void dropTasksForUnavailableSources() {
        Iterator<Map.Entry<String, Deque<ReplicateTask>>> it = queued.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<ReplicateTask>> e = it.next();
            NodeInfo node = coordinator.getNodes().get(e.getKey());
            if (node == null || node.getStatus() != NodeInfo.Status.UP) {
                for (ReplicateTask task : e.getValue()) {
                    inFlight.remove(task.hash());
                }
                it.remove();
            }
        }
    }

    private List<Deficit> findDeficits(long now) {
        List<Deficit> deficits = new ArrayList<>();
        for (Map.Entry<String, Integer> e : coordinator.requiredCopies().entrySet()) {
            String hash = e.getKey();
            if (inFlight.containsKey(hash)) {
                continue; // one repair per chunk at a time
            }
            Set<String> holderIds = coordinator.getChunkLocations().nodesFor(hash);
            List<NodeInfo> live = new ArrayList<>();
            Set<String> countedDomains = new HashSet<>();
            int counted = 0;
            for (String id : holderIds) {
                NodeInfo node = coordinator.getNodes().get(id);
                if (node == null) continue;
                if (node.copiesCount(now, lostAfterMs)) {
                    counted++;
                    countedDomains.add(node.getFailureDomain());
                }
                if (node.getStatus() == NodeInfo.Status.UP) {
                    live.add(node);
                }
            }
            if (counted < e.getValue() && !live.isEmpty()) {
                deficits.add(new Deficit(hash, counted, live, countedDomains, holderIds));
            }
        }
        return deficits;
    }
}
