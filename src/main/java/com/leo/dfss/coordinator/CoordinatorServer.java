package com.leo.dfss.coordinator;

import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.meta.CatalogCommand;
import com.leo.dfss.meta.CatalogStateMachine;
import com.leo.dfss.meta.MetadataStore;
import com.leo.dfss.raft.FileRaftStorage;
import com.leo.dfss.raft.RaftDriver;
import com.leo.dfss.raft.RaftNode;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Central coordinator (control-plane) server for the distributed file storage system.
 *
 * Responsibilities:
 * - Accepts TCP connections and delegates each connection to a {@link CoordinatorConnection} thread.
 * - Keeps durable metadata (files, their chunk lists, known nodes) in a {@link MetadataStore}.
 * - Keeps an in-memory index of which node holds which chunk ({@link ChunkLocations}), rebuilt
 *   from the nodes' own reports.
 * - Tracks node health with heartbeats and chooses where new data is placed.
 * - Never handles file bytes.
 *
 * Every change to the catalog goes through the coordinators' replicated log ({@link RaftDriver}):
 * it is proposed, committed by a majority, then applied by each coordinator to its own catalog
 * ({@link CatalogStateMachine}). A lone coordinator is a group of one and takes the same path.
 * In-memory views derived from the catalog (required copies, stripes) follow the applied log.
 *
 * Threading model:
 * - One thread per client connection (CoordinatorConnection).
 * - A single scheduled sweeper thread marks nodes DOWN if heartbeats time out.
 */
public class CoordinatorServer {

    /**
     * Upper bound on chunks per file (1.2 TB at the default 4 MiB chunk size), so a file's chunk
     * list always fits in one message body: FILES_GET_RESPONSE needs at most
     * 33 + 2 x {@link #MAX_HOLDERS_LISTED} bytes per chunk, i.e. 13.5 MB of the 16 MiB limit.
     */
    public static final long MAX_CHUNKS_PER_FILE = 300_000;

    /**
     * Most holders listed per chunk in FILES_GET_RESPONSE. A chunk can end up on many nodes over
     * time (dedup across uploads, later repair); a client only needs a few to fail over between.
     */
    public static final int MAX_HOLDERS_LISTED = 6;

    /** Most copies a file may ask for. */
    public static final int MAX_COPIES = 16;

    /** Most shards (k + m) per erasure-coded chunk. */
    public static final int MAX_SHARDS = 32;

    /** How long a catalog change may take to be confirmed by the replicated log. */
    static final long PROPOSE_TIMEOUT_MS = 10_000;
    /** Raft clock: elections after 0.5 to 1 s of silence, heartbeats every 100 ms. */
    static final long RAFT_TICK_MS = 50;
    static final RaftNode.Settings RAFT_SETTINGS = new RaftNode.Settings(10, 20, 2, 10_000, 256, 1 << 20);

