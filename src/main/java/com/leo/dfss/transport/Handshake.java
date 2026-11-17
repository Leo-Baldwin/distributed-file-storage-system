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

        int previousTimeout = socket.getSoTimeout();
        socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS); // an idle, unauthenticated peer can't hold a thread forever
        try {
            ReceivedMessage msg = reader.read();
            if (msg == null) {
                return false;
            }
            if (!"AUTH".equals(msg.getHeader().getType())) {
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
                writer.send(new Message("ERROR", "Authentication failed"), null);
                return false;
            }
            writer.send(new Message("AUTH_OK", GSON.toJson(new AuthOk(
                    HexFormat.of().formatHex(proof(token, "server", serverChallenge, auth.clientChallenge()))))), null);
            return true;
        } finally {
            socket.setSoTimeout(previousTimeout);
        }
    }

    /**
     * Client side. Reads WELCOME and authenticates if the server asks.
     *
     * @throws IOException if authentication fails in either direction, or the server requires a
     *                     token the client doesn't have (or vice versa)
     */
    public static void client(TcpMessageReader reader, TcpMessageWriter writer, ClusterToken token) throws IOException {
        ReceivedMessage msg = reader.read();
        if (msg == null || !"WELCOME".equals(msg.getHeader().getType())) {
            throw new IOException("Peer did not send WELCOME");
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
