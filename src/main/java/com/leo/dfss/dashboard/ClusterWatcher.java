package com.leo.dfss.dashboard;

import com.google.gson.Gson;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.config.HostPort;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.protocol.SnapshotInfo;
import com.leo.dfss.protocol.SnapshotsListResponse;
import com.leo.dfss.protocol.StatusResponse;
import com.leo.dfss.transport.Handshake;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

/**
 * Takes a reading of the cluster every {@code refreshMs}: asks every coordinator whether it leads
 * (all at once, so one unplugged machine doesn't hold up the rest), then asks the leader for its
 * status and snapshot list. Short timeouts throughout: during a failover the page should say so
 * within a few seconds, not freeze. Only reads: it never changes anything in the cluster.
 */
final class ClusterWatcher implements AutoCloseable {

    static final int CONNECT_TIMEOUT_MS = 1_000;
    static final int READ_TIMEOUT_MS = 3_000;
    static final long ROUND_LIMIT_MS = 4_500;
    private static final int RECENT_SNAPSHOTS = 10;
    private static final Gson GSON = new Gson();

    private final ClientConfig config;
    private final long refreshMs;
    private final EventLog log = new EventLog();
    private final Thread thread;
    private volatile boolean running = true;
    private volatile ClusterState latest;
    // Kept between readings, so the page still shows the last figures while no leader can answer
    private StatusResponse lastStatus;
    private long lastStatusEpochMs;
    private String lastStatusFrom;
    private ClusterState.Snapshots lastSnapshots;
    private final Map<String, String> lastDetail = new HashMap<>();

