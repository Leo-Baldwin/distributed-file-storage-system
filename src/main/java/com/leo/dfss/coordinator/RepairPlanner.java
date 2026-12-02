package com.leo.dfss.coordinator;

import com.leo.dfss.meta.MetadataStore;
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
 *    the node stops reporting it; anything older than the task timeout (twice the task TTL) is abandoned and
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

    static final double REBALANCE_THRESHOLD = 0.10; // fill-ratio gap (10 percentage points)
    static final int MAX_MOVES_PER_CYCLE = 4;
    static final int MAX_SOURCES_PER_SHARD = 3;



    /** A summary of replication health, for {@code dfs status}. */
    public record Health(int chunks, int healthy, int underReplicated, int unavailable,
                         int tasksInFlight, long repairsCompleted, long movesCompleted,
                         long surplusRemoved, long tasksAbandoned) {
    }

    private enum Kind { REPAIR, MOVE, DELETE }

    /**
     * @param nodeSession for DELETE, the victim's registration session when the task was issued
     * @param sourceNodeId for MOVE, the node the chunk is being moved off
     */
    private record InFlight(Kind kind, String nodeId, long deadlineEpochMs, String nodeSession, String sourceNodeId) {
        InFlight(Kind kind, String nodeId, long deadlineEpochMs, String nodeSession) {
            this(kind, nodeId, deadlineEpochMs, nodeSession, null);
        }
    }

    /** Per-chunk view used while planning. */
    private record ChunkState(String hash, int required, int counted, List<NodeInfo> live,
                              Set<String> countedDomains, Set<String> holderIds) {
    }

    private final CoordinatorServer coordinator;
    private final long lostAfterMs;

    // Nodes discard tasks they couldn't start within taskTtlMs of receiving them
    private final long taskTtlMs;

    // After issuing a DELETE for a chunk, no other DELETE for it is issued for this long, whatever
    // happens meanwhile (timeouts, re-registrations, Coordinator restarts). Twice the task TTL
    // leaves ample room for heartbeat delivery, so at most one DELETE per chunk is ever
    // executable: the engine can't delete two copies on the strength of each other.
    private final long deleteCooldownMs;
    private final long taskTimeoutMs;

    private final Map<String, InFlight> inFlight = new HashMap<>();
    private final Map<String, Deque<NodeTask>> queued = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> deleteCooldownUntil = new HashMap<>();
    // For completed rebalancing moves: chunk hash → the node it was moved off, whose copy is the
    // one to remove (decided when the move was planned, not from free-space figures that may be stale)
    private final Map<String, String> movedFrom = new HashMap<>();
    // DELETEs issued by a previous Coordinator run may still be executable; issue none until they expire
    private final long noDeletesBeforeEpochMs;
    private long repairsCompleted;
    private long movesCompleted;
    private long surplusRemoved;
    private long abandoned;

    RepairPlanner(CoordinatorServer coordinator, long lostAfterMs, long taskTtlMs) {
        this.coordinator = coordinator;
        this.lostAfterMs = lostAfterMs;
        this.taskTtlMs = taskTtlMs;
        this.deleteCooldownMs = 2 * taskTtlMs;
        // A task not completed within this long is abandoned and retried. The node must start it
        // within the TTL; the rest is time to transfer and report the chunk.
        this.taskTimeoutMs = 2 * taskTtlMs;
        this.noDeletesBeforeEpochMs = System.currentTimeMillis() + deleteCooldownMs;
    }

    synchronized void runCycle(long now) {
        settleInFlight(now);
        dropTasksForUnavailableNodes();

        // With an incomplete picture, a chunk may look short of copies only because a node hasn't
        // finished reporting what it holds; acting on that would copy and then delete for nothing
        if (!coordinator.hasCompleteView(now)) {
            return;
        }

        List<ChunkState> states = chunkStates(now);
        Map<String, Integer> newTasksPerNode = new HashMap<>();

        scheduleRepairs(states, newTasksPerNode, now);
        scheduleShardRebuilds(newTasksPerNode, now);
        scheduleSurplusRemoval(states, newTasksPerNode, now);
        if (inFlight.isEmpty()) {
            scheduleRebalancing(now);
        }
    }

    /**
     * @return the tasks waiting for {@code nodeId}, removing them from its queue. Not synchronised
     * with planning, so a heartbeat never waits for a planning cycle to finish.
     */
    List<NodeTask> drainTasks(String nodeId) {
        Deque<NodeTask> tasks = queued.remove(nodeId);
        if (tasks == null) return List.of();
        // A garbage collection delete not delivered within its lifetime is dropped: run much later,
        // it could remove a chunk that has since become needed
        long now = System.currentTimeMillis();
        List<NodeTask> out = new ArrayList<>(tasks.size());
        for (NodeTask t : tasks) {
            if (NodeTask.GC_DELETE.equals(t.action()) && now - t.issuedEpochMs() > t.ttlMs()) continue;
            out.add(t);
        }
        return out;
    }

    /** Computed outside the planner's lock, so {@code dfs status} never stalls planning or heartbeats. */
    Health health(long now) {
        int healthy = 0, under = 0, unavailable = 0;
        List<ChunkState> states = chunkStates(now);
        for (ChunkState s : states) {
            if (s.live().isEmpty()) unavailable++;
            else if (s.counted() < s.required()) under++;
            else healthy++;
        }
        for (MetadataStore.Stripe stripe : coordinator.stripes()) {
            StripeState s = stripeState(stripe, now);
            if (s.live() < stripe.dataShards()) unavailable++;
            else if (s.missing() > 0) under++;
            else healthy++;
        }
        int total = states.size() + coordinator.stripes().size();
        synchronized (this) {
            return new Health(total, healthy, under, unavailable, inFlight.size(),
                    repairsCompleted, movesCompleted, surplusRemoved, abandoned);
        }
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

    /** Per-stripe view: which shards are counted, which are readable now, and where. */
    private record StripeState(MetadataStore.Stripe stripe, boolean[] counted, List<List<NodeInfo>> liveHolders,
                               Set<String> holderIds, Set<String> countedDomains, int missing, int live) {
    }

    /**
     * Works out which shards of a stripe are safely stored.
     *
     * A shard index only counts if it can be paired with its own machine: each counted failure
     * domain may vouch for at most one index. Without this, two shards with identical content
     * (e.g. two all-zero data shards of a sparse chunk share one hash) would both be "covered" by
     * a single stored blob on a single machine, hiding a lost shard from health and repair.
     * The pairing is a maximum bipartite matching (index → domain), found with augmenting paths;
     * stripes are at most {@link CoordinatorServer#MAX_SHARDS} wide, so this is cheap.
     */
    private StripeState stripeState(MetadataStore.Stripe stripe, long now) {
        int n = stripe.shardHashes().size();
        List<List<String>> candidateDomains = new ArrayList<>(n);
        List<List<NodeInfo>> liveHolders = new ArrayList<>(n);
        Set<String> holderIds = new HashSet<>();
        Set<String> countedDomains = new HashSet<>();
        int liveCount = 0;
        for (int i = 0; i < n; i++) {
            Set<String> domains = new HashSet<>();
            List<NodeInfo> live = new ArrayList<>();
            for (String id : coordinator.getChunkLocations().nodesFor(stripe.shardHashes().get(i))) {
                holderIds.add(id);
                NodeInfo node = coordinator.getNodes().get(id);
                if (node == null) continue;
                if (node.copiesCount(now, lostAfterMs)) {
                    domains.add(node.getFailureDomain());
                    countedDomains.add(node.getFailureDomain());
                }
                if (node.getStatus() == NodeInfo.Status.UP) {
                    live.add(node);
                }
            }
            candidateDomains.add(new ArrayList<>(domains));
            liveHolders.add(live);
            // Readability only needs the bytes, so an identical blob serves every index it matches
            if (!live.isEmpty()) liveCount++;
        }

        boolean[] counted = matchShardsToDomains(candidateDomains);
        int missing = 0;
        for (boolean c : counted) {
            if (!c) missing++;
        }
        return new StripeState(stripe, counted, liveHolders, holderIds, countedDomains, missing, liveCount);
    }

    /** @return for each shard index, whether it was paired with a distinct domain */
    static boolean[] matchShardsToDomains(List<List<String>> candidateDomains) {
        int n = candidateDomains.size();
        Map<String, Integer> domainOwner = new HashMap<>();
        for (int i = 0; i < n; i++) {
            augment(i, candidateDomains, domainOwner, new HashSet<>());
        }
        // Read the final assignment (augmenting paths move indexes between domains as they go)
        boolean[] result = new boolean[n];
        for (int owner : domainOwner.values()) {
            result[owner] = true;
        }
        return result;
    }

    private static boolean augment(int index, List<List<String>> candidates, Map<String, Integer> owner,
                                   Set<String> visited) {
        for (String domain : candidates.get(index)) {
            if (!visited.add(domain)) continue;
            Integer current = owner.get(domain);
            if (current == null || augment(current, candidates, owner, visited)) {
                owner.put(domain, index);
                return true;
            }
        }
        return false;
    }

    /**
     * Rebuilds lost shards of erasure-coded stripes. A shard is lost once no counted node holds
     * it; if at least k shards are readable, a node on a machine holding no other shard of the
     * stripe is told to rebuild it from them. Stripes missing the most shards go first.
     */
    private void scheduleShardRebuilds(Map<String, Integer> newTasksPerNode, long now) {
        List<StripeState> damaged = new ArrayList<>();
        for (MetadataStore.Stripe stripe : coordinator.stripes()) {
            StripeState s = stripeState(stripe, now);
            if (s.missing() > 0 && s.live() >= stripe.dataShards()) {
                damaged.add(s);
            }
        }
        damaged.sort(Comparator.comparingInt(StripeState::missing).reversed());

        for (StripeState s : damaged) {
            MetadataStore.Stripe stripe = s.stripe();
            // Shards of one stripe must stay on distinct machines, including ones being rebuilt
            Set<String> excludedDomains = new HashSet<>(s.countedDomains());
            for (String h : stripe.shardHashes()) {
                InFlight f = inFlight.get(h);
                NodeInfo t = f == null ? null : coordinator.getNodes().get(f.nodeId());
                if (t != null) excludedDomains.add(t.getFailureDomain());
            }
            // Every live holder of each shard (up to a few), so a holder that just died, or one
            // that is unreachable from the rebuilding node, doesn't sink the whole rebuild
            List<NodeTask.ShardSource> sources = new ArrayList<>();
            for (int i = 0; i < s.liveHolders().size(); i++) {
                List<NodeInfo> holders = s.liveHolders().get(i);
                for (int h = 0; h < Math.min(MAX_SOURCES_PER_SHARD, holders.size()); h++) {
                    // Rotate the starting holder by index so identical shards are fetched from different nodes
                    NodeInfo holder = holders.get((h + i) % holders.size());
                    sources.add(new NodeTask.ShardSource(i, stripe.shardHashes().get(i),
                            new NodeEndpoint(holder.getNodeId(), holder.getHost(), holder.getPort())));
                }
            }
            for (int i = 0; i < s.counted().length; i++) {
                String hash = stripe.shardHashes().get(i);
                if (s.counted()[i] || inFlight.containsKey(hash)) {
                    continue;
                }
                if (inFlight.size() >= MAX_IN_FLIGHT) {
                    return;
                }
                NodeInfo target = coordinator.selectPlacement(1, excludedDomains, s.holderIds()).stream()
                        .filter(n -> newTasksPerNode.getOrDefault(n.getNodeId(), 0) < MAX_NEW_TASKS_PER_NODE_PER_CYCLE)
                        .findFirst().orElse(null);
                if (target == null) {
                    break; // no free machine for this stripe right now
                }
                enqueue(target.getNodeId(), NodeTask.reconstruct(hash, i, stripe.dataShards(), stripe.parityShards(),
                        sources, taskTtlMs));
                inFlight.put(hash, new InFlight(Kind.REPAIR, target.getNodeId(), now + taskTimeoutMs, null));
                newTasksPerNode.merge(target.getNodeId(), 1, Integer::sum);
                excludedDomains.add(target.getFailureDomain());
            }
        }
    }

    private void scheduleSurplusRemoval(List<ChunkState> states, Map<String, Integer> newTasksPerNode, long now) {
        if (now < noDeletesBeforeEpochMs) {
            return;
        }
        deleteCooldownUntil.values().removeIf(until -> until <= now);
        for (ChunkState s : states) {
            if (inFlight.size() >= MAX_IN_FLIGHT) {
                return;
            }
            // Only remove when:
            // - there are more live copies than required, AND the live copies already cover the
            //   required number of distinct domains (never trade a same-machine copy away while
            //   it's the only extra protection there is);
            // - every holder is UP: never rely on a copy that might not come back;
            // - no other operation, and no recent DELETE, is pending for this chunk.
            if (coordinator.isShard(s.hash())) {
                continue; // an erasure-coded shard: copies of it are governed by its stripe, not here
            }
            if (s.live().size() <= s.required() || liveDomains(s) < s.required()
                    || s.live().size() != s.holderIds().size()
                    || inFlight.containsKey(s.hash()) || deleteCooldownUntil.containsKey(s.hash())) {
                continue;
            }
            NodeInfo victim = surplusVictim(s.live(), movedFrom.remove(s.hash()));
            if (newTasksPerNode.getOrDefault(victim.getNodeId(), 0) >= MAX_NEW_TASKS_PER_NODE_PER_CYCLE) {
                continue;
            }
            enqueue(victim.getNodeId(), NodeTask.delete(s.hash(), taskTtlMs));
            inFlight.put(s.hash(), new InFlight(Kind.DELETE, victim.getNodeId(), now + taskTimeoutMs,
                    victim.getSessionId()));
            deleteCooldownUntil.put(s.hash(), now + deleteCooldownMs);
            newTasksPerNode.merge(victim.getNodeId(), 1, Integer::sum);
        }
    }

    private static int liveDomains(ChunkState s) {
        Set<String> domains = new HashSet<>();
        for (NodeInfo n : s.live()) {
            domains.add(n.getFailureDomain());
        }
        return domains.size();
    }

    /**
     * Which copy to remove: one in a failure domain holding two or more (it adds the least
     * protection), otherwise the one on the fullest node.
     */
    private static NodeInfo surplusVictim(List<NodeInfo> live, String movedFromNodeId) {
        Map<String, Integer> perDomain = new HashMap<>();
        for (NodeInfo n : live) {
            perDomain.merge(n.getFailureDomain(), 1, Integer::sum);
        }
        Comparator<NodeInfo> fullestFirst = Comparator.comparingDouble(RepairPlanner::fillRatio).reversed()
                .thenComparing(NodeInfo::getNodeId);
        // 1. A copy in a domain holding two adds the least protection
        // 2. After a rebalancing move, the copy on the node it was moved off
        // 3. Otherwise the copy on the fullest node
        return live.stream()
                .filter(n -> perDomain.get(n.getFailureDomain()) > 1)
                .min(fullestFirst)
                .or(() -> live.stream().filter(n -> n.getNodeId().equals(movedFromNodeId)).findFirst())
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
            if (!required.containsKey(hash) || coordinator.isShard(hash)) {
                continue; // not a fully-copied chunk of a committed file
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
        enqueue(source.getNodeId(), NodeTask.replicate(hash, endpoint, taskTtlMs));
        inFlight.put(hash, new InFlight(kind, target.getNodeId(), now + taskTimeoutMs, null,
                kind == Kind.MOVE ? source.getNodeId() : null));
        newTasksPerNode.merge(source.getNodeId(), 1, Integer::sum);
    }

    /** Appends atomically, so a concurrent {@link #drainTasks} can't lose the task. */
    void enqueue(String nodeId, NodeTask task) {
        queued.compute(nodeId, (k, q) -> {
            Deque<NodeTask> deque = q == null ? new ArrayDeque<>() : q;
            deque.add(task);
            return deque;
        });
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
            if (f.kind() == Kind.DELETE) {
                NodeInfo victim = coordinator.getNodes().get(f.nodeId());
                if (victim == null || !java.util.Objects.equals(victim.getSessionId(), f.nodeSession())) {
                    // The victim re-registered, so "not held" may just mean its inventory hasn't
                    // arrived yet. Don't count it as done; the cooldown still blocks another DELETE.
                    abandoned++;
                    it.remove();
                    continue;
                }
            }
            boolean done = f.kind() == Kind.DELETE ? !held : held;
            if (done) {
                switch (f.kind()) {
                    case REPAIR -> repairsCompleted++;
                    case MOVE -> {
                        movesCompleted++;
                        movedFrom.put(e.getKey(), f.sourceNodeId());
                    }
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
            for (String id : holderIds) {
                NodeInfo node = coordinator.getNodes().get(id);
                if (node == null) continue;
                if (node.copiesCount(now, lostAfterMs)) {
                    countedDomains.add(node.getFailureDomain());
                }
                if (node.getStatus() == NodeInfo.Status.UP) {
                    live.add(node);
                }
            }
            // Copies count per failure domain, not per node: two copies on one machine fail
            // together, so they protect like one
            states.add(new ChunkState(e.getKey(), e.getValue(), countedDomains.size(), live, countedDomains, holderIds));
        }
        return states;
    }
}
