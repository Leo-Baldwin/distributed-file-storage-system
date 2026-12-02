package com.leo.dfss.node;

import com.google.gson.Gson;
import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.client.NodeSession;
import com.leo.dfss.protocol.NodeChunksAdded;
import com.leo.dfss.protocol.NodeChunksRemoved;
import com.leo.dfss.protocol.NodeHeartbeatAck;
import com.leo.dfss.protocol.NodeTask;
import com.leo.dfss.protocol.NodeHeartbeat;
import com.leo.dfss.protocol.NodeRegisterAck;
import com.leo.dfss.protocol.NodeRegisterRequest;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Storage Node server.
 *
 * Responsibilities:
 * - Accepts client TCP connections and delegates each connection to a {@link NodeConnection} thread.
 * - Stores and retrieves chunk bytes via {@link ChunkStore}.
 * - Maintains a background client connection to the Coordinator for registration and heartbeats,
 *   reconnecting (with a pause) and re-registering whenever that connection is lost.
 *
 * Threading model:
 * - One thread per incoming client connection (NodeConnection).
 * - One background daemon thread maintains the Coordinator connection and sends periodic heartbeats.
 */
public class NodeServer {

    private static final Gson gson = new Gson();
    private static final long RECONNECT_DELAY_MS = 2_000;
    private static final long CHUNK_REPORT_DELAY_MS = 100;   // how quickly new chunks are reported
    private static final int INVENTORY_BATCH = 100_000;       // hashes per NODE_CHUNKS_ADDED (3.2 MB)

    private final NodeConfig config;
    private final String nodeId; // Persistent across restarts, stored in <dataDir>/node-id
    private final ChunkStore chunkStore;

    // Hashes of chunks stored, or removed, since they were last reported to the Coordinator
    private final LinkedBlockingQueue<String> unreportedChunks = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> unreportedRemovals = new LinkedBlockingQueue<>();

