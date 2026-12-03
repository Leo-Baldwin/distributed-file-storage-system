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
import java.util.List;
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
    private ClusterState.Snapshots lastSnapshots;

    ClusterWatcher(ClientConfig config, long refreshMs) {
        this.config = config;
        this.refreshMs = refreshMs;
        this.latest = new ClusterState(System.currentTimeMillis(), "Taking the first reading…",
                config.coordinators().stream().map(c -> new ClusterState.Coordinator(c.toString(), "unknown")).toList(),
                null, 0, null, null, List.of());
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
        List<Probe> probes = new ArrayList<>();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Probe>> futures = new ArrayList<>();
            for (HostPort c : coordinators) futures.add(pool.submit(() -> probe(c)));
            for (Future<Probe> f : futures) {
                try {
                    probes.add(f.get());
                } catch (Exception e) {
                    probes.add(new Probe("unreachable", null));
                }
            }
        }
        List<ClusterState.Coordinator> roles = new ArrayList<>();
        Probe leader = null;
        String leaderAddress = null;
        for (int i = 0; i < coordinators.size(); i++) {
            Probe p = probes.get(i);
            roles.add(new ClusterState.Coordinator(coordinators.get(i).toString(), p.role()));
            if (p.connection() != null) {
                if (leader == null) {
                    leader = p;
                    leaderAddress = coordinators.get(i).toString();
                } else {
                    p.close(); // two claim to lead (one hasn't noticed it was replaced yet): use the first
                }
            }
        }

        String problem = null;
        long now = System.currentTimeMillis();
        if (leader == null) {
            problem = "No coordinator is leading right now"
                    + (roles.stream().allMatch(r -> "unreachable".equals(r.role())) ? " (none can be reached)" : "");
        } else {
            try (Probe p = leader) {
                lastStatus = ask(p, "STATUS_REQUEST", "STATUS_RESPONSE", false, StatusResponse.class);
                lastStatusEpochMs = System.currentTimeMillis();
                SnapshotsListResponse list = ask(p, "SNAPSHOTS_LIST_REQUEST", "SNAPSHOTS_LIST_RESPONSE", true,
                        SnapshotsListResponse.class);
                lastSnapshots = summarise(list == null || list.snapshots() == null ? List.of() : list.snapshots());
            } catch (IOException e) {
                problem = "The leader didn't answer: " + e.getMessage();
            }
        }
        ClusterState state = new ClusterState(now, problem, roles, leaderAddress, lastStatusEpochMs, lastStatus,
                lastSnapshots, List.of());
        log.observe(state);
        latest = new ClusterState(state.updatedEpochMs(), state.problem(), state.coordinators(), state.leader(),
                state.statusEpochMs(), state.status(), state.snapshots(), log.recent());
    }

    static ClusterState.Snapshots summarise(List<SnapshotInfo> all) {
        List<ClusterState.Snapshot> recent = all.stream()
                .sorted(Comparator.comparingLong(SnapshotInfo::createdEpochMs).reversed())
                .limit(RECENT_SNAPSHOTS)
                .map(s -> new ClusterState.Snapshot(s.createdEpochMs(), s.manifestChunks() + s.dataChunks(), s.copies()))
                .toList();
        return new ClusterState.Snapshots(all.size(), recent);
    }

    /** One coordinator's answer to "are you the leader?"; the connection is kept open if it is. */
    record Probe(String role, Conn connection) implements AutoCloseable {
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
            Handshake.client(socket, reader, writer, config.clusterToken());
            writer.send(new Message("LEADER_CHECK", ""), null);
            ReceivedMessage reply = reader.read();
            if (reply != null && "LEADER_OK".equals(reply.getHeader().getType())) {
                return new Probe("leader", new Conn(socket, reader, writer));
            }
            socket.close();
            return new Probe(reply != null && "NOT_LEADER".equals(reply.getHeader().getType()) ? "follower" : "unreachable", null);
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            return new Probe("unreachable", null);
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
    }
}
