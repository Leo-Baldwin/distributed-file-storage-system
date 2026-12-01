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
        if ("RETRY_LATER".equals(header.getType())) {
            throw new RetryLaterException(header.getData());
        }
        if (!expectedType.equals(header.getType())) {
            throw new CoordinatorErrorException("Coordinator error: " + header.getData());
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

    /** The coordinator answered with an error: a real answer, not worth retrying. */
    static final class CoordinatorErrorException extends IOException {
        CoordinatorErrorException(String message) {
            super(message);
        }
    }

    /** The coordinator can't answer yet (e.g. it just took over and nodes are reconnecting). */
    static final class RetryLaterException extends IOException {
        RetryLaterException(String message) {
            super(message);
        }
    }

    /** How long {@link #call} keeps retrying while the cluster settles after a failover. */
    static final long SETTLE_MS = 30_000;

    /** A reply and its binary body. */
    record Reply<T>(T value, byte[] body) {
    }

    /**
     * One request to the leader, retried while the cluster settles: if leadership moves
     * (reconnect to the new leader), the leader asks to retry shortly, or the connection drops
     * mid-request (e.g. the leader died before replying; every request is safe to repeat: a
     * repeated commit is recognised, a repeated upload start only leaves an unused record).
     * An error answer is final. With a single coordinator, being unable to connect at all fails
     * at once, as there is nobody else to try.
     */
    static <T> Reply<T> call(ClientConfig config, String type, Object payload, byte[] body, String expectedType,
                             Class<T> responseClass) throws IOException {
        long deadline = System.currentTimeMillis() + SETTLE_MS;
        while (true) {
            boolean connected = false;
            try (CoordinatorClient c = connect(config)) {
                connected = true;
                T value = c.request(type, payload, body, expectedType, responseClass);
                return new Reply<>(value, c.lastBody());
            } catch (CoordinatorErrorException e) {
                throw e;
            } catch (IOException e) {
                boolean settling = e instanceof NotLeaderException || e instanceof RetryLaterException;
                boolean worthRetrying = settling || connected || config.coordinators().size() > 1;
                if (!worthRetrying || System.currentTimeMillis() > deadline) throw e;
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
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
