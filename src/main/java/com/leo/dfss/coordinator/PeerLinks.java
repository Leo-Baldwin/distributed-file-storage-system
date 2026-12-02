package com.leo.dfss.coordinator;

import com.leo.dfss.config.HostPort;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.raft.RaftCodec;
import com.leo.dfss.raft.RaftDriver;
import com.leo.dfss.raft.RaftMessage;
import com.leo.dfss.transport.Handshake;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Carries Raft messages to the other coordinators: one outgoing, authenticated connection per
 * peer, each with its own sending thread and a bounded queue. Messages only flow one way on a
 * link (replies come back on the peer's own link to us). If a peer is slow or unreachable its
 * queue fills and further messages are dropped, which Raft tolerates: it resends what matters.
 */
final class PeerLinks implements RaftDriver.Transport, AutoCloseable {

    private static final int QUEUE_CAPACITY = 1024;
    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final long MAX_BACKOFF_MS = 1_000;

    private final Map<String, Link> links = new HashMap<>();

    PeerLinks(List<HostPort> peers, ClusterToken token, ClusterToken coordinatorKey) {
        for (HostPort p : peers) {
            Link link = new Link(p, token, coordinatorKey);
            links.put(p.toString(), link);
            link.start();
        }
    }

    @Override
    public void send(RaftMessage message) {
        Link link = links.get(message.to());
        if (link != null) {
            link.queue.offer(message); // false (full): dropped, Raft will retry
        }
    }

    @Override
    public void close() {
        for (Link l : links.values()) l.shutdown();
    }

    /** Proof that the sender holds the coordinator key, valid only on the connection it is bound to. */
    static String raftPeerProof(ClusterToken coordinatorKey, byte[] sessionBinding) {
        return java.util.HexFormat.of().formatHex(coordinatorKey.mac(("dfs-raft-peer-v1|"
                + java.util.HexFormat.of().formatHex(sessionBinding)).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    private static final class Link extends Thread {
        private final HostPort peer;
        private final ClusterToken token;
        private final ClusterToken coordinatorKey;
        final BlockingQueue<RaftMessage> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        private volatile boolean running = true;
        private volatile Socket socket;

        Link(HostPort peer, ClusterToken token, ClusterToken coordinatorKey) {
            super("RaftLink-" + peer);
            this.peer = peer;
            this.token = token;
            this.coordinatorKey = coordinatorKey;
            setDaemon(true);
        }

        @Override
        public void run() {
            long backoff = 50;
            while (running) {
                try (Socket s = new Socket()) {
                    socket = s;
                    s.connect(new InetSocketAddress(peer.host(), peer.port()), CONNECT_TIMEOUT_MS);
                    TcpMessageReader reader = new TcpMessageReader(s.getInputStream());
                    TcpMessageWriter writer = new TcpMessageWriter(s.getOutputStream());
                    Handshake.client(s, reader, writer, token);
                    if (coordinatorKey != null) {
                        // Prove this link is a coordinator's, bound to this very connection
                        writer.send(new Message("RAFT_HELLO", raftPeerProof(coordinatorKey, reader.sessionBinding())), null);
                    }
                    backoff = 50;
                    while (running) {
                        RaftMessage m = queue.poll(1, TimeUnit.SECONDS);
                        if (m != null) {
                            writer.send(new Message("RAFT", ""), RaftCodec.encode(m));
                        }
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (IOException | RuntimeException e) {
                    // unreachable or dropped: messages queued meanwhile are stale anyway
                    queue.clear();
                }
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    return;
                }
                backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
            }
        }

        void shutdown() {
            running = false;
            interrupt();
            Socket s = socket;
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
