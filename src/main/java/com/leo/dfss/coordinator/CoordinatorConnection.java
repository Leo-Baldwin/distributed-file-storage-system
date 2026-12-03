package com.leo.dfss.coordinator;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.protocol.*;
import com.leo.dfss.transport.Handshake;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Per-connection handler for the CoordinatorServer.
 *
 * Responsibilities:
 * - Reads framed protocol messages from a single TCP client (an upload/download client or a node).
 * - Validates and deserialises request payloads. Everything from the network is untrusted:
 *   bad input gets an ERROR reply, never an uncaught exception.
 * - Delegates business logic to {@link CoordinatorServer}.
 *
 * Threading model: one instance (thread) per TCP connection.
 */
public class CoordinatorConnection extends Thread {

    private static final Gson gson = new Gson();

    private final Socket socket;
    private final int connectionId;
    private final CoordinatorServer coordinator;

    private volatile boolean running = true;

    public CoordinatorConnection(Socket socket, int connectionId, CoordinatorServer coordinator) {
        this.socket = socket;
        this.connectionId = connectionId;
        this.coordinator = coordinator;
    }

    @Override
    public void run() {
        try {
            TcpMessageReader reader = new TcpMessageReader(socket.getInputStream());
            TcpMessageWriter writer = new TcpMessageWriter(socket.getOutputStream());

            // Send initial welcome message so client knows connection is established
            if (!Handshake.server(socket, reader, writer, coordinator.getConfig().clusterToken(),
                    "Connection " + connectionId + " ready.")) {
                return; // not a member of this cluster; the finally block closes the socket
            }

            while (running) {
                ReceivedMessage received = reader.read();
                if (received == null) {
                    break; // client disconnected
                }

                Message header = received.getHeader();
                if (header.getType() == null) {
                    writer.send(new Message("ERROR", "Missing message type."), null);
                    continue;
                }

                if ("RAFT_HELLO".equals(header.getType())) {
                    com.leo.dfss.crypto.ClusterToken key = coordinator.getConfig().coordinatorKey();
                    byte[] binding = reader.sessionBinding();
                    if (key == null || binding == null || header.getData() == null || !java.security.MessageDigest.isEqual(
                            header.getData().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                            PeerLinks.raftPeerProof(key, binding).getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                        System.out.println("[" + connectionId + "] Refused a coordinator link: wrong coordinator key");
                        break; // closes the connection
                    }
                    raftPeer = true;
                    continue;
                }
                if ("RAFT".equals(header.getType())) {
                    // Only from another coordinator (it proved the coordinator key on this connection)
                    if (!raftPeer && coordinator.getConfig().clusterToken() != null) {
                        System.out.println("[" + connectionId + "] Refused a Raft message from a connection that "
                                + "hasn't proved the coordinator key");
                        break; // closes the connection
                    }
                    // One-way (its replies come on our link to it)
                    try {
                        coordinator.receiveRaft(received.getBody() == null ? new byte[0] : received.getBody());
                    } catch (IllegalArgumentException e) {
                        System.out.println("[" + connectionId + "] Ignoring a malformed Raft message: " + e.getMessage());
                    }
                    continue;
                }
                if ("LEADER_CHECK".equals(header.getType())) {
                    writer.send(coordinator.isLeader() ? new Message("LEADER_OK", "") : notLeader(), null);
                    continue;
                }
                if (LEADER_ONLY.contains(header.getType()) && !coordinator.isLeader()) {
                    writer.send(notLeader(), null);
                    continue;
                }

                try {
                    switch (header.getType()) {
                        case "FILES_INIT_REQUEST" -> handleFilesInit(header, writer);
                        case "FILES_COMMIT" -> handleFilesCommit(header, received.getBody(), writer);
                        case "FILES_GET_REQUEST" -> handleFilesGet(header, writer);
                        case "NODE_REGISTER" -> handleNodeRegister(header, writer);
                        case "NODE_HEARTBEAT" -> handleNodeHeartbeat(header, writer);
                        case "NODE_CHUNKS_ADDED" -> handleChunksAdded(header, received.getBody(), writer);
                        case "NODE_CHUNKS_REMOVED" -> handleChunksRemoved(header, received.getBody(), writer);
                        case "STATUS_REQUEST" -> handleStatus(writer);
                        case "CHUNKS_PRESENT_REQUEST" -> handleChunksPresent(received.getBody(), writer);
                        case "UPLOAD_TARGETS_REQUEST" -> handleUploadTargets(header, writer);
                        case "SNAPSHOT_COMMIT" -> handleSnapshotCommit(header, received.getBody(), writer);
                        case "SNAPSHOTS_LIST_REQUEST" -> handleSnapshotsList(writer);
                        case "SNAPSHOT_GET_REQUEST" -> handleSnapshotGet(header, writer);
                        case "CHUNK_LOCATIONS_REQUEST" -> handleChunkLocations(received.getBody(), writer);
                        case "SNAPSHOTS_FORGET_REQUEST" -> handleSnapshotsForget(header, writer);
                        case "GC_REQUEST" -> {
                            com.leo.dfss.protocol.GcRequest req = parse(header, com.leo.dfss.protocol.GcRequest.class);
                            CoordinatorServer.GcResult r = coordinator.collectGarbage(req.dryRun());
                            writer.send(new Message("GC_RESPONSE", gson.toJson(new com.leo.dfss.protocol.GcResponse(
                                    r.ran(), r.message(), r.candidates(), r.deleteTasks()))), null);
                        }
                        case "CHECK_REQUEST" -> {
                            CoordinatorServer.CheckReport r = coordinator.check();
                            int n = com.leo.dfss.protocol.CheckResponse.LISTED;
                            writer.send(new Message("CHECK_RESPONSE", gson.toJson(new com.leo.dfss.protocol.CheckResponse(
                                    r.files(), r.damagedFiles().stream().limit(n).toList(), r.damagedFiles().size(),
                                    r.snapshots(), r.damagedSnapshots().stream().limit(n).toList(),
                                    r.damagedSnapshots().size(), r.unavailableChunks()))), null);
                        }
                        case "QUIT" -> {
                            writer.send(new Message("GOODBYE", "Closing connection"), null);
                            running = false;
                        }
                        default -> writer.send(new Message("ERROR", "Unknown message type: " + header.getType()), null);
                    }
                } catch (CoordinatorServer.NotLeaderException e) {
                    writer.send(notLeader(), null); // leadership moved while handling this request
                } catch (CoordinatorServer.RetryLaterException e) {
                    writer.send(new Message("RETRY_LATER", e.getMessage()), null);
                } catch (JsonSyntaxException | IllegalArgumentException e) {
                    writer.send(new Message("ERROR", "Invalid " + header.getType() + ": " + e.getMessage()), null);
                }
            }
        } catch (IOException e) {
            if (running) {
                System.out.println("[" + connectionId + "] Connection error: " + e.getMessage());
            }
        } catch (RuntimeException e) {
            // e.g. a metadata store failure: log it and drop this connection, not the whole server
            System.out.println("[" + connectionId + "] Internal error: " + e);
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Requests only the leader may serve: everything a client or node asks of the coordinator. */
    private static final java.util.Set<String> LEADER_ONLY = java.util.Set.of("FILES_INIT_REQUEST", "FILES_COMMIT",
            "FILES_GET_REQUEST", "NODE_REGISTER", "NODE_HEARTBEAT", "NODE_CHUNKS_ADDED", "NODE_CHUNKS_REMOVED",
            "STATUS_REQUEST", "CHUNKS_PRESENT_REQUEST", "UPLOAD_TARGETS_REQUEST", "SNAPSHOT_COMMIT",
            "SNAPSHOTS_LIST_REQUEST", "SNAPSHOT_GET_REQUEST", "CHUNK_LOCATIONS_REQUEST", "SNAPSHOTS_FORGET_REQUEST",
            "GC_REQUEST", "CHECK_REQUEST");

    private void handleSnapshotsForget(Message header, TcpMessageWriter writer) throws IOException {
        com.leo.dfss.protocol.SnapshotsForgetRequest req = parse(header, com.leo.dfss.protocol.SnapshotsForgetRequest.class);
        int n = coordinator.forgetSnapshots(req.snapshotIds() == null ? List.of() : req.snapshotIds(),
                req.proofs() == null ? List.of() : req.proofs());
        writer.send(new Message("SNAPSHOTS_FORGET_RESPONSE",
                gson.toJson(new com.leo.dfss.protocol.SnapshotsForgetResponse(n))), null);
    }

    /** Most hashes in one presence or location lookup (keeps both directions well under the size limit). */
    static final int MAX_HASHES_PER_LOOKUP = 100_000;

    private static List<String> lookupHashes(byte[] body) {
        List<String> hashes = ChunkHashes.unpack(body == null ? new byte[0] : body);
        if (hashes.size() > MAX_HASHES_PER_LOOKUP) {
            throw new IllegalArgumentException("at most " + MAX_HASHES_PER_LOOKUP + " hashes per request");
        }
        return hashes;
    }

    private void handleChunksPresent(byte[] body, TcpMessageWriter writer) throws IOException {
        boolean[] present = coordinator.chunksPresent(lookupHashes(body));
        byte[] flags = new byte[present.length];
        for (int i = 0; i < present.length; i++) flags[i] = (byte) (present[i] ? 1 : 0);
        writer.send(new Message("CHUNKS_PRESENT_RESPONSE", "{}"), flags);
    }

    private void handleUploadTargets(Message header, TcpMessageWriter writer) throws IOException {
        com.leo.dfss.protocol.UploadTargetsRequest req = parse(header, com.leo.dfss.protocol.UploadTargetsRequest.class);
        try {
            List<NodeEndpoint> targets = coordinator.uploadTargets(req.copies()).stream()
                    .map(n -> new NodeEndpoint(n.getNodeId(), n.getHost(), n.getPort())).toList();
            writer.send(new Message("UPLOAD_TARGETS_RESPONSE",
                    gson.toJson(new com.leo.dfss.protocol.UploadTargetsResponse(targets,
                            req.copies() == 0 ? coordinator.getConfig().replicationFactor() : req.copies()))), null);
        } catch (IllegalStateException e) {
            writer.send(new Message("ERROR", e.getMessage()), null);
        }
    }

    private void handleSnapshotCommit(Message header, byte[] body, TcpMessageWriter writer) throws IOException {
        com.leo.dfss.protocol.SnapshotCommitRequest req = parse(header, com.leo.dfss.protocol.SnapshotCommitRequest.class);
        List<String> hashes = ChunkHashes.unpack(body == null ? new byte[0] : body);
        if (req.manifestChunks() < 1 || req.manifestChunks() > hashes.size()) {
            writer.send(new Message("ERROR", "bad manifest chunk count"), null);
            return;
        }
        com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s = new com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry(
                req.snapshotId(), req.createdEpochMs(), req.label(), req.manifestMac(), req.copies(),
                List.copyOf(hashes.subList(0, req.manifestChunks())),
                List.copyOf(hashes.subList(req.manifestChunks(), hashes.size())), req.forgetVerifier());
        CoordinatorServer.CommitOutcome o = coordinator.commitSnapshot(s);
        writer.send(new Message("SNAPSHOT_COMMIT_ACK",
                gson.toJson(new com.leo.dfss.protocol.SnapshotCommitAck(o.status(), o.message(), o.missingChunks()))), null);
    }

    private static com.leo.dfss.protocol.SnapshotInfo info(com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry s) {
        return new com.leo.dfss.protocol.SnapshotInfo(s.snapshotId(), s.createdEpochMs(), s.label(), s.manifestMac(),
                s.copies(), s.manifestHashes().size(), s.dataHashes().size());
    }

    private void handleSnapshotsList(TcpMessageWriter writer) throws IOException {
        List<com.leo.dfss.protocol.SnapshotInfo> list = coordinator.snapshots().stream()
                .map(CoordinatorConnection::info).toList();
        // In the body (up to 16 MiB), not the 64 KiB header: there can be thousands of snapshots
        writer.send(new Message("SNAPSHOTS_LIST_RESPONSE", "{}"),
                gson.toJson(new com.leo.dfss.protocol.SnapshotsListResponse(list)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void handleSnapshotGet(Message header, TcpMessageWriter writer) throws IOException {
        com.leo.dfss.protocol.SnapshotGetRequest req = parse(header, com.leo.dfss.protocol.SnapshotGetRequest.class);
        Optional<com.leo.dfss.meta.CatalogSnapshot.SnapshotEntry> s =
                req.snapshotId() == null ? Optional.empty() : coordinator.getSnapshot(req.snapshotId());
        if (s.isEmpty()) {
            writer.send(new Message("ERROR", "Unknown snapshot: " + req.snapshotId()), null);
            return;
        }
        List<NodeEndpoint> nodes = new ArrayList<>();
        byte[] placements = placementsFor(s.get().manifestHashes(), nodes);
        writer.send(new Message("SNAPSHOT_GET_RESPONSE",
                gson.toJson(new com.leo.dfss.protocol.SnapshotGetResponse(info(s.get()), nodes))), placements);
    }

    private void handleChunkLocations(byte[] body, TcpMessageWriter writer) throws IOException {
        List<String> hashes = lookupHashes(body);
        if (coordinator.awaitingNodes() && coordinator.getChunkLocations().countUnlocated(hashes) > 0) {
            writer.send(new Message("RETRY_LATER", "The coordinator has just taken over and storage nodes are "
                    + "still reconnecting; try again in a moment"), null);
            return;
        }
        List<NodeEndpoint> nodes = new ArrayList<>();
        byte[] placements = placementsFor(hashes, nodes);
        writer.send(new Message("CHUNK_LOCATIONS_RESPONSE",
                gson.toJson(new com.leo.dfss.protocol.ChunkLocationsResponse(nodes))), placements);
    }

    /** UP holders of each hash (at most MAX_HOLDERS_LISTED), as indexes into {@code nodes} (filled in). */
    private byte[] placementsFor(List<String> hashes, List<NodeEndpoint> nodes) {
        Map<String, Integer> index = new HashMap<>();
        List<ChunkPlacements.Placement> placements = new ArrayList<>(hashes.size());
        ChunkLocations locations = coordinator.getChunkLocations();
        for (String hash : hashes) {
            List<Integer> holders = new ArrayList<>();
            for (String nodeId : locations.nodesFor(hash)) {
                if (holders.size() == CoordinatorServer.MAX_HOLDERS_LISTED) break;
                NodeInfo node = coordinator.getNodes().get(nodeId);
                if (node == null || node.getStatus() != NodeInfo.Status.UP) continue;
                Integer i = index.get(nodeId);
                if (i == null) {
                    i = nodes.size();
                    index.put(nodeId, i);
                    nodes.add(new NodeEndpoint(nodeId, node.getHost(), node.getPort()));
                }
                holders.add(i);
            }
            placements.add(new ChunkPlacements.Placement(hash, holders.stream().mapToInt(Integer::intValue).toArray()));
        }
        return ChunkPlacements.encode(placements);
    }

    /** "Not the leader": the reply's data is the leader's address, or empty if unknown. */
    private Message notLeader() {
        String hint = coordinator.leaderHint();
        return new Message("NOT_LEADER", hint == null ? "" : hint);
    }

    // This connection proved the coordinator key (RAFT_HELLO): it may send Raft messages
    private boolean raftPeer;

    /** Parses the JSON payload of a message, rejecting a missing payload. */
    private static <T> T parse(Message header, Class<T> type) {
        if (header.getData() == null || header.getData().isBlank()) {
            throw new IllegalArgumentException("missing JSON data");
        }
        T value = gson.fromJson(header.getData(), type);
        if (value == null) {
            throw new IllegalArgumentException("missing JSON data");
        }
        return value;
    }

    /**
     * Handles FILES_INIT_REQUEST: validates the request, creates the file record and replies with
     * the nodes to upload to.
     */
    private void handleFilesInit(Message header, TcpMessageWriter writer) throws IOException {
        FilesInitRequest request = parse(header, FilesInitRequest.class);

        String filename = request.filename();
        if (filename == null || filename.isBlank()) {
            writer.send(new Message("ERROR", "Missing file name."), null);
            return;
        }
        // A plain name only: it is later used as a path by downloading clients
        if (filename.equals(".") || filename.equals("..") || filename.contains("/")
                || filename.contains("\\") || filename.indexOf('\0') >= 0) {
            writer.send(new Message("ERROR", "File name must not contain path separators."), null);
            return;
        }
        if (request.totalSizeBytes() < 0) {
            writer.send(new Message("ERROR", "totalSizeBytes must not be negative."), null);
            return;
        }
        if (request.chunkSizeBytes() <= 0 || request.chunkSizeBytes() > com.leo.dfss.config.ClientConfig.MAX_CHUNK_SIZE_BYTES) {
            writer.send(new Message("ERROR",
                    "chunkSizeBytes must be between 1 and " + com.leo.dfss.config.ClientConfig.MAX_CHUNK_SIZE_BYTES + "."), null);
            return;
        }

        CoordinatorServer.UploadPlan plan;
        try {
            plan = coordinator.initFileUpload(filename, request.totalSizeBytes(), request.chunkSizeBytes(),
                    request.copies(), request.dataShards(), request.parityShards(), request.encrypted());
        } catch (IllegalStateException e) {
            // e.g. no storage nodes are UP
            writer.send(new Message("ERROR", e.getMessage()), null);
            return;
        }

        List<NodeEndpoint> targets = plan.targets().stream()
                .map(n -> new NodeEndpoint(n.getNodeId(), n.getHost(), n.getPort()))
                .toList();
        FilesInitResponse response = new FilesInitResponse(plan.file().fileId(),
                (int) plan.file().totalChunks(), plan.file().chunkSizeBytes(), targets, plan.warning(),
                plan.file().dataShards(), plan.file().parityShards());
        writer.send(new Message("FILES_INIT_RESPONSE", gson.toJson(response)), null);
    }

    /**
     * Handles FILES_COMMIT. The body carries the file's ordered chunk hashes.
     */
    private void handleFilesCommit(Message header, byte[] body, TcpMessageWriter writer) throws IOException {
        FilesCommitRequest request = parse(header, FilesCommitRequest.class);
        if (request.fileId() == null || request.fileId().isBlank()) {
            writer.send(new Message("ERROR", "fileId is required"), null);
            return;
        }

        List<String> hashes = ChunkHashes.unpack(body);
        CoordinatorServer.CommitOutcome outcome = coordinator.commitFile(request.fileId(), hashes, request.manifestMac());

        FilesCommitAck ack = new FilesCommitAck(request.fileId(), outcome.status(), outcome.message(),
                outcome.missingChunks());
        writer.send(new Message("FILES_COMMIT_ACK", gson.toJson(ack)), null);
    }

    /**
     * Handles FILES_GET_REQUEST: returns the file's metadata plus, for every chunk, which UP nodes
     * hold it. Only committed files can be downloaded.
     */
    private void handleFilesGet(Message header, TcpMessageWriter writer) throws IOException {
        FilesGetRequest request = parse(header, FilesGetRequest.class);
        if (request.fileId() == null || request.fileId().isBlank()) {
            writer.send(new Message("ERROR", "fileId is required"), null);
            return;
        }

        Optional<FileMetadata> file = coordinator.getFile(request.fileId());
        if (file.isEmpty()) {
            writer.send(new Message("ERROR", "Unknown fileId: " + request.fileId()), null);
            return;
        }
        if (file.get().status() != FileMetadata.Status.COMPLETE) {
            writer.send(new Message("ERROR", "File is not committed yet"), null);
            return;
        }

        // Build a compact node list and, per chunk, indexes into it (UP nodes only)
        List<NodeEndpoint> nodeList = new ArrayList<>();
        Map<String, Integer> nodeIndex = new HashMap<>();
        List<ChunkPlacements.Placement> placements = new ArrayList<>();
        ChunkLocations locations = coordinator.getChunkLocations();

        // Entries in order: per chunk its hash; for an erasure-coded file each chunk's hash (no
        // holders: it only exists to verify the decoded data) is followed by its shards
        List<String> entries = new ArrayList<>();
        List<String> chunkHashes = coordinator.getFileChunks(request.fileId());
        List<List<String>> shards = file.get().isErasureCoded()
                ? coordinator.getFileShards(request.fileId()) : List.of();
        for (int c = 0; c < chunkHashes.size(); c++) {
            entries.add(chunkHashes.get(c));
            if (file.get().isErasureCoded()) {
                entries.addAll(shards.get(c));
            }
        }
        if (coordinator.awaitingNodes()) {
            // Just took over: missing copies may only be unreported ones
            List<String> held = new ArrayList<>();
            for (int e = 0; e < entries.size(); e++) {
                if (!(file.get().isErasureCoded() && e % (1 + file.get().totalShards()) == 0)) held.add(entries.get(e));
            }
            if (locations.countUnlocated(held) > 0) {
                writer.send(new Message("RETRY_LATER", "The coordinator has just taken over and storage nodes are "
                        + "still reconnecting; try again in a moment"), null);
                return;
            }
        }
        for (int e = 0; e < entries.size(); e++) {
            String hash = entries.get(e);
            List<Integer> indexes = new ArrayList<>();
            boolean isChunkEntry = file.get().isErasureCoded() && e % (1 + file.get().totalShards()) == 0;
            if (isChunkEntry) {
                placements.add(new ChunkPlacements.Placement(hash, new int[0]));
                continue;
            }
            for (String nodeId : locations.nodesFor(hash)) {
                if (indexes.size() == CoordinatorServer.MAX_HOLDERS_LISTED) {
                    break;
                }
                NodeInfo node = coordinator.getNodes().get(nodeId);
                if (node == null || node.getStatus() != NodeInfo.Status.UP) {
                    continue;
                }
                Integer idx = nodeIndex.get(nodeId);
                if (idx == null) {
                    idx = nodeList.size();
                    nodeIndex.put(nodeId, idx);
                    nodeList.add(new NodeEndpoint(nodeId, node.getHost(), node.getPort()));
                }
                indexes.add(idx);
            }
            placements.add(new ChunkPlacements.Placement(hash, indexes.stream().mapToInt(Integer::intValue).toArray()));
        }

        FileMetadata f = file.get();
        FilesGetResponse response = new FilesGetResponse(f.fileId(), f.fileName(), f.totalSizeBytes(),
                (int) f.totalChunks(), f.chunkSizeBytes(), nodeList, f.dataShards(), f.parityShards(), f.encrypted(),
                coordinator.getManifestMac(f.fileId()));
        writer.send(new Message("FILES_GET_RESPONSE", gson.toJson(response)), ChunkPlacements.encode(placements));
    }

    /**
     * Handles NODE_REGISTER. If the node doesn't say how clients should reach it, the address it
     * connected from is used.
     */
    private void handleNodeRegister(Message header, TcpMessageWriter writer) throws IOException {
        NodeRegisterRequest req = parse(header, NodeRegisterRequest.class);

        NodeRegisterAck ack = new NodeRegisterAck();
        if (req.getNodeId() == null || req.getNodeId().isBlank() || req.getPort() <= 0) {
            ack.setStatus("ERROR");
            ack.setMessage("Missing/invalid fields (nodeId, port)");
            writer.send(new Message("NODE_REGISTER_ACK", gson.toJson(ack)), null);
            return;
        }

        String host = req.getHost();
        if (host == null || host.isBlank()) {
            host = socket.getInetAddress().getHostAddress();
        }

        String sessionId = coordinator.registerNode(req.getNodeId(), host, req.getPort(),
                req.getCapacityBytes(), req.getFreeBytes(), req.getFailureDomain());

        if (sessionId != null && req.getCatalogPointers() != null) {
            coordinator.offerCatalogPointers(req.getCatalogPointers());
        }
        ack.setStatus(sessionId != null ? "OK" : "ERROR");
        ack.setMessage(sessionId != null ? "Node registered" : "Registration failed (invalid fields)");
        ack.setSessionId(sessionId);
        writer.send(new Message("NODE_REGISTER_ACK", gson.toJson(ack)), null);
    }

    /**
     * Handles NODE_HEARTBEAT. An unknown node gets an ERROR, which makes it re-register.
     */
    private void handleNodeHeartbeat(Message header, TcpMessageWriter writer) throws IOException {
        NodeHeartbeat hb = parse(header, NodeHeartbeat.class);
        if (hb.getNodeId() == null || hb.getNodeId().isBlank()) {
            writer.send(new Message("ERROR", "Heartbeat missing nodeId"), null);
            return;
        }

        long ts = hb.getTimestampEpochMs() > 0 ? hb.getTimestampEpochMs() : System.currentTimeMillis();
        if (!coordinator.handleHeartbeat(hb.getNodeId(), hb.getSessionId(), ts, hb.getFreeBytes())) {
            writer.send(new Message("ERROR", "Unknown node or stale session: " + hb.getNodeId()), null);
            return;
        }

        // Hand the node any repair work waiting for it
        NodeHeartbeatAck ack = new NodeHeartbeatAck("OK", System.currentTimeMillis(),
                coordinator.takeRepairTasks(hb.getNodeId()));
        writer.send(new Message("NODE_HEARTBEAT_ACK", gson.toJson(ack)), null);
    }

    /**
     * Handles NODE_CHUNKS_ADDED: the body lists chunk hashes the node now holds.
     */
    private void handleChunksAdded(Message header, byte[] body, TcpMessageWriter writer) throws IOException {
        NodeChunksAdded msg = parse(header, NodeChunksAdded.class);
        List<String> hashes = ChunkHashes.unpack(body);
        if (!coordinator.chunksAdded(msg.nodeId(), msg.sessionId(), hashes, msg.inventoryComplete())) {
            writer.send(new Message("ERROR", "Unknown node or stale session: " + msg.nodeId()), null);
            return;
        }
        writer.send(new Message("NODE_CHUNKS_ACK", String.valueOf(hashes.size())), null);
    }

    /**
     * Handles NODE_CHUNKS_REMOVED: the body lists chunk hashes the node no longer holds.
     */
    private void handleChunksRemoved(Message header, byte[] body, TcpMessageWriter writer) throws IOException {
        NodeChunksRemoved msg = parse(header, NodeChunksRemoved.class);
        List<String> hashes = ChunkHashes.unpack(body);
        if (!coordinator.chunksRemoved(msg.nodeId(), msg.sessionId(), hashes)) {
            writer.send(new Message("ERROR", "Unknown node or stale session: " + msg.nodeId()), null);
            return;
        }
        writer.send(new Message("NODE_CHUNKS_ACK", String.valueOf(hashes.size())), null);
    }

    /**
     * Handles STATUS_REQUEST: nodes with their state, and replication health.
     */
    private void handleStatus(TcpMessageWriter writer) throws IOException {
        long now = System.currentTimeMillis();
        long lostAfter = coordinator.getConfig().lostAfterMs();
        List<StatusResponse.NodeStatus> nodes = new ArrayList<>();
        for (NodeInfo n : coordinator.getNodes().values()) {
            String state = n.getStatus() == NodeInfo.Status.UP ? "UP" : n.isLost(now, lostAfter) ? "LOST" : "DOWN";
            nodes.add(new StatusResponse.NodeStatus(n.getNodeId(), n.getHost(), n.getPort(), n.getFailureDomain(),
                    state, coordinator.getChunkLocations().chunkCount(n.getNodeId()), n.getFreeBytes(),
                    n.getCapacityBytes(), n.getLastSeenEpochMs()));
        }
        nodes.sort(java.util.Comparator.comparing(StatusResponse.NodeStatus::failureDomain)
                .thenComparing(StatusResponse.NodeStatus::nodeId));

        RepairPlanner.Health h = coordinator.health();
        StatusResponse response = new StatusResponse(nodes, h.chunks(), h.healthy(), h.underReplicated(),
                h.unavailable(), h.tasksInFlight(), h.repairsCompleted(), h.movesCompleted(),
                h.surplusRemoved(), h.tasksAbandoned(), coordinator.catalogBackupWarning(),
                coordinator.awaitingNodes() || !coordinator.hasCompleteView(now));
        writer.send(new Message("STATUS_RESPONSE", gson.toJson(response)), null);
    }

    public void shutdown() {
        running = false;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