    // Runs repair tasks from the Coordinator (pushing chunks to other nodes)
    private final ExecutorService repairWorkers = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "NodeRepair");
        t.setDaemon(true);
        return t;
    });
    private Thread scrubThread;

    private final CopyOnWriteArrayList<NodeConnection> connections = new CopyOnWriteArrayList<>();

    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile ServerSocket serverSocket;
    private volatile Exception startupError;

    private volatile Socket coordinatorSocket;
    private Thread coordinatorThread;
    private volatile boolean registered;
    private volatile String sessionId; // from the current registration's NODE_REGISTER_ACK

    private volatile boolean running = true;

    /**
     * Creates a NodeServer instance.
     *
     * @throws IllegalStateException if the data directory or node ID file can't be created
     */
    public NodeServer(NodeConfig config) {
        this.config = config;
        this.chunkStore = new ChunkStore(config.dataDir());
        this.nodeId = loadOrCreateNodeId(config.dataDir());
    }

    /**
     * Convenience constructor: a node on the given port and data directory, using a Coordinator
     * on localhost at the default port.
     */
    public NodeServer(int port, Path baseDir) {
        this(NodeConfig.local(port, baseDir, CoordinatorConfig.DEFAULT_PORT));
    }

    public static void main(String[] args) {
        // Example: NodeServer on 9100 storing chunks under ./node-data
        new NodeServer(NodeConfig.DEFAULT_PORT, Path.of("node-data")).start();
    }

    /**
     * Reads this node's ID from {@code <dataDir>/node-id}, creating it on first start.
     * A stable ID lets the Coordinator recognise the node (and, later, the chunks it holds) after a restart.
     */
    static String loadOrCreateNodeId(Path dataDir) {
        try {
            Files.createDirectories(dataDir);
            Path idFile = dataDir.resolve("node-id");
            if (Files.exists(idFile)) {
                String id = Files.readString(idFile, StandardCharsets.UTF_8).trim();
                if (!id.isEmpty()) {
                    return id;
                }
            }
            String id = "node-" + UUID.randomUUID();
            Files.writeString(idFile, id + "\n", StandardCharsets.UTF_8);
            return id;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read or create node ID in " + dataDir, e);
        }
    }

    /**
     * Binds the listening port, starts Coordinator registration/heartbeats, then runs the accept loop.
     * Blocks until the server is shut down.
     */
    public void start() {
        System.out.println("NodeServer starting (node id " + nodeId + ", data " +
                chunkStore.getBaseDir().toAbsolutePath() + ")");

        // Bind first so we register the port we actually got (matters when configured with port 0)
        // Verified: on macOS another program can silently receive local connections to our port
        try (com.leo.dfss.transport.VerifiedListener listener = com.leo.dfss.transport.VerifiedListener.open(config.port())) {
            ServerSocket socket = listener.socket();
            serverSocket = socket;
            ready.countDown();
            System.out.println("NodeServer listening on port " + socket.getLocalPort());

            startCoordinatorClient();
            startScrubber();

            int nextConnectionId = 1;

            while (running) {
                // Blocks until a client connects
                Socket client = listener.accept();

                // One thread per client connection
                NodeConnection connection = new NodeConnection(client, nextConnectionId++, chunkStore,
                        unreportedChunks::add, config.quotaBytes(), config.clusterToken());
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
                System.out.println("NodeServer stopped");
            }
        } finally {
            stopCoordinatorClient();
            shutdownAllConnections();
        }
    }

    private void startCoordinatorClient() {
        coordinatorThread = new Thread(() -> {
            while (running) {
                // Find the coordinator that leads (with several, any of them may), authenticated both ways
                int readTimeout = (int) Math.max(30_000, 3 * config.heartbeatIntervalMs());
                try (com.leo.dfss.client.LeaderLocator.Connection conn = com.leo.dfss.client.LeaderLocator.connect(
                        config.coordinators(), config.clusterToken(), 0, readTimeout)) {
                    Socket socket = conn.socket();
                    coordinatorSocket = socket;
                    TcpMessageReader reader = conn.reader();
                    TcpMessageWriter writer = conn.writer();

                    register(reader, writer);
                    sendFullInventory(reader, writer);

                    // Heartbeat and report new chunks until the connection fails or the
                    // Coordinator stops recognising us
                    long nextHeartbeat = 0;
                    while (running) {
                        long now = System.currentTimeMillis();
                        if (now >= nextHeartbeat) {
                            sendHeartbeat(reader, writer);
                            nextHeartbeat = now + config.heartbeatIntervalMs();
                        }
                        String first = unreportedChunks.poll(
                                Math.min(CHUNK_REPORT_DELAY_MS, Math.max(1, nextHeartbeat - now)),
                                TimeUnit.MILLISECONDS);
                        if (first != null) {
                            List<String> batch = new ArrayList<>();
                            batch.add(first);
                            unreportedChunks.drainTo(batch, INVENTORY_BATCH - 1);
                            sendChunksAdded(reader, writer, batch);
                        }
                        if (!unreportedRemovals.isEmpty()) {
                            List<String> removed = new ArrayList<>();
                            unreportedRemovals.drainTo(removed, INVENTORY_BATCH);
                            sendChunkReport(reader, writer, "NODE_CHUNKS_REMOVED",
                                    gson.toJson(new NodeChunksRemoved(nodeId, sessionId)), removed);
                        }
                    }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    if (running) {
                        System.out.println("Coordinator connection lost (" + e.getMessage() + "), retrying in "
                                + RECONNECT_DELAY_MS + " ms");
                    }
                } finally {
                    registered = false;
                    coordinatorSocket = null;
                }

                // Pause before reconnecting so a down Coordinator isn't hammered in a tight loop
                try {
                    Thread.sleep(RECONNECT_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "NodeCoordinatorClient-" + nodeId);

        coordinatorThread.setDaemon(true);
        coordinatorThread.start();
    }

    /** Sends NODE_REGISTER and requires an OK acknowledgement. */
    private void register(TcpMessageReader reader, TcpMessageWriter writer) throws IOException {
        NodeRegisterRequest request = new NodeRegisterRequest();
        request.setNodeId(nodeId);
        request.setHost(config.advertiseHost()); // null: Coordinator uses the address we connect from
        request.setPort(serverSocket.getLocalPort());
        request.setCapacityBytes(diskSpace(true));
        request.setFreeBytes(diskSpace(false));
        request.setCatalogPointers(readCatalogPointers()); // lets a replacement Coordinator find the catalog
        request.setFailureDomain(config.failureDomain());

        writer.send(new Message("NODE_REGISTER", gson.toJson(request)), null);

        ReceivedMessage ack = reader.read();
        if (ack == null) {
            throw new IOException("Coordinator closed the connection during registration");
        }
        NodeRegisterAck registerAck = "NODE_REGISTER_ACK".equals(ack.getHeader().getType())
                ? gson.fromJson(ack.getHeader().getData(), NodeRegisterAck.class) : null;
        if (registerAck == null || !"OK".equalsIgnoreCase(registerAck.getStatus()) || registerAck.getSessionId() == null) {
            throw new IOException("Registration rejected: " + ack.getHeader().getData());
        }
        sessionId = registerAck.getSessionId();
        registered = true;
        System.out.println("Registered with Coordinator as " + nodeId + " (domain " + config.failureDomain() + ")");
    }

    /**
     * Reports every chunk on disk. The Coordinator forgets a node's chunks when it (re)registers,
     * so this rebuilds its view from what is actually stored here.
     */
    private void sendFullInventory(TcpMessageReader reader, TcpMessageWriter writer) throws IOException {
        List<String> all = chunkStore.listHashes();
        int from = 0;
        do { // at least one batch, even if empty, so the final one can carry inventoryComplete
            int to = Math.min(all.size(), from + INVENTORY_BATCH);
            sendChunkReport(reader, writer, "NODE_CHUNKS_ADDED",
                    gson.toJson(new NodeChunksAdded(nodeId, sessionId, to == all.size())), all.subList(from, to));
            from = to;
        } while (from < all.size());
        System.out.println("Reported " + all.size() + " stored chunk(s) to the Coordinator");
    }

    /** Sends one NODE_CHUNKS_ADDED batch and requires an acknowledgement. */
    private void sendChunksAdded(TcpMessageReader reader, TcpMessageWriter writer, List<String> hashes)
            throws IOException {
        sendChunkReport(reader, writer, "NODE_CHUNKS_ADDED", gson.toJson(new NodeChunksAdded(nodeId, sessionId, false)), hashes);
    }

    private void sendChunkReport(TcpMessageReader reader, TcpMessageWriter writer, String type, String json,
                                 List<String> hashes) throws IOException {
        writer.send(new Message(type, json), ChunkHashes.pack(hashes));
        ReceivedMessage ack = reader.read();
        if (ack == null || !"NODE_CHUNKS_ACK".equals(ack.getHeader().getType())) {
            throw new IOException("Chunk report not acknowledged: " +
                    (ack == null ? "connection closed" : ack.getHeader().getData()));
        }
    }

    /**
     * Sends one heartbeat. Any reply other than NODE_HEARTBEAT_ACK (for example "Unknown nodeId"
     * after a Coordinator restart) throws, which makes the client reconnect and re-register.
     */
    private void sendHeartbeat(TcpMessageReader reader, TcpMessageWriter writer) throws IOException {
        NodeHeartbeat hb = new NodeHeartbeat();
        hb.setNodeId(nodeId);
        hb.setSessionId(sessionId);
        hb.setTimestampEpochMs(System.currentTimeMillis());
        hb.setFreeBytes(diskSpace(false));

        writer.send(new Message("NODE_HEARTBEAT", gson.toJson(hb)), null);

        ReceivedMessage ack = reader.read();
        if (ack == null || !"NODE_HEARTBEAT_ACK".equals(ack.getHeader().getType())) {
            throw new IOException("Heartbeat not acknowledged: " +
                    (ack == null ? "connection closed" : ack.getHeader().getData()));
        }
        NodeHeartbeatAck hbAck = gson.fromJson(ack.getHeader().getData(), NodeHeartbeatAck.class);
        if (hbAck.tasks() != null) {
            long receivedNanos = System.nanoTime();
            for (NodeTask task : hbAck.tasks()) {
                if (task == null || !ChunkHashes.isValid(task.hash())) {
                    continue;
                }
                if (NodeTask.DELETE.equals(task.action()) || NodeTask.GC_DELETE.equals(task.action())) {
                    // Deletes are quick and safety-critical: do them now, never behind a queue of
                    // slow copies, so they can't run long after the Coordinator stopped expecting them
                    perform(task, receivedNanos);
                } else {
                    repairWorkers.submit(() -> perform(task, receivedNanos));
                }
            }
        }
    }

    /**
     * Carries out one task, unless it has waited longer than its time-to-live since it was
     * received (then the Coordinator may already have given up on it and planned around it).
     */
    void perform(NodeTask task, long receivedNanos) {
        long waitedMs = (System.nanoTime() - receivedNanos) / 1_000_000;
        if (waitedMs > task.ttlMs()) {
            System.out.println("Skipping expired " + task.action() + " of " + task.hash()
                    + " (waited " + waitedMs + " ms)");
            return;
        }
        if (NodeTask.DELETE.equals(task.action())) {
            try {
                if (chunkStore.delete(task.hash())) {
                    unreportedRemovals.add(task.hash());
                }
            } catch (IOException e) {
                System.out.println("Delete of " + task.hash() + " failed: " + e.getMessage());
            }
        } else if (NodeTask.GC_DELETE.equals(task.action())) {
            try {
                if (chunkStore.deleteIfUntouchedFor(task.hash(), task.minAgeMs())) {
                    unreportedRemovals.add(task.hash());
                }
            } catch (IOException e) {
                System.out.println("Garbage collection of " + task.hash() + " failed: " + e.getMessage());
            }
        } else if (NodeTask.REPLICATE.equals(task.action()) && task.target() != null) {
            replicate(task);
        } else if (NodeTask.RECONSTRUCT.equals(task.action()) && task.sources() != null) {
            reconstruct(task);
        } else if (NodeTask.STORE_CATALOG_POINTER.equals(task.action()) && task.payload() != null) {
            storeCatalogPointer(task.payload());
        }
    }

    /** How many catalog backup pointers a node keeps (newest first). */
    static final int POINTERS_KEPT = 3;

    private Path catalogPointerFile() {
        return config.dataDir().resolve("catalog-pointers.json");
    }

    /**
     * Keeps a pointer to a backup of the Coordinator's catalog, if it is valid (its tag checks
     * out under the cluster token) and among the newest few. If the Coordinator is ever lost, a
     * replacement collects these from the nodes to restore the catalog.
     */
    synchronized void storeCatalogPointer(String json) {
        com.leo.dfss.common.CatalogPointer incoming = com.leo.dfss.common.CatalogPointer.fromJson(json);
        if (incoming == null || !incoming.isValid(config.clusterToken())) {
            System.out.println("Ignoring an invalid catalog pointer");
            return;
        }
        List<com.leo.dfss.common.CatalogPointer> kept = validCatalogPointers();
        if (kept.stream().anyMatch(p -> p.mac().equals(incoming.mac()))) {
            return;
        }
        kept.add(incoming);
        kept.sort(java.util.Comparator.comparingLong(com.leo.dfss.common.CatalogPointer::generation).reversed());
        List<String> out = kept.stream().limit(POINTERS_KEPT).map(com.leo.dfss.common.CatalogPointer::toJson).toList();
        try {
            Path temp = Files.createTempFile(config.dataDir(), ".catalog-pointers-", ".tmp");
            try {
                Files.writeString(temp, gson.toJson(out));
                Files.move(temp, catalogPointerFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            System.out.println("Couldn't store catalog pointer: " + e.getMessage());
        }
    }

    /** The valid pointers this node holds, newest first. Damaged or forged entries are skipped. */
    private synchronized List<com.leo.dfss.common.CatalogPointer> validCatalogPointers() {
        List<com.leo.dfss.common.CatalogPointer> valid = new ArrayList<>();
        try {
            if (!Files.exists(catalogPointerFile())) {
                return valid;
            }
            String[] stored = gson.fromJson(Files.readString(catalogPointerFile()), String[].class);
            for (String json : stored == null ? new String[0] : stored) {
                com.leo.dfss.common.CatalogPointer p = com.leo.dfss.common.CatalogPointer.fromJson(json);
                if (p != null && p.isValid(config.clusterToken())) {
                    valid.add(p);
                }
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("Catalog pointer file unreadable (" + e.getMessage() + "); ignoring it");
        }
        valid.sort(java.util.Comparator.comparingLong(com.leo.dfss.common.CatalogPointer::generation).reversed());
        return valid;
    }

    /** @return the valid catalog pointers this node holds (JSON), newest first */
    public List<String> readCatalogPointers() {
        return validCatalogPointers().stream().map(com.leo.dfss.common.CatalogPointer::toJson).toList();
    }

    /** @return the newest valid catalog pointer this node holds (JSON), or null */
    public String readCatalogPointer() {
        List<String> all = readCatalogPointers();
        return all.isEmpty() ? null : all.get(0);
    }

    /**
     * Rebuilds a lost erasure-coded shard: fetches any k surviving shards of its stripe (each
     * verified against its hash by {@link NodeSession#downloadChunk}), decodes, checks the result
     * against the expected hash, and stores it here.
     */
    private void reconstruct(NodeTask task) {
        try {
            com.leo.dfss.common.ReedSolomon rs = new com.leo.dfss.common.ReedSolomon(task.dataShards(), task.parityShards());
            if (task.shardIndex() < 0 || task.shardIndex() >= rs.totalShards()) {
                return;
            }
            byte[][] shards = new byte[rs.totalShards()][];
            int have = 0;
            for (NodeTask.ShardSource source : task.sources()) {
                if (have == rs.dataShards()) break;
                int idx = source.shardIndex();
                if (idx < 0 || idx >= rs.totalShards() || shards[idx] != null || !ChunkHashes.isValid(source.hash())) {
                    continue;
                }
                try (NodeSession peer = NodeSession.open(source.node().host(), source.node().port(), config.clusterToken())) {
                    shards[idx] = peer.downloadChunk(source.hash());
                    have++;
                } catch (IOException e) {
                    System.out.println("Rebuild of " + task.hash() + ": shard " + idx + " unavailable from "
                            + source.node() + " (" + e.getMessage() + ")");
                }
            }
            if (have < rs.dataShards()) {
                System.out.println("Rebuild of " + task.hash() + " failed: only " + have + " of "
                        + rs.dataShards() + " shards reachable");
                return;
            }
            rs.reconstruct(shards);
            byte[] rebuilt = shards[task.shardIndex()];
            if (!ChunkHashes.sha256Hex(rebuilt).equals(task.hash())) {
                System.out.println("Rebuild of " + task.hash() + " produced the wrong data; discarded");
                return;
            }
            if (chunkStore.put(task.hash(), rebuilt)) {
                unreportedChunks.add(task.hash());
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("Rebuild of " + task.hash() + " failed: " + e.getMessage());
        }
    }

    /**
     * Carries out a repair task: pushes this node's copy of a chunk to another node. The copy is
     * verified first; a missing or corrupt copy is reported as removed instead of being spread.
     */
    private void replicate(NodeTask task) {
        try {
            byte[] bytes = chunkStore.get(task.hash());
            if (bytes == null) {
                unreportedRemovals.add(task.hash()); // we don't have it after all
                return;
            }
            if (!ChunkHashes.sha256Hex(bytes).equals(task.hash())) {
                if (chunkStore.deleteIfCorrupt(task.hash())) {
                    unreportedRemovals.add(task.hash());
                }
                return; // never spread a corrupt copy
            }
            try (NodeSession target = NodeSession.open(task.target().host(), task.target().port(), config.clusterToken())) {
                target.uploadChunk(task.hash(), bytes);
            }
        } catch (IOException | RuntimeException e) {
            // The Coordinator notices the copy never arrived and retries, possibly via another holder
            System.out.println("Copy of " + task.hash() + " to " + task.target() + " failed: " + e.getMessage());
        }
    }

    private void startScrubber() {
        if (config.scrubIntervalMs() == 0) {
            return;
        }
        scrubThread = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(config.scrubIntervalMs());
                    scrubNow();
                } catch (InterruptedException e) {
                    return;
                } catch (IOException | RuntimeException e) {
                    System.out.println("Scrub failed: " + e.getMessage());
                }
            }
        }, "NodeScrubber-" + nodeId);
        scrubThread.setDaemon(true);
        scrubThread.start();
    }

    /**
     * Re-verifies every stored chunk against its hash, at most {@code scrubBytesPerSecond}.
     * Corrupt copies (bit rot, a bad disk sector) are deleted and reported to the Coordinator,
     * whose repair loop then restores the copy from a healthy holder.
     *
     * @return number of corrupt chunks found
     */
    public int scrubNow() throws IOException, InterruptedException {
        int corrupt = 0;
        long budgetStart = System.nanoTime();
        long bytesThisWindow = 0;
        for (String hash : chunkStore.listHashes()) {
            if (!running) {
                break;
            }
            try {
                if (chunkStore.deleteIfCorrupt(hash)) {
                    corrupt++;
                    unreportedRemovals.add(hash);
                    System.out.println("Scrub: chunk " + hash + " was corrupt; deleted and reported");
                }
            } catch (IOException e) {
                // Unreadable is not corrupt: leave it alone and try again on the next scan
                System.out.println("Scrub: could not read chunk " + hash + " (" + e.getMessage() + "); skipped");
            }
            // Rate limit: sleep whenever we're ahead of the allowed read rate
            bytesThisWindow += chunkStore.sizeOf(hash);
            long elapsedNs = System.nanoTime() - budgetStart;
            long allowedNs = bytesThisWindow * 1_000_000_000L / config.scrubBytesPerSecond();
            if (allowedNs > elapsedNs) {
                Thread.sleep((allowedNs - elapsedNs) / 1_000_000);
            }
        }
        return corrupt;
    }

    /**
     * Capacity (total=true) or free space for chunk data. With a quota, that's the quota and what
     * is left of it (never more than the disk actually has free); otherwise the disk's figures.
     */
    private long diskSpace(boolean total) {
        if (config.quotaBytes() > 0) {
            if (total) {
                return config.quotaBytes();
            }
            long left = Math.max(0, config.quotaBytes() - chunkStore.usedBytes());
            long disk = rawDiskSpace(false);
            return disk >= 0 ? Math.min(left, disk) : left;
        }
        return rawDiskSpace(total);
    }

    /** @return the disk's total or usable space, or -1 if it can't be determined */
    private long rawDiskSpace(boolean total) {
        try {
            var store = Files.getFileStore(config.dataDir());
            return total ? store.getTotalSpace() : store.getUsableSpace();
        } catch (IOException e) {
            return -1; // unknown: the Coordinator keeps its previous value rather than assuming "full"
        }
    }

    private void stopCoordinatorClient() {
        try {
            Socket s = coordinatorSocket;
            if (s != null) {
                s.close();
            }
        } catch (Exception ignored) {
        }

        if (coordinatorThread != null) {
            coordinatorThread.interrupt();
        }
    }

    private void shutdownAllConnections() {
        for (NodeConnection c : connections) {
            c.shutdown();
        }
        connections.clear();
    }

    /**
     * Waits until the listening socket is bound.
     *
     * @throws IllegalStateException if binding failed or did not happen in time
     */
    public void awaitReady(long timeout, TimeUnit unit) throws InterruptedException {
        if (!ready.await(timeout, unit)) {
            throw new IllegalStateException("Node did not start within " + timeout + " " + unit);
        }
        if (startupError != null) {
            throw new IllegalStateException("Node failed to start", startupError);
        }
    }

    /** @return the port actually bound. Call after {@link #awaitReady}. */
    public int getPort() {
        ServerSocket s = serverSocket;
        if (s == null) throw new IllegalStateException("Node is not listening yet");
        return s.getLocalPort();
    }

    /** @return bytes of chunk data this node stores */
    public long usedBytes() {
        return chunkStore.usedBytes();
    }

    /** @return the settings this node was started with */
    public NodeConfig getConfig() {
        return config;
    }

    /** @return this node's data directory */
    public Path getDataDir() {
        return config.dataDir();
    }

    public String getNodeId() {
        return nodeId;
    }

    /** @return true while the node is connected to and registered with the Coordinator */
    public boolean isRegistered() {
        return registered;
    }

    /**
     * Signals the server to stop and closes the listening socket and all active connections.
     */
    public void shutdown() {
        running = false;
        repairWorkers.shutdownNow();
        if (scrubThread != null) {
            scrubThread.interrupt();
        }
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        stopCoordinatorClient();
        shutdownAllConnections();
    }
}
