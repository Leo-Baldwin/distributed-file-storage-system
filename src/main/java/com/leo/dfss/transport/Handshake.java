package com.leo.dfss.transport;

import com.google.gson.Gson;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.protocol.Message;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Mutual authentication at the start of every connection, proving both ends hold the cluster
 * token without sending it:
 *
 * <pre>
 *   server → WELCOME     {serverChallenge}
 *   client → AUTH        {clientChallenge, proof = HMAC(token, "client" | sc | cc)}
 *   server → AUTH_OK     {proof = HMAC(token, "server" | sc | cc)}     or ERROR + close
 * </pre>
 *
 * Both challenges are fresh random values, so a recorded exchange can't be replayed, and the
 * client checks the server's proof, so an impostor server is rejected too. With no token
 * configured on either side, WELCOME carries no challenge and the handshake is skipped (only for
 * explicitly insecure setups and old tests).
 *
 * <b>Session integrity.</b> Both sides then derive one key per direction from the token and
 * both challenges, and every later message carries an HMAC over its sequence number, header and
 * body ({@link TcpMessageReader#enableMac}). Someone on the network path who lets the handshake
 * complete (or relays it) therefore can't inject, alter, replay or reorder anything afterwards.
 *
 * <b>Before authentication</b> a peer may send one small message (no body), must finish within
 * one overall deadline, and only a limited number may be pending at once, so tokenless peers
 * can't exhaust memory or threads.
 *
 * The handshake authenticates; it does not encrypt the connection. Data is already encrypted by
 * clients and verified by hash; for network-level privacy run the cluster over WireGuard/Tailscale.
 */
public final class Handshake {

    /** WELCOME payload. A null challenge means the server doesn't require authentication. */
    public record Welcome(String text, String challenge) {
    }

    private record Auth(String clientChallenge, String proof) {
    }

    private record AuthOk(String proof) {
    }

    private static final Gson GSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int HANDSHAKE_TIMEOUT_MS = 10_000;
    /** How long a client waits for a server's greeting and authentication replies. */
    public static final int GREETING_TIMEOUT_MS = 10_000;
    private static final int MAX_PREAUTH_HEADER_BYTES = 1024;
    static final int MAX_PENDING_HANDSHAKES = 64;

    // Unauthenticated connections currently in the handshake, across this whole process
    private static final java.util.concurrent.Semaphore PENDING = new java.util.concurrent.Semaphore(MAX_PENDING_HANDSHAKES);
    // Closes sockets that don't finish the handshake in time, however slowly they trickle bytes
    private static final java.util.concurrent.ScheduledExecutorService DEADLINES =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "HandshakeDeadlines");
                t.setDaemon(true);
                return t;
            });

    private Handshake() {
    }

    /**
     * Server side. Sends WELCOME and, if a token is configured, requires a valid AUTH.
     *
     * @return true if the peer may proceed; false if it failed (an ERROR has been sent: close it)
     */
    public static boolean server(Socket socket, TcpMessageReader reader, TcpMessageWriter writer,
                                 ClusterToken token, String welcomeText) throws IOException {
        String serverChallenge = token == null ? null : randomHex();
        writer.send(new Message("WELCOME", GSON.toJson(new Welcome(welcomeText, serverChallenge))), null);
        if (token == null) {
            return true;
        }

        if (!PENDING.tryAcquire()) {
            log(socket, "too many connections authenticating");
            writer.send(new Message("ERROR", "Too many connections are authenticating; try again"), null);
            return false;
        }
        // One deadline for the whole handshake: a peer sending a byte every few seconds can't
        // keep resetting a per-read timeout
        java.util.concurrent.ScheduledFuture<?> deadline = DEADLINES.schedule(() -> {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }, HANDSHAKE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            // Only a small AUTH message is acceptable before authentication: no large allocations
            ReceivedMessage msg;
            try {
                msg = reader.read(MAX_PREAUTH_HEADER_BYTES, 0);
            } catch (IOException e) {
                log(socket, "bad or late AUTH (" + e.getMessage() + ")");
                return false; // oversized, malformed, or closed by the deadline
            }
            if (msg == null) {
                log(socket, "peer closed the connection before authenticating");
                return false;
            }
            if (!"AUTH".equals(msg.getHeader().getType())) {
                log(socket, "sent " + msg.getHeader().getType() + " before authenticating");
                writer.send(new Message("ERROR", "Authentication required"), null);
                return false;
            }
            Auth auth;
            try {
                auth = GSON.fromJson(msg.getHeader().getData(), Auth.class);
            } catch (RuntimeException e) {
                auth = null;
            }
            if (auth == null || auth.clientChallenge() == null || auth.proof() == null
                    || !validHex(auth.clientChallenge()) || !validHex(auth.proof())
                    || !MessageDigest.isEqual(HexFormat.of().parseHex(auth.proof()),
                    proof(token, "client", serverChallenge, auth.clientChallenge()))) {
                log(socket, "wrong proof (different cluster token?)");
                writer.send(new Message("ERROR", "Authentication failed"), null);
                return false;
            }
            writer.send(new Message("AUTH_OK", GSON.toJson(new AuthOk(
                    HexFormat.of().formatHex(proof(token, "server", serverChallenge, auth.clientChallenge()))))), null);
            // Everything after this point is authenticated message by message
            reader.enableMac(sessionKey(token, "c2s", serverChallenge, auth.clientChallenge()));
            writer.enableMac(sessionKey(token, "s2c", serverChallenge, auth.clientChallenge()));
            return true;
        } finally {
            deadline.cancel(false);
            PENDING.release();
        }
    }

    /**
     * Client side. Reads WELCOME and authenticates if the server asks.
     *
     * @throws IOException if authentication fails in either direction, or the server requires a
     *                     token the client doesn't have (or vice versa)
     */
    public static void client(java.net.Socket socket, TcpMessageReader reader, TcpMessageWriter writer, ClusterToken token)
            throws IOException {
        client(socket, reader, writer, token, GREETING_TIMEOUT_MS);
    }

    /**
     * Client side over {@code socket}: waits at most {@code greetingTimeoutMs} for the server's
     * replies, then restores the socket's normal timeout. Something that accepts connections but
     * never greets us is not a DFS server (e.g. another program on the same port), and that
     * deserves a clear error rather than a long silent wait.
     */
    public static void client(java.net.Socket socket, TcpMessageReader reader, TcpMessageWriter writer, ClusterToken token,
                              int greetingTimeoutMs) throws IOException {
        int normal = socket.getSoTimeout();
        socket.setSoTimeout(greetingTimeoutMs);
        try {
            client(reader, writer, token);
        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("No reply from " + socket.getRemoteSocketAddress() + " within "
                    + greetingTimeoutMs / 1000.0 + " s while connecting. It may not be a DFS server:"
                    + " is another program using that port?", e);
        }
        socket.setSoTimeout(normal);
    }

    public static void client(TcpMessageReader reader, TcpMessageWriter writer, ClusterToken token) throws IOException {
        ReceivedMessage msg = reader.read();
        if (msg == null) {
            throw new IOException("Peer closed the connection before sending WELCOME");
        }
        if (!"WELCOME".equals(msg.getHeader().getType())) {
            throw new IOException("Peer sent " + msg.getHeader().getType() + " instead of WELCOME: " + msg.getHeader().getData());
        }
        Welcome welcome;
        try {
            welcome = GSON.fromJson(msg.getHeader().getData(), Welcome.class);
        } catch (RuntimeException e) {
            welcome = new Welcome(msg.getHeader().getData(), null); // a plain-text WELCOME: no auth
        }
        String serverChallenge = welcome == null ? null : welcome.challenge();
        if (serverChallenge == null) {
            if (token != null) {
                // We expect a cluster member; an unauthenticated server could be anyone
                throw new IOException("Peer does not authenticate (is it part of this cluster?)");
            }
            return;
        }
        if (token == null) {
            throw new IOException("Peer requires a cluster token, and none is configured");
        }
        if (!validHex(serverChallenge)) {
            throw new IOException("Malformed authentication challenge");
        }

        String clientChallenge = randomHex();
        writer.send(new Message("AUTH", GSON.toJson(new Auth(clientChallenge,
                HexFormat.of().formatHex(proof(token, "client", serverChallenge, clientChallenge))))), null);

        ReceivedMessage reply = reader.read();
        if (reply == null) {
            throw new IOException("Peer closed the connection during authentication");
        }
        if (!"AUTH_OK".equals(reply.getHeader().getType())) {
            throw new IOException("Authentication rejected by peer: " + reply.getHeader().getData()
                    + " (is the cluster token the same?)");
        }
        AuthOk ok;
        try {
            ok = GSON.fromJson(reply.getHeader().getData(), AuthOk.class);
        } catch (RuntimeException e) {
            ok = null;
        }
        if (ok == null || ok.proof() == null || !validHex(ok.proof())
                || !MessageDigest.isEqual(HexFormat.of().parseHex(ok.proof()),
                proof(token, "server", serverChallenge, clientChallenge))) {
            throw new IOException("Peer failed to prove it holds the cluster token");
        }
        writer.enableMac(sessionKey(token, "c2s", serverChallenge, clientChallenge));
        reader.enableMac(sessionKey(token, "s2c", serverChallenge, clientChallenge));
    }

    private static void log(Socket socket, String reason) {
        System.out.println("Handshake with " + socket.getRemoteSocketAddress() + " failed: " + reason);
    }

    /** A per-connection, per-direction key: only the two peers that just authenticated can compute it. */
    private static byte[] sessionKey(ClusterToken token, String direction, String serverChallenge, String clientChallenge) {
        return token.mac(("dfs-session-v1|" + direction + "|" + serverChallenge + "|" + clientChallenge)
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] proof(ClusterToken token, String role, String serverChallenge, String clientChallenge) {
        return token.mac(("dfs-auth-v1|" + role + "|" + serverChallenge + "|" + clientChallenge)
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static String randomHex() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private static boolean validHex(String s) {
        return s.length() == 64 && s.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
    }
}
