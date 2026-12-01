package com.leo.dfss.client;

import com.google.gson.Gson;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;

import java.io.IOException;
import com.leo.dfss.config.HostPort;
import java.util.List;
import java.net.Socket;

/**
 * One request/response connection to the Coordinator, shared by the upload and download clients.
 */
final class CoordinatorClient implements AutoCloseable {

    private static final Gson gson = new Gson();
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    private final Socket socket;
    private final TcpMessageReader reader;
    private final TcpMessageWriter writer;
    private ReceivedMessage lastResponse;

    /** How long to keep looking for a leader when there are several coordinators (e.g. mid-election). */
    private static final long FIND_LEADER_MS = 15_000;

    /**
     * Connects to the coordinator that is currently the leader, and authenticates. With a single
     * coordinator this is one attempt; with several it keeps trying while an election finishes.
     */
    static CoordinatorClient connect(ClientConfig config) throws IOException {
        List<HostPort> candidates = config.coordinators();
        try {
            LeaderLocator.Connection c = LeaderLocator.connect(candidates, config.clusterToken(),
                    candidates.size() > 1 ? FIND_LEADER_MS : 0, READ_TIMEOUT_MS);
            return new CoordinatorClient(c.socket(), c.reader(), c.writer());
        } catch (IOException e) {
            throw new IOException(candidates.size() == 1
                    ? "Cannot reach Coordinator at " + candidates.get(0) + " (" + e.getMessage() + ")"
                    : e.getMessage(), e);
        }
    }

    private CoordinatorClient(Socket socket, TcpMessageReader reader, TcpMessageWriter writer) {
        this.socket = socket;
        this.reader = reader;
        this.writer = writer;
    }

    /**
     * Sends a request and parses the reply.
     *
     * @throws IOException if the connection fails or the reply isn't {@code expectedType}
     *                     (an ERROR reply's text becomes the exception message)
     */
    <T> T request(String type, Object payload, byte[] body, String expectedType, Class<T> responseClass)
            throws IOException {
        writer.send(new Message(type, gson.toJson(payload)), body);
        ReceivedMessage resp = reader.read();
        if (resp == null) {
            throw new IOException("Coordinator closed the connection");
        }
        Message header = resp.getHeader();
        if ("NOT_LEADER".equals(header.getType())) {
            throw new NotLeaderException(header.getData());
        }
        if (!expectedType.equals(header.getType())) {
            throw new IOException("Coordinator error: " + header.getData());
        }
        lastResponse = resp;
        return gson.fromJson(header.getData(), responseClass);
    }

    /** The coordinator stopped being the leader during this session; reconnect and retry. */
    static final class NotLeaderException extends IOException {
        NotLeaderException(String hint) {
            super("The coordinator is no longer the leader" + (hint == null || hint.isBlank() ? "" : " (leader: " + hint + ")"));
        }
    }

    /** @return the binary body of the last successful response (may be null) */
    byte[] lastBody() {
        return lastResponse == null ? null : lastResponse.getBody();
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