    private final CoordinatorConfig config;
    private final MetadataStore store;
    private final CatalogStateMachine catalog;
    private final FileRaftStorage raftStorage;
    private final RaftDriver raft;
    private final String raftId;
    private final PeerLinks peerLinks; // null when this coordinator works alone
    private volatile long lastNodesSeenProposalMs;
    private volatile long leaderSinceMs;
    // Garbage collection guards (leader-only, in memory; a new leader waits a full grace period):
    // chunks a client was told are present (it will refer to them without uploading) ...
    private final Map<String, Long> claimedUntil = new ConcurrentHashMap<>();
    // ... and chunks with deletions on their way to nodes (count as missing for commits meanwhile)
    private final Map<String, Long> doomedUntil = new ConcurrentHashMap<>();
    // Held while garbage collection picks and dooms chunks, and while a commit claims and checks
    // its chunks: either GC sees the commit's claim and skips the chunk, or the commit sees it doomed
    private final Object gcLock = new Object();
    /** Claims beyond this many are refused (the chunk is reported absent: the client re-uploads it). */
    static final int MAX_CLAIMS = 5_000_000;
    // True only once this coordinator has finished setting itself up as leader; cleared first
    // thing when leadership is lost, so nothing acts as leader on half-built or stale state
    private volatile boolean leading;
    // Leadership setup runs here, not on the Raft thread: rebuilding views of a large catalog
    // must not delay Raft's heartbeats (that would cause needless elections)
    private final ExecutorService leadershipWork = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CoordinatorLeadership");
        t.setDaemon(true);
        return t;
    });
    private boolean ledBefore;
    private final ChunkLocations locations = new ChunkLocations();

    // For every chunk of a committed file: how many copies it must have (the repair loop's checklist)
    private final Map<String, Integer> requiredCopies = new ConcurrentHashMap<>();
    private volatile RepairPlanner repairPlanner; // replaced whenever this coordinator becomes leader

    // Every stripe of every committed erasure-coded file, and the set of all their shard hashes
    private final List<MetadataStore.Stripe> stripes = new CopyOnWriteArrayList<>();
    private final java.util.Set<String> shardHashes = ConcurrentHashMap.newKeySet();

    private volatile CatalogBackup catalogBackup; // replaced whenever this coordinator becomes leader

    // Node registry: nodeId -> NodeInfo (restored from the store at startup, all DOWN until they register)
    private final Map<String, NodeInfo> nodes = new ConcurrentHashMap<>();

    private final ScheduledExecutorService repairLoop =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "CoordinatorRepairLoop");
                t.setDaemon(true);
                return t;
            });

    private final ScheduledExecutorService sweeper =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "CoordinatorSweeper");
                t.setDaemon(true);
                return t;
            });

    // Global connections registry
    private final CopyOnWriteArrayList<CoordinatorConnection> connections = new CopyOnWriteArrayList<>();

    // Counted down once the server socket is bound (or binding failed)
    private final CountDownLatch ready = new CountDownLatch(1);
    // Counted down once start() has fully stopped and the metadata store is closed
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile ServerSocket serverSocket;
    private volatile Exception startupError;

    private volatile boolean running = true;

    /**
     * @throws IllegalStateException if the metadata database can't be opened
     */
    public CoordinatorServer(CoordinatorConfig config) {
        this.config = config;
        this.store = MetadataStore.open(config.metadataFile());
        restoreNodesFromCatalog();
        requiredCopies.putAll(store.loadRequiredCopies());
        // One bulk add: CopyOnWriteArrayList copies itself on every add, so adding stripes one at
        // a time would be quadratic in the number of stripes
        List<MetadataStore.Stripe> loaded = store.loadStripes();
        stripes.addAll(loaded);
        for (MetadataStore.Stripe s : loaded) {
            shardHashes.addAll(s.shardHashes());
        }
        repairPlanner = new RepairPlanner(this, config.lostAfterMs(), config.taskTtlMs());
        catalogBackup = new CatalogBackup(this, store, config.clusterToken(), config.recoverCatalog(),
                // settle: 3 sweeps; give up waiting for a backup: 60 sweeps (5 min by default), well
                // beyond the time nodes take to notice a new Coordinator and re-register
                config.catalogIntervalMs(), 3 * config.sweepIntervalMs(), 60 * config.sweepIntervalMs());
        for (String h : catalogBackup.currentChunks()) {
            requiredCopies.merge(h, CatalogBackup.COPIES, Math::max);
        }
        this.catalog = new CatalogStateMachine(store, new CatalogStateMachine.Listener() {
            @Override
            public void applied(CatalogCommand command, Object result) {
                onCatalogApplied(command, result);
            }

            @Override
            public void replaced() {
                rebuildCatalogViews();
            }
        });
        this.raftStorage = new FileRaftStorage(config.dataDir().resolve("raft"));
        if (config.rejoin() && config.replicated()) {
            boolean empty = raftStorage.currentTerm() == 0 && raftStorage.entries().isEmpty()
                    && raftStorage.snapshotIndex() == 0;
            if (empty) {
                raftStorage.setCatchingUp(true); // cleared once the leader has caught us up
                System.out.println("Rejoining after data loss: not voting until caught up by the leader");
            } else if (!raftStorage.catchingUp()) {
                System.out.println("--rejoin ignored: this coordinator still has its replicated log");
            }
        }
        if (config.replicated()) {
            // Members are known by their addresses, so "the leader is X" is directly usable
            if (config.clusterToken() != null && config.coordinatorKey() == null) {
                throw new IllegalArgumentException("Several coordinators need a coordinator key (--coordinator-key-file), "
                        + "so machines holding only the cluster token can't send coordinator-to-coordinator messages");
            }
            this.raftId = config.advertise().toString();
            this.peerLinks = new PeerLinks(config.members().stream().filter(m -> !m.equals(config.advertise())).toList(),
                    config.clusterToken(), config.coordinatorKey());
            this.raft = new RaftDriver(raftId, config.members().stream().map(Object::toString).toList(), raftStorage,
                    catalog, RAFT_SETTINGS, RAFT_TICK_MS, peerLinks, this::onLeadershipChanged, this::onRaftFailure);
        } else {
            this.raftId = "self";
            this.peerLinks = null;
            this.raft = new RaftDriver(raftId, List.of(raftId), raftStorage, catalog, RAFT_SETTINGS, RAFT_TICK_MS,
                    message -> { }, this::onLeadershipChanged, this::onRaftFailure);
        }
        raft.start(); // a lone coordinator leads at once; several elect one within a second or so
        try {
            leadershipWork.submit(() -> { }).get(); // a lone coordinator is fully set up on return
        } catch (Exception e) {
            throw new IllegalStateException("Coordinator setup failed", e);
        }
    }

    /**
     * The replicated log stopped on a storage failure: this coordinator's catalog may now lag the
     * others', so it must not carry on serving. It shuts down; restart it once the disk is fixed
     * (it catches up from the others, or replays its own log).
     */
    private void onRaftFailure() {
        leading = false;
        System.out.println("FATAL: the catalog could not be updated; shutting this coordinator down");
        Thread t = new Thread(this::shutdown, "CoordinatorFatalShutdown");
        t.setDaemon(true);
        t.start();
    }

    /** Every node the catalog knows, as DOWN until it registers with this coordinator. */
    private void restoreNodesFromCatalog() {
        for (MetadataStore.StoredNode n : store.loadNodes()) {
            nodes.put(n.nodeId(), NodeInfo.restored(n.nodeId(), n.host(), n.port(), n.capacityBytes(),
                    n.failureDomain(), n.freeBytes(), n.lastSeenEpochMs()));
        }
    }

    public static void main(String[] args) {
        new CoordinatorServer(CoordinatorConfig.defaults()).start();
    }

    /**
     * Starts the Coordinator server accept loop and the node heartbeat sweeper.
     * This method blocks until the server is stopped or an unrecoverable I/O error occurs.
     */
    public void start() {
        System.out.println("Starting CoordinatorServer (metadata " + config.metadataFile().toAbsolutePath()
                + ", " + nodes.size() + " known node(s))");

        // Verified: on macOS another program can silently receive local connections to our port
        try (com.leo.dfss.transport.VerifiedListener listener = com.leo.dfss.transport.VerifiedListener.open(config.port())) {
            ServerSocket socket = listener.socket();
            serverSocket = socket;
            ready.countDown();
            System.out.println("CoordinatorServer listening on port: " + socket.getLocalPort()
                    + " (replication factor " + config.replicationFactor() + ")");

            startNodeSweeper();
            startRepairLoop();
            startCatalogBackups();

            int nextConnectionId = 1;

            while (running) {
                Socket client = listener.accept();

                // Create a per-connection handler thread (one thread per client socket)
                CoordinatorConnection connection =
                        new CoordinatorConnection(client, nextConnectionId++, this);
                connection.setDaemon(true);

                connections.add(connection);
                connection.start();
            }

        } catch (IOException e) {
            if (ready.getCount() > 0) {
                startupError = e;
                ready.countDown();
            }
            if (running) {
                e.printStackTrace();
            } else {
                System.out.println("CoordinatorServer stopped.");
            }
        } finally {
            sweeper.shutdownNow();
            repairLoop.shutdownNow();
            shutdownAllConnections();
            closeCatalog();
            stopped.countDown();
        }
    }

    /**
     * Waits until the server socket is bound.
     *
     * @throws IllegalStateException if binding failed or did not happen in time
     */
    public void awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        if (!ready.await(timeout, unit)) {
            throw new IllegalStateException("Coordinator did not start within " + timeout + " " + unit);
        }
        if (startupError != null) {
            throw new IllegalStateException("Coordinator failed to start", startupError);
        }
    }

    /** @return the port actually bound (useful when configured with port 0). Call after {@link #awaitReady}. */
    public int getPort() {
        ServerSocket s = serverSocket;
        if (s == null) throw new IllegalStateException("Coordinator is not listening yet");
        return s.getLocalPort();
    }

    /**
     * Stops accepting connections, stops the sweeper, closes all connections and the metadata
     * store. Returns once the store is closed, so the data directory is safe to reuse or delete.
     */
    public void shutdown() {
        running = false;
        if (serverSocket == null) {
            closeCatalog(); // start() never ran, so its finally block won't close the store
            return;
        }
        try {
            serverSocket.close(); // makes start()'s accept() fail, which runs its cleanup
        } catch (IOException ignored) {
        }
        try {
            if (!stopped.await(10, TimeUnit.SECONDS)) {
                System.out.println("Coordinator did not stop within 10 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops the replicated log first (it writes to the catalog), then closes storage. */
    private void closeCatalog() {
        leading = false;
        leadershipWork.shutdownNow();
        if (peerLinks != null) peerLinks.close();
        raft.close();
        raftStorage.close();
        store.close();
    }

    // ------------------------------------------------------------------ the replicated catalog

    /** A catalog change can't be made here: this coordinator isn't the leader. */
    public static final class NotLeaderException extends RuntimeException {
        private final String leaderHint;

        NotLeaderException(String leaderHint) {
            super(leaderHint == null ? "This coordinator is not the leader, and no leader is known yet; try again shortly"
                    : "This coordinator is not the leader; the leader is " + leaderHint);
            this.leaderHint = leaderHint;
        }

        /** @return the leader's address, or null if none is known yet */
        public String leaderHint() {
            return leaderHint;
        }
    }

    /** Not now, but soon: e.g. a new leader still waiting for storage nodes to reconnect. */
    public static final class RetryLaterException extends RuntimeException {
        RetryLaterException(String message) {
            super(message);
        }
    }

    /**
     * @return true while this coordinator has only just taken over (or started) and nodes it
     * knows of haven't reconnected yet: "no nodes" or "no copies" may just mean "not yet"
     */
    public boolean awaitingNodes() {
        long now = System.currentTimeMillis();
        // Long enough for every live node to notice and reconnect (nodes retry every couple of
        // seconds); whoever hasn't come back by then is really down
        long window = Math.max(2 * config.heartbeatTimeoutMs(), 10_000);
        if (now - leaderSinceMs > window) {
            return false;
        }
        // Wait only for nodes that were alive recently (sightings are recorded every
        // nodesSeenIntervalMs), not ones that have been gone for a long time
        long recentSince = leaderSinceMs - 2 * nodesSeenIntervalMs() - window;
        for (NodeInfo n : nodes.values()) {
            if (n.getSessionId() == null && n.getLastSeenEpochMs() >= recentSince) return true;
        }
        return false;
    }

    /**
     * Proposes a catalog change and waits until it is applied here.
     *
     * @return what the change did (see {@link MetadataStore#apply})
     * @throws NotLeaderException    if this coordinator isn't the leader
     * @throws IllegalStateException if it wasn't confirmed (e.g. leadership changed meanwhile)
     */
    Object propose(CatalogCommand command) {
        try {
            long index = raft.proposeAndWait(CatalogCommand.encode(command), PROPOSE_TIMEOUT_MS);
            return catalog.resultOf(index);
        } catch (RaftDriver.NotLeaderException e) {
            throw new NotLeaderException(e.leaderHint());
        } catch (TimeoutException e) {
            throw new RetryLaterException("The catalog change was not confirmed in time (leadership may be changing); try again");
        } catch (ExecutionException e) {
            throw new RetryLaterException("The catalog change did not take effect (" + e.getCause().getMessage() + "); try again");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for a catalog change");
        }
    }

    /** @return true if this coordinator is the leader, fully set up, with an up-to-date catalog */
    public boolean isLeader() {
        return leading && raft.isLeaderReady();
    }

    /** Every remembered node back to DOWN-until-it-registers, and no known chunk locations. */
    private synchronized void resetLiveView() {
        nodes.clear();
        locations.clear();
        claimedUntil.clear();
        doomedUntil.clear();
        restoreNodesFromCatalog();
    }

    /**
     * @return where clients and nodes should go instead: the leader's address, or null if no
     * leader is known (or this coordinator is still catching up as the new leader)
     */
    public String leaderHint() {
        String id = raft.leaderId();
        return id == null || id.equals(raftId) ? null : id;
    }

    /** A Raft message arrived from another coordinator. */
    void receiveRaft(byte[] body) {
        raft.receive(com.leo.dfss.raft.RaftCodec.decode(body));
    }

    /**
     * Leadership changed (on the Raft thread). A new leader's catalog is complete, but it has no
     * live view of the nodes: it starts from the catalog, exactly as after a restart. Every
     * remembered node counts as DOWN until it registers here and re-sends its inventory, and the
     * repair planner's start-up safety rules apply (no repairs without a complete view, no
     * deletions for a cooldown).
     */
    private void onLeadershipChanged(boolean leader) {
        leading = false; // at once, on the Raft thread; the rest happens in order on leadershipWork
        try {
            leadershipWork.execute(() -> applyLeadership(leader));
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    private void applyLeadership(boolean leader) {
        // Either way, the live view of nodes and copies is dropped: kept, it would go stale while
        // another coordinator leads, and acting on stale copies could remove the wrong ones
        resetLiveView();
        if (!leader) {
            System.out.println("This coordinator is no longer the leader");
            return;
        }
        catalogBackup = new CatalogBackup(this, store, config.clusterToken(), config.recoverCatalog() && !ledBefore,
                config.catalogIntervalMs(), 3 * config.sweepIntervalMs(), 60 * config.sweepIntervalMs());
        repairPlanner = new RepairPlanner(this, config.lostAfterMs(), config.taskTtlMs());
        rebuildCatalogViews();
        lastNodesSeenProposalMs = 0;
        leaderSinceMs = System.currentTimeMillis();
        ledBefore = true;
        leading = raft.isLeaderReady(); // still leader once set up? (a later loss queues a reset)
        System.out.println("This coordinator is now the leader" + (config.replicated() ? " (" + raftId + ")" : ""));
    }

    /** Keeps in-memory views in step with the catalog as each change is applied (Raft thread). */
    private void onCatalogApplied(CatalogCommand command, Object result) {
        if (command instanceof CatalogCommand.CommitFile c && Boolean.TRUE.equals(result)) {
            int copies = store.getFile(c.fileId()).map(FileMetadata::copies).orElse(config.replicationFactor());
            if (c.shardHashes() == null) {
                // From now on the repair loop keeps these chunks at the file's copy count
                for (String hash : c.chunkHashes()) {
                    requiredCopies.merge(hash, copies, Math::max);
                }
            } else {
                FileMetadata f = store.getFile(c.fileId()).orElseThrow();
                List<MetadataStore.Stripe> added = new ArrayList<>(c.shardHashes().size());
                for (int i = 0; i < c.shardHashes().size(); i++) {
                    added.add(new MetadataStore.Stripe(c.fileId(), i, f.dataShards(), f.parityShards(), c.shardHashes().get(i)));
                    shardHashes.addAll(c.shardHashes().get(i));
                }
                synchronized (stripes) {
                    stripes.addAll(added); // one copy, not one per stripe
                }
            }
            catalogBackup.markDirty();
        } else if (command instanceof CatalogCommand.ImportCatalog && result instanceof Integer n && n > 0) {
            reloadCatalog();
        } else if (command instanceof CatalogCommand.ForgetSnapshots && result instanceof Integer n && n > 0) {
            refreshRequiredCopies(); // chunks only the forgotten snapshots needed stop being required
        } else if (command instanceof CatalogCommand.CommitSnapshot cs && Boolean.TRUE.equals(result)) {
            // The repair loop keeps every chunk a snapshot needs at its copy count
            for (List<String> list : List.of(cs.snapshot().manifestHashes(), cs.snapshot().dataHashes())) {
                for (String hash : list) requiredCopies.merge(hash, cs.snapshot().copies(), Math::max);
            }
            catalogBackup.markDirty();
        }
    }

    /** The whole catalog was replaced (a snapshot from the leader): rebuild every derived view. */
    private void rebuildCatalogViews() {
        requiredCopies.clear();
        synchronized (stripes) {
            stripes.clear();
            shardHashes.clear();
        }
        reloadCatalog();
    }

    /**
     * Shuts down all active {@link CoordinatorConnection} threads and clears the connection registry.
     */
    public void shutdownAllConnections() {
        for (CoordinatorConnection connection : connections) {
            connection.shutdown();
        }
        connections.clear();
    }

    /**
     * Starts a periodic sweeper that checks node heartbeats.
     * If a node has not been seen within the configured timeout it is marked DOWN.
     */
    private void startNodeSweeper() {
        sweeper.scheduleAtFixedRate(() -> {
            if (!isLeader()) return; // only the leader tracks nodes
            long now = System.currentTimeMillis();

            for (NodeInfo node : nodes.values()) {
                long age = now - node.getLastSeenEpochMs();

                if (node.getStatus() == NodeInfo.Status.UP && age > config.heartbeatTimeoutMs()) {
                    node.markDown();
                    System.out.println("Node " + node.getNodeId() + " is DOWN");
                }
            }
            recordNodesSeen(now);
        }, config.sweepIntervalMs(), config.sweepIntervalMs(), TimeUnit.MILLISECONDS);
    }

    private long nodesSeenIntervalMs() {
        return Math.max(config.sweepIntervalMs(), config.lostAfterMs() / 10);
    }

    /**
     * Every so often, records in the replicated catalog when each live node was last heard from.
     * Heartbeats themselves stay out of the log (they're frequent and change nothing durable),
     * but a coordinator taking over must know how long a silent node has really been gone.
     */
    private void recordNodesSeen(long now) {
        if (!isLeader() || now - lastNodesSeenProposalMs < nodesSeenIntervalMs()) {
            return;
        }
        Map<String, Long> seen = new java.util.TreeMap<>();
        for (NodeInfo n : nodes.values()) {
            if (n.getStatus() == NodeInfo.Status.UP) seen.put(n.getNodeId(), n.getLastSeenEpochMs());
        }
        lastNodesSeenProposalMs = now;
        if (seen.isEmpty()) return;
        try {
            propose(new CatalogCommand.NodesSeen(seen));
        } catch (RuntimeException e) {
            System.out.println("Couldn't record node last-seen times: " + e.getMessage());
        }
    }

    /**
     * Runs the replication engine on its own thread (so heavy planning never delays the
     * heartbeat sweeper). After a Coordinator restart it holds off until every remembered node has
     * re-sent its inventory or been declared lost, so missing-but-unreported copies aren't
     * "repaired" and then removed again.
     */
    private void startRepairLoop() {
        repairLoop.scheduleWithFixedDelay(() -> {
            try {
                if (isLeader()) repairPlanner.runCycle(System.currentTimeMillis());
            } catch (RuntimeException e) {
                System.out.println("Repair cycle failed: " + e); // keep the loop alive
            }
        }, config.repairIntervalMs(), config.repairIntervalMs(), TimeUnit.MILLISECONDS);
    }

    /** Backs up the catalog into the cluster when it changes; while recovering, tries to restore it. */
    private void startCatalogBackups() {
        repairLoop.scheduleWithFixedDelay(() -> {
            try {
                if (isLeader()) catalogBackup.tick(); // merge reported backups; back up when due and changed
            } catch (RuntimeException e) {
                System.out.println("Catalog task failed: " + e);
            }
        }, config.sweepIntervalMs(), config.sweepIntervalMs(), TimeUnit.MILLISECONDS);
    }

    /** Runs a catalog backup now if the catalog changed (tests and diagnostics). */
    public void backUpCatalogNow() {
        catalogBackup.maybeBackUp();
    }

    /** @return why the last catalog backup failed, or null */
    public String catalogBackupWarning() {
        return catalogBackup.lastFailure();
    }

    /** @return true while this Coordinator is waiting to restore its catalog from the cluster */
    public boolean isRecoveringCatalog() {
        return catalogBackup.isRecovering();
    }

    /** A node reported the catalog pointers it holds; unmerged valid ones are merged in. */
    void offerCatalogPointers(List<String> pointerJsons) {
        catalogBackup.offerPointers(pointerJsons);
    }

    /** Runs one round of catalog merging (tests and diagnostics; normally periodic). */
    public void mergeReportedCatalogsNow() {
        catalogBackup.tick();
    }

    /** The newest catalog backup's chunks replace the previous one's on the repair checklist. */
    void catalogChunksChanged(List<String> previous, List<String> current) {
        for (String h : previous) {
            if (!current.contains(h)) requiredCopies.remove(h);
        }
        for (String h : current) {
            requiredCopies.merge(h, CatalogBackup.COPIES, Math::max);
        }
    }

    /** After a catalog restore: rebuild everything derived from the metadata store. */
    void reloadCatalog() {
        // Additive: merging only adds files, and adding never removes anything a concurrent
        // commit just registered
        store.loadRequiredCopies().forEach((h, c) -> requiredCopies.merge(h, c, Math::max));
        for (String h : catalogBackup.currentChunks()) {
            requiredCopies.merge(h, CatalogBackup.COPIES, Math::max);
        }
        synchronized (stripes) {
            java.util.Set<String> present = new java.util.HashSet<>();
            for (MetadataStore.Stripe s : stripes) present.add(s.fileId() + "#" + s.chunkIndex());
            List<MetadataStore.Stripe> added = new ArrayList<>();
            for (MetadataStore.Stripe s : store.loadStripes()) {
                if (present.add(s.fileId() + "#" + s.chunkIndex())) {
                    added.add(s);
                    shardHashes.addAll(s.shardHashes());
                }
            }
            stripes.addAll(added);
        }
    }

    void enqueueTask(String nodeId, com.leo.dfss.protocol.NodeTask task) {
        repairPlanner.enqueue(nodeId, task);
    }

    /** @return repair tasks waiting for this node; handed out in its heartbeat reply */
    public List<com.leo.dfss.protocol.NodeTask> takeRepairTasks(String nodeId) {
        return repairPlanner.drainTasks(nodeId);
    }

    /** Runs one repair cycle now (tests and diagnostics; normally it runs on a schedule). */
    public void runRepairCycle() {
        repairPlanner.runCycle(System.currentTimeMillis());
    }

    /** @return a snapshot of replication health */
    public RepairPlanner.Health health() {
        return repairPlanner.health(System.currentTimeMillis());
    }

    /** @return every stripe of every committed erasure-coded file (live view) */
    public List<MetadataStore.Stripe> stripes() {
        return stripes;
    }

    /** @return true if {@code hash} is a shard of some erasure-coded file */
    boolean isShard(String hash) {
        return shardHashes.contains(hash);
    }

    /** @return chunk hash → copies required, for every chunk of a committed file (live view) */
    Map<String, Integer> requiredCopies() {
        return requiredCopies;
    }

    public CoordinatorConfig getConfig() {
        return config;
    }

    // ------------------------------------------------------------------ files

    /**
     * The result of starting an upload.
     *
     * @param targets nodes every chunk should be written to (one per failure domain)
     * @param warning non-null when fewer than the replication factor of domains are available
     */
    public record UploadPlan(FileMetadata file, List<NodeInfo> targets, String warning) {
    }

    /**
     * Creates a file record in the UPLOADING state and chooses where its chunks should go.
     *
     * @throws IllegalStateException    if no storage nodes are UP
     * @throws IllegalArgumentException if the file would have too many chunks
     */
    public UploadPlan initFileUpload(String filename, long totalSizeBytes, int chunkSizeBytes, int copies) {
        return initFileUpload(filename, totalSizeBytes, chunkSizeBytes, copies, 0, 0, false);
    }

    public UploadPlan initFileUpload(String filename, long totalSizeBytes, int chunkSizeBytes, int copies,
                                     int dataShards, int parityShards) {
        return initFileUpload(filename, totalSizeBytes, chunkSizeBytes, copies, dataShards, parityShards, false);
    }

    /**
     * @param dataShards   erasure coding: data shards per chunk (k); 0 = full copies
     * @param parityShards erasure coding: parity shards per chunk (m)
     * @throws IllegalStateException if erasure coding needs more machines than are UP
     */
    /**
     * @param encrypted the client encrypts chunks and name (recorded so downloads know to decrypt)
     */
    public UploadPlan initFileUpload(String filename, long totalSizeBytes, int chunkSizeBytes, int copies,
                                     int dataShards, int parityShards, boolean encrypted) {
        if (dataShards > 0 || parityShards > 0) {
            return initErasureCodedUpload(filename, totalSizeBytes, chunkSizeBytes, dataShards, parityShards, encrypted);
        }
        if (FileMetadata.totalChunks(totalSizeBytes, chunkSizeBytes) > MAX_CHUNKS_PER_FILE) {
            throw new IllegalArgumentException("File would have more than " + MAX_CHUNKS_PER_FILE
                    + " chunks; use a larger chunk size");
        }
        if (copies < 0 || copies > MAX_COPIES) {
            throw new IllegalArgumentException("copies must be between 1 and " + MAX_COPIES + " (0 for the default)");
        }
        int wanted = copies == 0 ? config.replicationFactor() : copies;

        List<NodeInfo> targets = selectPlacement(wanted);
        if (targets.size() < wanted && awaitingNodes()) {
            throw new RetryLaterException("The coordinator has just taken over and storage nodes are still reconnecting; try again in a moment");
        }
        if (targets.isEmpty()) {
            throw new IllegalStateException("No active storage nodes available");
        }
        String warning = null;
        if (targets.size() < wanted) {
            warning = "Only " + targets.size() + " failure domain(s) available, so this file starts with "
                    + targets.size() + " of " + wanted + " copies; the rest are added when more hosts join";
        }

        FileMetadata file = new FileMetadata(UUID.randomUUID().toString(), filename, totalSizeBytes,
                chunkSizeBytes, FileMetadata.Status.UPLOADING, System.currentTimeMillis(), wanted, 0, 0, encrypted);
        insertFile(file);

        System.out.println("Upload started: " + file.fileName() + " (" + file.fileId() + ") -> "
                + targets.stream().map(NodeInfo::getNodeId).toList());
        return new UploadPlan(file, targets, warning);
    }

    private UploadPlan initErasureCodedUpload(String filename, long totalSizeBytes, int chunkSizeBytes,
                                              int k, int m, boolean encrypted) {
        if (k < 1 || m < 1 || k + m > MAX_SHARDS) {
            throw new IllegalArgumentException("erasure coding needs k >= 1, m >= 1 and k + m <= " + MAX_SHARDS);
        }
        long chunks = FileMetadata.totalChunks(totalSizeBytes, chunkSizeBytes);
        if (chunks * (1 + k + m) > MAX_CHUNKS_PER_FILE) {
            throw new IllegalArgumentException("File has too many chunks for " + k + "+" + m
                    + " erasure coding; use a larger chunk size");
        }
        // Every shard of a chunk must be on a different machine, or losing one machine could
        // take out several shards at once
        List<NodeInfo> targets = selectPlacement(k + m);
        if (targets.size() < k + m && awaitingNodes()) {
            throw new RetryLaterException("The coordinator has just taken over and storage nodes are still reconnecting; try again in a moment");
        }
        if (targets.size() < k + m) {
            throw new IllegalStateException(k + "+" + m + " erasure coding needs " + (k + m)
                    + " machines (failure domains), but only " + targets.size() + " are available");
        }
        FileMetadata file = new FileMetadata(UUID.randomUUID().toString(), filename, totalSizeBytes,
                chunkSizeBytes, FileMetadata.Status.UPLOADING, System.currentTimeMillis(), 1, k, m, encrypted);
        insertFile(file);
        System.out.println("Erasure-coded upload started: " + file.fileName() + " (" + file.fileId() + ", "
                + k + "+" + m + ")");
        return new UploadPlan(file, targets, null);
    }

    private void insertFile(FileMetadata file) {
        if (!Boolean.TRUE.equals(propose(new CatalogCommand.InsertFile(file)))) {
            throw new IllegalStateException("File ID collision; please retry"); // a random UUID: practically impossible
        }
    }

    /**
     * Chooses up to {@code copies} UP nodes for new data:
     * - never two in the same failure domain (copies on one machine fail together),
     * - within a domain, the node with the most free space,
     * - domains ordered by that free space, so new data goes where there is most room.
     */
    List<NodeInfo> selectPlacement(int copies) {
        return selectPlacement(copies, java.util.Set.of(), java.util.Set.of());
    }

    /**
     * As {@link #selectPlacement(int)}, but never choosing a node in {@code excludedDomains} or
     * listed in {@code excludedNodes} (used by repair: skip hosts that already hold the chunk).
     */
    List<NodeInfo> selectPlacement(int copies, java.util.Set<String> excludedDomains,
                                   java.util.Set<String> excludedNodes) {
        Map<String, NodeInfo> bestPerDomain = new HashMap<>();
        for (NodeInfo node : nodes.values()) {
            if (node.getStatus() != NodeInfo.Status.UP
                    || node.getFreeBytes() <= 0                        // full (or at its quota)
                    || excludedDomains.contains(node.getFailureDomain())
                    || excludedNodes.contains(node.getNodeId())) {
                continue;
            }
            bestPerDomain.merge(node.getFailureDomain(), node,
                    (a, b) -> a.getFreeBytes() >= b.getFreeBytes() ? a : b);
        }
        List<NodeInfo> candidates = new ArrayList<>(bestPerDomain.values());
        candidates.sort(Comparator.comparingLong(NodeInfo::getFreeBytes).reversed()
                .thenComparing(NodeInfo::getNodeId));
        return candidates.subList(0, Math.min(copies, candidates.size()));
    }

    /** Outcome of a commit attempt. */
    public record CommitOutcome(String status, int missingChunks, String message) {
        public boolean ok() {
            return "OK".equals(status);
        }
    }

    /**
     * Commits a file: checks its chunk list and that every chunk is held by at least one node,
     * then stores the list and marks the file COMPLETE.
     *
     * If some chunks haven't been reported by nodes yet, returns MISSING_CHUNKS so the client can
     * retry shortly (nodes report new chunks within a fraction of a second).
     */
    public CommitOutcome commitFile(String fileId, List<String> chunkHashes) {
        return commitFile(fileId, chunkHashes, null);
    }

    /**
     * @param manifestMac the client's tag over the file's metadata (stored opaquely; null if unencrypted)
     */
    public CommitOutcome commitFile(String fileId, List<String> chunkHashes, String manifestMac) {
        Optional<FileMetadata> file = store.getFile(fileId);
        if (file.isEmpty()) {
            return new CommitOutcome("ERROR", 0, "Unknown fileId: " + fileId);
        }
        if (file.get().status() == FileMetadata.Status.COMPLETE && alreadyCommittedAs(file.get(), chunkHashes)) {
            // A retry of a commit that took effect (e.g. its reply was lost when leadership moved)
            return new CommitOutcome("OK", 0, "File committed");
        }
        if (file.get().status() != FileMetadata.Status.UPLOADING) {
            return new CommitOutcome("ERROR", 0, "File is not uploading: " + fileId);
        }
        if (file.get().isErasureCoded()) {
            return commitErasureCoded(file.get(), chunkHashes, manifestMac);
        }
        if (chunkHashes.size() != file.get().totalChunks()) {
            return new CommitOutcome("ERROR", 0, "Expected " + file.get().totalChunks()
                    + " chunk hashes but got " + chunkHashes.size());
        }

        int missing = unavailableForCommit(chunkHashes);
        if (missing > 0) {
            return new CommitOutcome("MISSING_CHUNKS", missing, missing + " chunk(s) not yet held by any node");
        }

        // The required-copies checklist is updated as the commit is applied (onCatalogApplied)
        if (!Boolean.TRUE.equals(propose(new CatalogCommand.CommitFile(fileId, List.copyOf(chunkHashes), null,
                manifestMac, System.currentTimeMillis())))) {
            return new CommitOutcome("ERROR", 0, "File is not uploading: " + fileId);
        }
        System.out.println("Committed " + file.get().fileName() + " (" + fileId + "), "
                + chunkHashes.size() + " chunk(s)");
        return new CommitOutcome("OK", 0, "File committed");
    }

    /** @return true if the file was committed with exactly this hash list (as sent by the client) */
    private boolean alreadyCommittedAs(FileMetadata f, List<String> hashes) {
        List<String> chunks = store.getFileChunks(f.fileId());
        if (!f.isErasureCoded()) {
            return chunks.equals(hashes);
        }
        List<String> expected = new ArrayList<>();
        List<List<String>> shards = store.getFileShards(f.fileId());
        for (int c = 0; c < chunks.size(); c++) {
            expected.add(chunks.get(c));
            expected.addAll(shards.get(c));
        }
        return expected.equals(hashes);
    }

    /**
     * Commits an erasure-coded file. The hash list holds, per chunk, the chunk's hash followed by
     * its k + m shard hashes. Every shard must already be held by a node.
     */
    private CommitOutcome commitErasureCoded(FileMetadata file, List<String> hashes, String manifestMac) {
        int n = file.totalShards();
        if (hashes.size() != file.totalChunks() * (1 + n)) {
            return new CommitOutcome("ERROR", 0, "Expected " + file.totalChunks() * (1 + n)
                    + " hashes (chunk + " + n + " shards per chunk) but got " + hashes.size());
        }
        List<String> chunkHashes = new ArrayList<>();
        List<List<String>> shards = new ArrayList<>();
        List<String> allShards = new ArrayList<>();
        for (int i = 0; i < hashes.size(); i += 1 + n) {
            chunkHashes.add(hashes.get(i));
            List<String> stripe = List.copyOf(hashes.subList(i + 1, i + 1 + n));
            shards.add(stripe);
            allShards.addAll(stripe);
        }
        int missing = unavailableForCommit(allShards);
        if (missing > 0) {
            return new CommitOutcome("MISSING_CHUNKS", missing, missing + " shard(s) not yet held by any node");
        }
        // Stripes are recorded as the commit is applied (onCatalogApplied)
        if (!Boolean.TRUE.equals(propose(new CatalogCommand.CommitFile(file.fileId(), chunkHashes, shards,
                manifestMac, System.currentTimeMillis())))) {
            return new CommitOutcome("ERROR", 0, "File is not uploading: " + file.fileId());
        }
        System.out.println("Committed " + file.fileName() + " (" + file.fileId() + "), " + shards.size()
                + " chunk(s) as " + file.dataShards() + "+" + file.parityShards() + " stripes");
        return new CommitOutcome("OK", 0, "File committed");
    }

    /** @return the committed erasure-coded file's shard hashes, per chunk */
    public String getManifestMac(String fileId) {
        return store.getManifestMac(fileId);
    }

    public List<List<String>> getFileShards(String fileId) {
        return store.getFileShards(fileId);
    }

    public Optional<FileMetadata> getFile(String fileId) {
        return store.getFile(fileId);
    }

    /** @return the committed file's chunk hashes, in order */
    public List<String> getFileChunks(String fileId) {
        return store.getFileChunks(fileId);
    }

    public ChunkLocations getChunkLocations() {
        return locations;
    }

    // ------------------------------------------------------------------ nodes

    /**
     * Handles NODE_REGISTER. Re-registering an existing nodeId (e.g. after a node or Coordinator
     * restart) replaces its record, marks it UP and forgets its chunk list, which the node then
     * re-sends in full.
     *
     * Each registration gets a new session ID that heartbeats and chunk reports must echo. If a
     * second process registers with the same nodeId, the first one's next heartbeat is rejected,
     * so it re-registers and re-sends its inventory instead of silently becoming invisible.
     *
     * @return the new session ID, or null if the fields are invalid
     */
    public String registerNode(String nodeId, String host, int port, long capacityBytes, String failureDomain) {
        return registerNode(nodeId, host, port, capacityBytes, -1, failureDomain);
    }

    /**
     * @param freeBytes free space the node reported at registration (negative if unknown)
     */
    public String registerNode(String nodeId, String host, int port, long capacityBytes,
                               long freeBytes, String failureDomain) {
        if (nodeId == null || nodeId.isBlank()) return null;
        if (host == null || host.isBlank()) return null;
        if (port <= 0) return null;
        String domain = (failureDomain == null || failureDomain.isBlank()) ? nodeId : failureDomain;
        // Record the node's identity in the replicated catalog first (only if it changed): it
        // must be known to whichever coordinator leads next. May throw NotLeaderException.
        persistIfChanged(new MetadataStore.StoredNode(nodeId, host, port, domain, capacityBytes,
                freeBytes, System.currentTimeMillis()));
        return registerLocally(nodeId, host, port, capacityBytes, freeBytes, domain);
    }

    private synchronized String registerLocally(String nodeId, String host, int port, long capacityBytes,
                                                long freeBytes, String domain) {
        long now = System.currentTimeMillis();

        NodeInfo previous = nodes.get(nodeId);
        if (previous != null && previous.getStatus() == NodeInfo.Status.UP
                && now - previous.getLastSeenEpochMs() < config.heartbeatTimeoutMs()
                && (!previous.getHost().equals(host) || previous.getPort() != port)) {
            System.out.println("WARNING: node " + nodeId + " registered from " + host + ":" + port
                    + " while still live at " + previous.getHost() + ":" + previous.getPort()
                    + " (duplicate node ID? copied data directory?)");
        }

        String sessionId = UUID.randomUUID().toString();
        NodeInfo node = new NodeInfo(nodeId, host, port, capacityBytes, domain, sessionId, freeBytes, now);
        locations.clearNode(nodeId);
        nodes.put(nodeId, node);

        System.out.println("Node " + node.getNodeId() + " registered at " + host + ":" + port
                + " (domain " + domain + ")");
        // Bring the node's copy of the catalog pointer up to date
        String pointer = catalogBackup.currentPointerJson();
        if (pointer != null) {
            repairPlanner.enqueue(nodeId, com.leo.dfss.protocol.NodeTask.storeCatalogPointer(pointer, config.taskTtlMs()));
        }
        return sessionId;
    }

    /**
     * Handles NODE_HEARTBEAT.
     *
     * @return true if the node is known and the session is current, else false (the node will
     * then re-register)
     */
    public boolean handleHeartbeat(String nodeId, String sessionId, long timeStampEpochMs, long freeBytes) {
        NodeInfo node = nodes.get(nodeId);
        if (node == null || !node.isSession(sessionId)) {
            return false;
        }
        node.updateHeartbeat(timeStampEpochMs, freeBytes); // soft state: not replicated (see recordNodesSeen)
        return true;
    }

    /**
     * Handles NODE_CHUNKS_ADDED: the node now holds these chunks.
     *
     * @return false if the node is unknown or the session is stale (it must register again)
     */
    public boolean chunksAdded(String nodeId, String sessionId, List<String> hashes) {
        return chunksAdded(nodeId, sessionId, hashes, false);
    }

    /**
     * @param inventoryComplete true on the last batch of the node's full inventory
     */
    public boolean chunksAdded(String nodeId, String sessionId, List<String> hashes, boolean inventoryComplete) {
        NodeInfo node = nodes.get(nodeId);
        if (node == null || !node.isSession(sessionId)) {
            return false;
        }
        locations.add(nodeId, hashes);
        if (inventoryComplete) {
            node.markInventoryComplete();
        }
        return true;
    }

    /**
     * @return true when the Coordinator knows where every chunk is: every UP node has sent its
     * full inventory, and every node remembered from a previous run has either re-registered or
     * been declared lost. Until then, missing locations may just be unreported ones, so the
     * replication engine must not act on them.
     */
    boolean hasCompleteView(long now) {
        for (NodeInfo n : nodes.values()) {
            if (n.getStatus() == NodeInfo.Status.UP && !n.isInventoryComplete()) {
                return false;
            }
            if (n.getSessionId() == null && !n.isLost(now, config.lostAfterMs())) {
                return false; // restored from disk, not seen since: its copies are unknown
            }
        }
        return true;
    }

    /**
     * Handles NODE_CHUNKS_REMOVED: the node no longer holds these chunks (e.g. scrubbing found
     * them corrupt). The repair loop then restores the missing copies.
     *
     * @return false if the node is unknown or the session is stale
     */
    public boolean chunksRemoved(String nodeId, String sessionId, List<String> hashes) {
        NodeInfo node = nodes.get(nodeId);
        if (node == null || !node.isSession(sessionId)) {
            return false;
        }
        locations.remove(nodeId, hashes);
        return true;
    }

    /** Proposes the node's record if it is new or its address, domain or capacity changed. */
    private void persistIfChanged(MetadataStore.StoredNode n) {
        for (MetadataStore.StoredNode s : store.loadNodes()) {
            if (s.nodeId().equals(n.nodeId()) && s.host().equals(n.host()) && s.port() == n.port()
                    && s.failureDomain().equals(n.failureDomain()) && s.capacityBytes() == n.capacityBytes()) {
                return;
            }
        }
        propose(new CatalogCommand.UpsertNode(n));
    }

    // ------------------------------------------------------------------ backup snapshots

    /** @return for each hash, whether some node holds that chunk (so a backup needn't upload it) */
    public boolean[] chunksPresent(List<String> hashes) {
        long now = System.currentTimeMillis();
        boolean[] present = new boolean[hashes.size()];
        for (int i = 0; i < hashes.size(); i++) {
            String h = hashes.get(i);
            present[i] = hasLiveHolder(h) && !isDoomed(h, now) && claim(h, now);
            // (claimed: the client will now refer to it without uploading, so GC must leave it)
        }
        return present;
    }

    private boolean hasLiveHolder(String hash) {
        for (String nodeId : locations.nodesFor(hash)) {
            NodeInfo n = nodes.get(nodeId);
            if (n != null && n.getStatus() == NodeInfo.Status.UP) return true;
        }
        return false;
    }

    /** @return false if the claim table is full (then the chunk is treated as absent) */
    private boolean claim(String hash, long now) {
        if (claimedUntil.size() >= MAX_CLAIMS) {
            claimedUntil.values().removeIf(until -> until <= now);
            if (claimedUntil.size() >= MAX_CLAIMS) return false;
        }
        claimedUntil.put(hash, now + config.gcGraceMs());
        return true;
    }

    private boolean isDoomed(String hash, long now) {
        Long until = doomedUntil.get(hash);
        return until != null && until > now;
    }

    /** Chunks a commit can't count on: held by no node, or being garbage collected right now. */
    private int unavailableForCommit(List<String> hashes) {
        long now = System.currentTimeMillis();
        synchronized (gcLock) {
            // Claim first, so a garbage collection that starts after this check leaves them alone
            for (String h : hashes) claimedUntil.put(h, now + config.gcGraceMs());
            int doomed = 0;
            for (String h : hashes) if (isDoomed(h, now)) doomed++;
            return locations.countUnlocated(hashes) + doomed;
        }
    }

    /** Outcome of a garbage collection request. */
    public record GcResult(boolean ran, String message, int candidates, int deleteTasks) {
    }

    /**
     * Frees chunks nothing needs. A chunk is deleted only if no committed file, snapshot or
     * catalog backup needs it, no client was recently told it is present, this coordinator has
     * known about it for longer than the grace period, and (checked by each node) it wasn't written
     * or touched within the grace period. Refuses to run without a complete view of the nodes, or
     * within one grace period of becoming leader (claims made to clients before that are unknown).
     */
    public GcResult collectGarbage(boolean dryRun) {
        long now = System.currentTimeMillis();
        long grace = config.gcGraceMs();
        if (!isLeader()) {
            throw new NotLeaderException(leaderHint());
        }
        if (!hasCompleteView(now)) {
            return new GcResult(false, "Not every storage node has reported its chunks yet; try again shortly", 0, 0);
        }
        if (catalogBackup.hasPendingMerges()) {
            return new GcResult(false, "A catalog backup reported by a node hasn't been merged yet; try again shortly", 0, 0);
        }
        if (now - leaderSinceMs < grace) {
            return new GcResult(false, "This coordinator became leader " + (now - leaderSinceMs) / 1000
                    + " s ago; garbage collection waits one grace period (" + grace / 1000 + " s) so no upload in "
                    + "progress can be affected", 0, 0);
        }
        synchronized (gcLock) {
        claimedUntil.values().removeIf(until -> until <= now);
        doomedUntil.values().removeIf(until -> until <= now);
        java.util.Set<String> keep = store.referencedChunks();
        keep.addAll(catalogBackup.protectedChunks());
        keep.addAll(requiredCopies.keySet());
        keep.addAll(shardHashes);
        List<String> candidates = new ArrayList<>();
        for (String h : locations.heldSince(now - grace)) {
            if (!keep.contains(h) && !claimedUntil.containsKey(h)) candidates.add(h);
        }
        if (dryRun) {
            return new GcResult(true, candidates.size() + " unneeded chunk(s) would be freed", candidates.size(), 0);
        }
        int tasks = 0;
        for (String h : candidates) {
            // Each delete runs within one task lifetime of now, or not at all (see RepairPlanner.drainTasks)
            doomedUntil.put(h, now + config.taskTtlMs() + 5_000);
            for (String nodeId : locations.nodesFor(h)) {
                repairPlanner.enqueue(nodeId, com.leo.dfss.protocol.NodeTask.gcDelete(h, grace, config.taskTtlMs()));
                tasks++;
            }
        }
        System.out.println("Garbage collection: freeing " + candidates.size() + " chunk(s) (" + tasks + " deletion(s))");
        return new GcResult(true, "Freeing " + candidates.size() + " unneeded chunk(s)", candidates.size(), tasks);
        }
    }

    /** What {@link #check()} found. */
    public record CheckReport(int files, List<String> damagedFiles, int snapshots, List<String> damagedSnapshots,
                              int unavailableChunks) {
    }

    /**
     * Checks that every committed file and snapshot can be read: each needs a held copy of every
     * chunk (an erasure-coded file: at least k pieces of every stripe).
     */
    public CheckReport check() {
        java.util.Set<String> unavailable = new java.util.HashSet<>();
        List<String> damagedFiles = new ArrayList<>();
        List<com.leo.dfss.meta.CatalogSnapshot.FileEntry> files = store.exportCatalog();
        for (com.leo.dfss.meta.CatalogSnapshot.FileEntry f : files) {
            boolean damaged = false;
            if (f.dataShards() > 0) {
                for (List<String> stripe : f.shardHashes()) {
                    int held = 0;
                    for (String h : stripe) {
                        if (locations.nodesFor(h).isEmpty()) unavailable.add(h); else held++;
                    }
                    if (held < f.dataShards()) damaged = true;
                }
            } else {
                for (String h : f.chunkHashes()) {
                    if (locations.nodesFor(h).isEmpty()) {
                        unavailable.add(h);
                        damaged = true;
                    }
                }
            }
            if (damaged) damagedFiles.add(f.fileId());
        }
        List<String> damagedSnapshots = new ArrayList<>();
        List<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> snaps = store.loadSnapshots();
        for (com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s : snaps) {
            boolean damaged = false;
            for (List<String> list : List.of(s.manifestHashes(), s.dataHashes())) {
                for (String h : list) {
                    if (locations.nodesFor(h).isEmpty()) {
                        unavailable.add(h);
                        damaged = true;
                    }
                }
            }
            if (damaged) damagedSnapshots.add(s.snapshotId());
        }
        return new CheckReport(files.size(), damagedFiles, snaps.size(), damagedSnapshots, unavailable.size());
    }

    /**
     * Where to put new chunks: one UP node per failure domain, most free space first (as for a
     * file). A new leader still waiting for nodes asks the client to retry shortly.
     */
    public List<NodeInfo> uploadTargets(int copies) {
        if (copies < 0 || copies > MAX_COPIES) {
            throw new IllegalArgumentException("copies must be between 1 and " + MAX_COPIES + " (0 for the default)");
        }
        int wanted = copies == 0 ? config.replicationFactor() : copies;
        List<NodeInfo> targets = selectPlacement(wanted);
        if (targets.size() < wanted && awaitingNodes()) {
            throw new RetryLaterException("The coordinator has just taken over and storage nodes are still reconnecting; try again in a moment");
        }
        if (targets.isEmpty()) {
            throw new IllegalStateException("No active storage nodes available");
        }
        return targets;
    }

    /**
     * Records a backup snapshot once every chunk it needs is held by some node (like a file
     * commit, MISSING_CHUNKS means "nodes are still reporting; retry shortly"). Repeating an
     * identical commit is answered OK.
     */
    public CommitOutcome commitSnapshot(com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s) {
        if (!MetadataStore.isValidSnapshot(s)) {
            return new CommitOutcome("ERROR", 0, "Malformed snapshot");
        }
        Optional<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> existing = store.getSnapshot(s.snapshotId());
        if (existing.isPresent()) {
            return existing.get().equals(s) ? new CommitOutcome("OK", 0, "Snapshot recorded")
                    : new CommitOutcome("ERROR", 0, "A different snapshot already has this ID");
        }
        List<String> all = new ArrayList<>(s.manifestHashes());
        all.addAll(s.dataHashes());
        int missing = unavailableForCommit(all);
        if (missing > 0) {
            return new CommitOutcome("MISSING_CHUNKS", missing, missing + " chunk(s) not yet held by any node");
        }
        if (!Boolean.TRUE.equals(propose(new CatalogCommand.CommitSnapshot(s)))) {
            return new CommitOutcome("ERROR", 0, "Snapshot not recorded");
        }
        System.out.println("Snapshot " + s.snapshotId() + " recorded (" + s.dataHashes().size() + " data chunk(s))");
        return new CommitOutcome("OK", 0, "Snapshot recorded");
    }

    /** @return every backup snapshot, oldest first */
    public List<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> snapshots() {
        return store.loadSnapshots();
    }

    public Optional<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> getSnapshot(String snapshotId) {
        return store.getSnapshot(snapshotId);
    }

    /**
     * Forgets snapshots. Their chunks stay on the nodes until garbage collection finds that
     * nothing needs them.
     *
     * @return how many were forgotten
     */
    public int forgetSnapshots(List<String> snapshotIds, List<String> proofs) {
        if (snapshotIds.isEmpty() || snapshotIds.size() > 10_000 || proofs.size() != snapshotIds.size()
                || !snapshotIds.stream().allMatch(id -> id != null && id.matches("[0-9a-f-]{36}"))) {
            throw new IllegalArgumentException("expected 1 to 10000 snapshot IDs, each with a proof");
        }
        // Only a holder of the data key that made a snapshot may forget it: a machine with just the
        // cluster token (a storage node, perhaps at a friend's) must not be able to get backups deleted
        List<String> allowed = new ArrayList<>();
        for (int i = 0; i < snapshotIds.size(); i++) {
            Optional<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> s = store.getSnapshot(snapshotIds.get(i));
            if (s.isEmpty()) continue; // already gone
            String lock = s.get().forgetVerifier();
            if (lock != null) {
                String proof = proofs.get(i);
                if (proof == null || !proof.matches("[0-9a-f]{64}") || !java.security.MessageDigest.isEqual(
                        com.leo.dfss.crypto.ChunkCipher.verifierOf(proof).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        lock.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                    throw new IllegalArgumentException("Not allowed to forget snapshot " + snapshotIds.get(i)
                            + ": that needs the data key it was made with");
                }
            }
            allowed.add(snapshotIds.get(i));
        }
        if (allowed.isEmpty()) return 0;
        Object r = propose(new CatalogCommand.ForgetSnapshots(List.copyOf(allowed)));
        int n = r instanceof Integer i ? i : 0;
        if (n > 0) catalogBackup.markDirty();
        return n;
    }

    /**
     * Recomputes every chunk's required copy count from the catalog, in place: entries are
     * replaced or removed, never all cleared at once, so the repair loop never sees an empty list.
     */
    private void refreshRequiredCopies() {
        Map<String, Integer> fresh = store.loadRequiredCopies();
        for (String h : catalogBackup.currentChunks()) fresh.merge(h, CatalogBackup.COPIES, Math::max);
        requiredCopies.keySet().retainAll(fresh.keySet());
        requiredCopies.putAll(fresh);
    }

    /** Merges snapshots from a catalog backup (each validated; existing ones left alone). @return added */
    int importSnapshots(List<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> snapshots) {
        int added = 0;
        for (com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s : snapshots) {
            if (!MetadataStore.isValidSnapshot(s)) {
                throw new IllegalArgumentException("catalog backup has a malformed snapshot");
            }
        }
        for (com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s : snapshots) {
            if (store.getSnapshot(s.snapshotId()).isEmpty() && !store.isForgotten(s.snapshotId())
                    && Boolean.TRUE.equals(propose(new CatalogCommand.CommitSnapshot(s)))) {
                added++;
            }
        }
        return added;
    }

    /** Merges a catalog backup's forgotten-snapshot list (and removes any of them present here). */
    void importForgotten(List<String> ids) {
        List<String> valid = ids.stream().filter(id -> id != null && id.matches("[0-9a-f-]{36}")).distinct().toList();
        for (int from = 0; from < valid.size(); from += 10_000) {
            if (propose(new CatalogCommand.ForgetSnapshots(valid.subList(from, Math.min(valid.size(), from + 10_000))))
                    instanceof Integer n && n > 0) {
                catalogBackup.markDirty();
            }
        }
    }

    /** Proposes a catalog setting (catalog backup bookkeeping). */
    void putSetting(String key, String value) {
        propose(new CatalogCommand.PutSetting(key, value));
    }

    /**
     * Merges files from a catalog backup through the replicated log. The whole backup is validated
     * first (all or nothing); large ones go in several log entries, each kept under the size of
     * one Raft message.
     *
     * @return number of files added
     * @throws IllegalArgumentException if any entry is malformed (nothing is imported)
     */
    int importCatalog(List<com.leo.dfss.meta.CatalogSnapshot.FileEntry> files, long importedEpochMs) {
        MetadataStore.validateCatalog(files);
        int imported = 0;
        List<com.leo.dfss.meta.CatalogSnapshot.FileEntry> batch = new ArrayList<>();
        long batchBytes = 0;
        for (com.leo.dfss.meta.CatalogSnapshot.FileEntry f : files) {
            long size = 256L + 32L * (f.chunkHashes().size()
                    + f.shardHashes().stream().mapToLong(List::size).sum());
            if (!batch.isEmpty() && batchBytes + size > RaftNode.MAX_APPEND_BYTES / 2) {
                imported += importBatch(batch, importedEpochMs);
                batch = new ArrayList<>();
                batchBytes = 0;
            }
            batch.add(f);
            batchBytes += size;
        }
        if (!batch.isEmpty() || files.isEmpty()) {
            imported += importBatch(batch, importedEpochMs);
        }
        return imported;
    }

    private int importBatch(List<com.leo.dfss.meta.CatalogSnapshot.FileEntry> batch, long importedEpochMs) {
        Object r = propose(new CatalogCommand.ImportCatalog(List.copyOf(batch), importedEpochMs));
        if (r instanceof IllegalArgumentException e) throw e;
        return r instanceof Integer n ? n : 0;
    }

    /** @return the node registry (nodeId → NodeInfo) */
    public Map<String, NodeInfo> getNodes() {
        return nodes;
    }

    /** @return number of nodes currently marked UP */
    public long countActiveNodes() {
        return nodes.values().stream().filter(n -> n.getStatus() == NodeInfo.Status.UP).count();
    }
}
