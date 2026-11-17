package com.leo.dfss.coordinator;

import com.leo.dfss.protocol.NodeEndpoint;
import com.leo.dfss.protocol.NodeTask;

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
 * The replication engine: keeps every chunk at its required number of copies, spread across
 * failure domains, with storage balanced across nodes.
 *
 * Each {@link #runCycle}, in priority order:
 * 1. <b>Settle</b> in-flight work: a copy is done once the target reports the chunk, a delete once
 *    the node stops reporting it; anything older than {@link #TASK_TIMEOUT_MS} is abandoned and
 *    retried later.
 * 2. <b>Repair</b>: chunks with fewer counted copies than required (copies on lost nodes don't
 *    count; copies on nodes DOWN within the grace period do) get a new copy, most endangered
 *    first, on a node in a failure domain that doesn't hold one yet.
 * 3. <b>Remove surplus</b>: chunks with more live copies than required (e.g. a lost node came
 *    back, or a rebalancing copy landed) lose one copy, from a duplicated domain if there is one,
 *    otherwise from the fullest node. Only when every holder is UP, so a copy is never removed
 *    on the strength of one that might not come back.
 * 4. <b>Rebalance</b>, only when nothing else is in flight: if the fullest node is more than
 *    {@link #REBALANCE_THRESHOLD} fuller than the emptiest, a few of its chunks are copied to the
 *    emptiest; step 3 then removes the surplus copy. Copy first, delete after: the copy count
 *    never drops during a move.
 *
 * Work is rate-limited per node and overall, and handed out in heartbeat replies
 * ({@link #drainTasks}). Thread-safety: all methods are synchronised.
 */
public final class RepairPlanner {

    static final int MAX_NEW_TASKS_PER_NODE_PER_CYCLE = 4;
    static final int MAX_IN_FLIGHT = 64;
    static final long TASK_TIMEOUT_MS = 60_000;
    static final double REBALANCE_THRESHOLD = 0.10; // fill-ratio gap (10 percentage points)
    static final int MAX_MOVES_PER_CYCLE = 4;

    /** A summary of replication health, for {@code dfs status}. */
    public record Health(int chunks, int healthy, int underReplicated, int unavailable,
                         int tasksInFlight, long repairsCompleted, long movesCompleted,
                         long surplusRemoved, long tasksAbandoned) {
    }

    private enum Kind { REPAIR, MOVE, DELETE }

    private record InFlight(Kind kind, String nodeId, long deadlineEpochMs) {
    }

    /** Per-chunk view used while planning. */
    private record ChunkState(String hash, int required, int counted, List<NodeInfo> live,
                              Set<String> countedDomains, Set<String> holderIds) {
    }

    private final CoordinatorServer coordinator;
    private final long lostAfterMs;

    private final Map<String, InFlight> inFlight = new HashMap<>();
    private final Map<String, Deque<NodeTask>> queued = new HashMap<>();
    private long repairsCompleted;
    private long movesCompleted;
    private long surplusRemoved;
    private long abandoned;

    RepairPlanner(CoordinatorServer coordinator, long lostAfterMs) {
        this.coordinator = coordinator;
        this.lostAfterMs = lostAfterMs;
    }

    synchronized void runCycle(long now) {
        settleInFlight(now);
        dropTasksForUnavailableNodes();

        List<ChunkState> states = chunkStates(now);
        Map<String, Integer> newTasksPerNode = new HashMap<>();

        scheduleRepairs(states, newTasksPerNode, now);
        scheduleSurplusRemoval(states, newTasksPerNode, now);
        if (inFlight.isEmpty()) {
            scheduleRebalancing(now);
        }
    }

    /** @return the tasks waiting for {@code nodeId}, removing them from its queue */
    synchronized List<NodeTask> drainTasks(String nodeId) {
        Deque<NodeTask> tasks = queued.remove(nodeId);
        return tasks == null ? List.of() : new ArrayList<>(tasks);
    }

    synchronized Health health(long now) {
        int healthy = 0, under = 0, unavailable = 0;
        List<ChunkState> states = chunkStates(now);
        for (ChunkState s : states) {
            if (s.live().isEmpty()) unavailable++;
            else if (s.counted() < s.required()) under++;
            else healthy++;
        }
        return new Health(states.size(), healthy, under, unavailable, inFlight.size(),
                repairsCompleted, movesCompleted, surplusRemoved, abandoned);
    }

    // ------------------------------------------------------------------ planning steps

    private void scheduleRepairs(List<ChunkState> states, Map<String, Integer> newTasksPerNode, long now) {
        List<ChunkState> deficits = new ArrayList<>();
        for (ChunkState s : states) {
            if (s.counted() < s.required() && !s.live().isEmpty() && !inFlight.containsKey(s.hash())) {
                deficits.add(s);
            }
        }
        // Most endangered first: a chunk with one copy left is repaired before one with two
        deficits.sort(Comparator.comparingInt(ChunkState::counted));

        for (ChunkState d : deficits) {
            if (inFlight.size() >= MAX_IN_FLIGHT) {
                return;
            }
            List<NodeInfo> target = coordinator.selectPlacement(1, d.countedDomains(), d.holderIds());
            if (target.isEmpty()) {
                continue; // no eligible host right now; retried when one appears
            }
            NodeInfo source = leastBusy(d.live(), newTasksPerNode);
            if (source == null) {
                continue; // every holder is already busy this cycle
            }
            replicate(Kind.REPAIR, d.hash(), source, target.get(0), newTasksPerNode, now);
        }
    }

    private void scheduleSurplusRemoval(List<ChunkState> states, Map<String, Integer> newTasksPerNode, long now) {
        for (ChunkState s : states) {
            if (inFlight.size() >= MAX_IN_FLIGHT) {
                return;
            }
            // Only remove when every holder is UP: never rely on a copy that might not come back
            if (s.live().size() <= s.required() || s.live().size() != s.holderIds().size()
                    || inFlight.containsKey(s.hash())) {
                continue;
            }
            NodeInfo victim = surplusVictim(s.live());
            if (newTasksPerNode.getOrDefault(victim.getNodeId(), 0) >= MAX_NEW_TASKS_PER_NODE_PER_CYCLE) {
                continue;
            }
            queued.computeIfAbsent(victim.getNodeId(), k -> new ArrayDeque<>()).add(NodeTask.delete(s.hash()));
            inFlight.put(s.hash(), new InFlight(Kind.DELETE, victim.getNodeId(), now + TASK_TIMEOUT_MS));
            newTasksPerNode.merge(victim.getNodeId(), 1, Integer::sum);
        }
    }

    /**
     * Which copy to remove: one in a failure domain holding two or more (it adds the least
     * protection), otherwise the one on the fullest node.
     */
    private static NodeInfo surplusVictim(List<NodeInfo> live) {
        Map<String, Integer> perDomain = new HashMap<>();
        for (NodeInfo n : live) {
            perDomain.merge(n.getFailureDomain(), 1, Integer::sum);
        }
        Comparator<NodeInfo> fullestFirst = Comparator.comparingDouble(RepairPlanner::fillRatio).reversed()
                .thenComparing(NodeInfo::getNodeId);
        return live.stream()
                .filter(n -> perDomain.get(n.getFailureDomain()) > 1)
                .min(fullestFirst)
                .orElseGet(() -> live.stream().min(fullestFirst).orElseThrow());
    }

    private void scheduleRebalancing(long now) {
        List<NodeInfo> up = coordinator.getNodes().values().stream()
                .filter(n -> n.getStatus() == NodeInfo.Status.UP && n.getCapacityBytes() > 0)
                .sorted(Comparator.comparingDouble(RepairPlanner::fillRatio).thenComparing(NodeInfo::getNodeId))
                .toList();
        if (up.size() < 2) {
            return;
        }
        NodeInfo emptiest = up.get(0);
        NodeInfo fullest = up.get(up.size() - 1);
        if (fillRatio(fullest) - fillRatio(emptiest) <= REBALANCE_THRESHOLD) {
            return;
        }

        Map<String, Integer> required = coordinator.requiredCopies();
        Map<String, Integer> newTasksPerNode = new HashMap<>();
        int moves = 0;
        for (String hash : coordinator.getChunkLocations().hashesOf(fullest.getNodeId())) {
            if (moves >= MAX_MOVES_PER_CYCLE) {
                return;
            }
            if (!required.containsKey(hash)) {
                continue; // not part of a committed file
            }
            Set<String> holders = coordinator.getChunkLocations().nodesFor(hash);
            if (holders.contains(emptiest.getNodeId()) || otherHolderInDomain(holders, fullest, emptiest)) {
                continue; // the move would put two copies in one domain
            }
            replicate(Kind.MOVE, hash, fullest, emptiest, newTasksPerNode, now);
            moves++;
        }
    }

    /** @return true if a holder other than {@code source} is in {@code dest}'s failure domain */
    private boolean otherHolderInDomain(Set<String> holders, NodeInfo source, NodeInfo dest) {
        for (String id : holders) {
            NodeInfo n = coordinator.getNodes().get(id);
            if (n != null && !id.equals(source.getNodeId()) && n.getFailureDomain().equals(dest.getFailureDomain())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ helpers

    private void replicate(Kind kind, String hash, NodeInfo source, NodeInfo target,
                           Map<String, Integer> newTasksPerNode, long now) {
        NodeEndpoint endpoint = new NodeEndpoint(target.getNodeId(), target.getHost(), target.getPort());
        queued.computeIfAbsent(source.getNodeId(), k -> new ArrayDeque<>()).add(NodeTask.replicate(hash, endpoint));
        inFlight.put(hash, new InFlight(kind, target.getNodeId(), now + TASK_TIMEOUT_MS));
        newTasksPerNode.merge(source.getNodeId(), 1, Integer::sum);
    }

    private static NodeInfo leastBusy(List<NodeInfo> candidates, Map<String, Integer> newTasksPerNode) {
        return candidates.stream()
                .filter(n -> newTasksPerNode.getOrDefault(n.getNodeId(), 0) < MAX_NEW_TASKS_PER_NODE_PER_CYCLE)
                .min(Comparator.comparingInt((NodeInfo n) -> newTasksPerNode.getOrDefault(n.getNodeId(), 0))
                        .thenComparing(Comparator.comparingDouble(RepairPlanner::fillRatio)))
                .orElse(null);
    }

    /** How full a node is, 0.0 (empty) to 1.0 (full), from its last heartbeat. */
    static double fillRatio(NodeInfo n) {
        if (n.getCapacityBytes() <= 0) {
            return 1.0;
        }
        return 1.0 - Math.min(1.0, Math.max(0.0, (double) n.getFreeBytes() / n.getCapacityBytes()));
    }

    private void settleInFlight(long now) {
        Iterator<Map.Entry<String, InFlight>> it = inFlight.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, InFlight> e = it.next();
            InFlight f = e.getValue();
            boolean held = coordinator.getChunkLocations().nodesFor(e.getKey()).contains(f.nodeId());
            boolean done = f.kind() == Kind.DELETE ? !held : held;
            if (done) {
                switch (f.kind()) {
                    case REPAIR -> repairsCompleted++;
                    case MOVE -> movesCompleted++;
                    case DELETE -> surplusRemoved++;
                }
                it.remove();
            } else if (now > f.deadlineEpochMs()) {
                abandoned++;
                it.remove();
                System.out.println(f.kind() + " of " + e.getKey() + " on " + f.nodeId() + " timed out; will retry");
            }
        }
    }

    /** Tasks queued for a node that has gone DOWN would never be collected; release them now. */
    private void dropTasksForUnavailableNodes() {
        Iterator<Map.Entry<String, Deque<NodeTask>>> it = queued.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<NodeTask>> e = it.next();
            NodeInfo node = coordinator.getNodes().get(e.getKey());
            if (node == null || node.getStatus() != NodeInfo.Status.UP) {
                for (NodeTask task : e.getValue()) {
                    inFlight.remove(task.hash());
                }
                it.remove();
            }
        }
    }

    private List<ChunkState> chunkStates(long now) {
        List<ChunkState> states = new ArrayList<>();
        for (Map.Entry<String, Integer> e : coordinator.requiredCopies().entrySet()) {
            Set<String> holderIds = coordinator.getChunkLocations().nodesFor(e.getKey());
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
            states.add(new ChunkState(e.getKey(), e.getValue(), counted, live, countedDomains, holderIds));
        }
        return states;
    }
}
