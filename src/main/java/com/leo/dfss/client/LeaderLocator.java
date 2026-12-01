package com.leo.dfss.client;

import com.leo.dfss.config.HostPort;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.transport.Handshake;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Finds the coordinator that is currently the leader and opens an authenticated connection to
 * it. Each coordinator is asked "are you the leader?" (LEADER_CHECK); one that isn't names the
 * leader if it knows it, and that one is tried next.
 */
public final class LeaderLocator {

    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final long PAUSE_BETWEEN_ROUNDS_MS = 200;

    /** An open, authenticated connection to the leader. */
    public record Connection(Socket socket, TcpMessageReader reader, TcpMessageWriter writer, HostPort leader)
            implements AutoCloseable {
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private LeaderLocator() {
    }

    /**
     * @param candidates every coordinator to try, in order of preference
     * @param waitMs     how long to keep looking (e.g. while an election finishes); 0 = one round
     * @param readTimeoutMs the read timeout to leave on the returned socket
     * @throws IOException if no leader could be reached in time
     */
    public static Connection connect(List<HostPort> candidates, ClusterToken token, long waitMs, int readTimeoutMs)
            throws IOException {
        long deadline = System.currentTimeMillis() + waitMs;
        IOException last = null;
        while (true) {
            Deque<HostPort> queue = new ArrayDeque<>(new LinkedHashSet<>(candidates));
            List<HostPort> tried = new ArrayList<>();
            while (!queue.isEmpty()) {
                HostPort target = queue.poll();
                tried.add(target);
                Socket socket = new Socket();
                try {
                    socket.connect(new InetSocketAddress(target.host(), target.port()), CONNECT_TIMEOUT_MS);
                    socket.setSoTimeout(readTimeoutMs);
                    TcpMessageReader reader = new TcpMessageReader(socket.getInputStream());
                    TcpMessageWriter writer = new TcpMessageWriter(socket.getOutputStream());
                    Handshake.client(socket, reader, writer, token);
                    writer.send(new Message("LEADER_CHECK", ""), null);
                    ReceivedMessage reply = reader.read();
                    if (reply == null) {
                        throw new IOException("closed the connection");
                    }
                    String type = reply.getHeader().getType();
                    if ("LEADER_OK".equals(type)) {
                        return new Connection(socket, reader, writer, target);
                    }
                    if (!"NOT_LEADER".equals(type)) {
                        throw new IOException("unexpected reply " + type);
                    }
                    socket.close();
                    String hint = reply.getHeader().getData();
                    last = new IOException(target + " is not the leader" + (hint == null || hint.isBlank() ? "" : " (leader: " + hint + ")"));
                    if (hint != null && !hint.isBlank()) {
                        try {
                            HostPort leader = HostPort.parse(hint);
                            if (!tried.contains(leader)) {
                                queue.remove(leader);
                                queue.addFirst(leader); // ask the named leader next
                            }
                        } catch (IllegalArgumentException ignored) {
                            // a malformed hint: just carry on through the list
                        }
                    }
                } catch (IOException e) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                    last = new IOException("cannot reach " + target + " (" + e.getMessage() + ")", e);
                }
            }
            if (System.currentTimeMillis() + PAUSE_BETWEEN_ROUNDS_MS > deadline) {
                throw new IOException("No coordinator leader reachable among " + candidates
                        + (last == null ? "" : ": " + last.getMessage()), last);
            }
            try {
                Thread.sleep(PAUSE_BETWEEN_ROUNDS_MS); // e.g. an election in progress
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while looking for the coordinator leader");
            }
        }
    }
}