    ClusterWatcher(ClientConfig config, long refreshMs) {
        this.config = config;
        this.refreshMs = refreshMs;
        this.latest = new ClusterState(System.currentTimeMillis(), "Taking the first reading…",
                config.coordinators().stream().map(c -> new ClusterState.Coordinator(c.toString(), "unknown", null)).toList(),
                null, 0, null, null, null, List.of());
        this.thread = new Thread(this::loop, "dashboard-watcher");
        this.thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    /** @return the latest reading */
    ClusterState latest() {
        return latest;
    }

    private void loop() {
        while (running) {
            long started = System.currentTimeMillis();
            try {
                refresh();
            } catch (RuntimeException e) {
                System.err.println("Dashboard: reading failed: " + e);
            }
            long wait = refreshMs - (System.currentTimeMillis() - started);
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Takes one reading now (also used directly by tests). */
    synchronized void refresh() {
        List<HostPort> coordinators = config.coordinators();
        List<Probe> probes = probeAll(coordinators);
        List<ClusterState.Coordinator> roles = new ArrayList<>();
        for (int i = 0; i < coordinators.size(); i++) {
            Probe p = probes.get(i);
            roles.add(new ClusterState.Coordinator(coordinators.get(i).toString(), p.role(), p.detail()));
            String key = coordinators.get(i).toString();
            if (p.detail() != null && !p.detail().equals(lastDetail.get(key))) {
                System.err.println("Dashboard: " + key + ": " + p.detail());
            }
            if (p.detail() == null) lastDetail.remove(key); else lastDetail.put(key, p.detail());
        }

        int chosen = chooseLeader(coordinators, probes);
        for (int i = 0; i < probes.size(); i++) {
            if (i != chosen) probes.get(i).close();
        }
        String problem = null;
        String leaderAddress = chosen >= 0 ? coordinators.get(chosen).toString() : null;
        long now = System.currentTimeMillis();
        if (chosen == -2) {
            problem = "Two coordinators both claim to lead (one hasn't noticed it was replaced): waiting for that to settle";
        } else if (chosen < 0) {
            problem = "No coordinator is leading right now"
                    + (roles.stream().allMatch(r -> "unreachable".equals(r.role())) ? " (none can be reached)" : "");
        } else {
            try (Probe p = probes.get(chosen)) {
                StatusResponse status = ask(p, "STATUS_REQUEST", "STATUS_RESPONSE", false, StatusResponse.class);
                if (status != null && status.settling() && lastStatus != null) {
                    // Its nodes are still reconnecting: every one looks down and every copy missing,
                    // which isn't true. Keep the previous figures until it has the full picture
                    problem = "New leader: storage nodes are reconnecting";
                } else {
                    lastStatus = status;
                    lastStatusEpochMs = System.currentTimeMillis();
                    lastStatusFrom = leaderAddress;
                    if (status != null && status.settling()) problem = "New leader: storage nodes are reconnecting";
                }
                SnapshotsListResponse list = ask(p, "SNAPSHOTS_LIST_REQUEST", "SNAPSHOTS_LIST_RESPONSE", true,
                        SnapshotsListResponse.class);
                lastSnapshots = summarise(list == null || list.snapshots() == null ? List.of() : list.snapshots());
            } catch (IOException e) {
                problem = "The leader didn't answer: " + e.getMessage();
            }
        }
        ClusterState state = new ClusterState(now, problem, roles, leaderAddress, lastStatusEpochMs, lastStatusFrom,
                lastStatus, lastSnapshots, List.of());
        log.observe(state);
        latest = new ClusterState(state.updatedEpochMs(), state.problem(), state.coordinators(), state.leader(),
                state.statusEpochMs(), state.statusFrom(), state.status(), state.snapshots(), log.recent());
    }

    /**
     * Probes every coordinator at once, giving up on the whole round after {@link #ROUND_LIMIT_MS}
     * so one hung machine can't hold up the page. A probe still running then is closed when it ends.
     */
    private List<Probe> probeAll(List<HostPort> coordinators) {
        var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        List<Future<Probe>> futures = new ArrayList<>();
        for (HostPort c : coordinators) futures.add(pool.submit(() -> probe(c)));
        pool.shutdown();
        long deadline = System.currentTimeMillis() + ROUND_LIMIT_MS;
        List<Probe> probes = new ArrayList<>();
        for (Future<Probe> f : futures) {
            try {
                probes.add(f.get(Math.max(1, deadline - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS));
            } catch (java.util.concurrent.TimeoutException e) {
                probes.add(new Probe("unreachable", null, null, "didn't answer within " + ROUND_LIMIT_MS / 1000 + " s"));
                Thread.ofVirtual().start(() -> { // close it whenever it finishes
                    try {
                        f.get().close();
                    } catch (Exception ignored) {
                    }
                });
            } catch (Exception e) {
                probes.add(new Probe("unreachable", null, null, String.valueOf(e.getMessage())));
            }
        }
        return probes;
    }

    /**
     * @return the index of the coordinator to read from; -1 if none leads; -2 if several claim
     * to and the followers don't settle which (an old leader cut off from the others keeps
     * claiming until it notices, and its figures would be stale)
     */
    static int chooseLeader(List<HostPort> coordinators, List<Probe> probes) {
        List<Integer> claimants = new ArrayList<>();
        for (int i = 0; i < probes.size(); i++) {
            if (probes.get(i).connection() != null) claimants.add(i);
        }
        if (claimants.isEmpty()) return -1;
        if (claimants.size() == 1) return claimants.get(0);
        // Ask the followers: the one they name is the real leader
        Map<Integer, Integer> votes = new HashMap<>();
        for (Probe p : probes) {
            if (p.leaderHint() == null) continue;
            for (int i : claimants) {
                if (coordinators.get(i).toString().equals(p.leaderHint())) votes.merge(i, 1, Integer::sum);
            }
        }
        if (votes.size() == 1) return votes.keySet().iterator().next();
        return -2;
    }

    static ClusterState.Snapshots summarise(List<SnapshotInfo> all) {
        List<ClusterState.Snapshot> recent = all.stream()
                .sorted(Comparator.comparingLong(SnapshotInfo::createdEpochMs).reversed())
                .limit(RECENT_SNAPSHOTS)
                .map(s -> new ClusterState.Snapshot(s.createdEpochMs(), s.manifestChunks() + s.dataChunks(), s.copies()))
                .toList();
        return new ClusterState.Snapshots(all.size(), recent);
    }

    /**
     * One coordinator's answer to "are you the leader?": the connection is kept open if it is; a
     * follower may name the leader; {@code detail} says why it couldn't be asked.
     */
    record Probe(String role, Conn connection, String leaderHint, String detail) implements AutoCloseable {
        @Override
        public void close() {
            if (connection != null) {
                try {
                    connection.socket().close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    record Conn(Socket socket, TcpMessageReader reader, TcpMessageWriter writer) {
    }

    private Probe probe(HostPort target) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(target.host(), target.port()), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            TcpMessageReader reader = new TcpMessageReader(socket.getInputStream());
            TcpMessageWriter writer = new TcpMessageWriter(socket.getOutputStream());
            // A hung process still accepts connections: wait no longer than usual for its greeting
            Handshake.client(socket, reader, writer, config.clusterToken(), READ_TIMEOUT_MS);
            writer.send(new Message("LEADER_CHECK", ""), null);
            ReceivedMessage reply = reader.read();
            String type = reply == null ? null : reply.getHeader().getType();
            if ("LEADER_OK".equals(type)) {
                return new Probe("leader", new Conn(socket, reader, writer), null, null);
            }
            socket.close();
            if ("NOT_LEADER".equals(type)) {
                String hint = reply.getHeader().getData();
                return new Probe("follower", null, hint == null || hint.isBlank() ? null : hint.strip(), null);
            }
            return new Probe("unreachable", null, null, type == null ? "closed the connection" : "unexpected reply " + type);
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return new Probe("unreachable", null, null, String.valueOf(e.getMessage()));
        }
    }

    private static <T> T ask(Probe p, String type, String expected, boolean inBody, Class<T> cls) throws IOException {
        p.connection().writer().send(new Message(type, "{}"), null);
        ReceivedMessage reply = p.connection().reader().read();
        if (reply == null) throw new IOException("closed the connection");
        String got = reply.getHeader().getType();
        if ("RETRY_LATER".equals(got)) throw new IOException("it has just taken over and is waiting for nodes to report in");
        if ("NOT_LEADER".equals(got)) throw new IOException("it has just stopped leading");
        if (!expected.equals(got)) throw new IOException("unexpected reply " + got);
        String json = inBody
                ? (reply.getBody() == null ? null : new String(reply.getBody(), StandardCharsets.UTF_8))
                : reply.getHeader().getData();
        return json == null ? null : GSON.fromJson(json, cls);
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
        try {
            thread.join(ROUND_LIMIT_MS + 2 * READ_TIMEOUT_MS); // let a reading in progress close its connections
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
