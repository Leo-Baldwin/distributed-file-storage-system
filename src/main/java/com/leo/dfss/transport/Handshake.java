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
 *   server → WELCOME     {serverChallenge, serverEphemeral}
 *   client → AUTH        {clientChallenge, clientEphemeral, proof = HMAC(token, "client" | transcript)}
 *   server → AUTH_OK     {proof = HMAC(token, "server" | transcript)}     or ERROR + close
 *   transcript = sc | cc | serverEphemeral | clientEphemeral
 * </pre>
 *
 * Both challenges are fresh random values, so a recorded exchange can't be replayed, and the
 * client checks the server's proof, so an impostor server is rejected too. With no token
 * configured on either side, WELCOME carries no challenge and the handshake is skipped (only for
 * explicitly insecure setups and old tests).
 *
 * <b>Encrypted sessions with forward secrecy.</b> The ephemerals are one-time X25519 public keys
 * (built into Java). Each side combines its private half with the other's public half into a
 * shared secret that is never sent and is forgotten when the connection closes. One key per
 * direction is derived from that secret and the token (HKDF), and every later message is
 * encrypted and authenticated with it (AES-256-GCM, {@link TcpMessageReader#enableEncryption}).
 * The proofs cover both ephemerals, so nobody can substitute their own. Someone on the network can
 * therefore read nothing and can't inject, alter, replay or reorder anything. And because the
 * secret depends on keys that no longer exist, even a cluster token stolen later can't decrypt
 * traffic recorded today.
 *
 * <b>Before authentication</b> a peer may send one small message (no body), must finish within
 * one overall deadline, and only a limited number may be pending at once, so tokenless peers
 * can't exhaust memory or threads.
 *
 * Without a token (only with --insecure-no-auth) there is no handshake and no encryption.
 */
public final class Handshake {

    /** WELCOME payload. A null challenge means the server doesn't require authentication. */
    public record Welcome(String text, String challenge, String ephemeral) {
    }

    private record Auth(String clientChallenge, String ephemeral, String proof) {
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

    static final int MAX_PENDING_PER_HOST = 8;
    // Unauthenticated connections currently in the handshake, per address and across this process
    private static final PreAuthSlots PENDING = new PreAuthSlots(MAX_PENDING_PER_HOST, MAX_PENDING_HANDSHAKES);
    /** The greeting's text: fixed, so it reveals nothing (it is sent before encryption starts). */
    private static final String GREETING = "dfs";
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
        java.security.KeyPair ephemeral = token == null ? null : KeyExchange.generate();
        String serverEphemeral = ephemeral == null ? null : KeyExchange.encode(ephemeral.getPublic());
        writer.send(new Message("WELCOME", GSON.toJson(new Welcome(GREETING, serverChallenge, serverEphemeral))), null);
        if (token == null) {
            return true;
        }

        java.net.InetAddress from = socket.getInetAddress();
        if (!PENDING.tryAcquire(from)) {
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
            if (auth == null || auth.clientChallenge() == null || auth.proof() == null || auth.ephemeral() == null
                    || !validHex(auth.clientChallenge()) || !validHex(auth.proof())) {
                log(socket, "malformed AUTH");
                writer.send(new Message("ERROR", "Authentication failed"), null);
                return false;
            }
            String transcript = transcript(serverChallenge, auth.clientChallenge(), serverEphemeral, auth.ephemeral());
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(auth.proof()), proof(token, "client", transcript))) {
                log(socket, "wrong proof (different cluster token?)");
                writer.send(new Message("ERROR", "Authentication failed"), null);
                return false;
            }
            byte[] shared;
            try {
                shared = KeyExchange.sharedSecret(ephemeral.getPrivate(), KeyExchange.decode(auth.ephemeral()));
            } catch (IOException e) {
                log(socket, e.getMessage());
                writer.send(new Message("ERROR", "Authentication failed"), null);
                return false;
            }
            writer.send(new Message("AUTH_OK", GSON.toJson(new AuthOk(
                    HexFormat.of().formatHex(proof(token, "server", transcript))))), null);
            // Everything after this point is encrypted and authenticated, message by message
            reader.enableEncryption(sessionKey(token, shared, transcript, "c2s"));
            writer.enableEncryption(sessionKey(token, shared, transcript, "s2c"));
            reader.setSessionBinding(binding(transcript));
            return true;
        } finally {
            deadline.cancel(false);
            PENDING.release(from);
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
        // Until the server has proved itself, accept only small messages (it could be anyone)
        ReceivedMessage msg = reader.read(MAX_PREAUTH_HEADER_BYTES, 0);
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
            welcome = new Welcome(msg.getHeader().getData(), null, null); // a plain-text WELCOME: no auth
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
        if (!validHex(serverChallenge) || welcome.ephemeral() == null) {
            throw new IOException("Malformed authentication challenge");
        }
        java.security.KeyPair ephemeral = KeyExchange.generate();
        String clientEphemeral = KeyExchange.encode(ephemeral.getPublic());
        byte[] shared = KeyExchange.sharedSecret(ephemeral.getPrivate(), KeyExchange.decode(welcome.ephemeral()));

        String clientChallenge = randomHex();
        String transcript = transcript(serverChallenge, clientChallenge, welcome.ephemeral(), clientEphemeral);
        writer.send(new Message("AUTH", GSON.toJson(new Auth(clientChallenge, clientEphemeral,
                HexFormat.of().formatHex(proof(token, "client", transcript))))), null);

        ReceivedMessage reply = reader.read(MAX_PREAUTH_HEADER_BYTES, 0);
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
                || !MessageDigest.isEqual(HexFormat.of().parseHex(ok.proof()), proof(token, "server", transcript))) {
            throw new IOException("Peer failed to prove it holds the cluster token");
        }
        writer.enableEncryption(sessionKey(token, shared, transcript, "c2s"));
        reader.enableEncryption(sessionKey(token, shared, transcript, "s2c"));
        reader.setSessionBinding(binding(transcript));
    }

    private static void log(Socket socket, String reason) {
        System.out.println("Handshake with " + socket.getRemoteSocketAddress() + " failed: " + reason);
    }

    private static byte[] binding(String transcript) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256")
                    .digest(("dfs-binding-v1|" + transcript).getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Everything both proofs and the session keys are bound to. */
    private static String transcript(String serverChallenge, String clientChallenge, String serverEphemeral,
                                     String clientEphemeral) {
        return serverChallenge + "|" + clientChallenge + "|" + serverEphemeral + "|" + clientEphemeral;
    }

    /**
     * A per-connection, per-direction key from the one-time shared secret (secrecy, even if the
     * token leaks later) and the token (only cluster members, who authenticated this transcript).
     */
    private static byte[] sessionKey(ClusterToken token, byte[] shared, String transcript, String direction) {
        byte[] salt = token.mac(("dfs-session-v2|" + transcript).getBytes(StandardCharsets.US_ASCII));
        return com.leo.dfss.crypto.Hkdf.derive(shared, salt, ("dfs-session-v2|" + direction).getBytes(StandardCharsets.US_ASCII), 32);
    }

    private static byte[] proof(ClusterToken token, String role, String transcript) {
        return token.mac(("dfs-auth-v2|" + role + "|" + transcript).getBytes(StandardCharsets.US_ASCII));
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
