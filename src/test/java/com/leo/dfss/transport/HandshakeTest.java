package com.leo.dfss.transport;

import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.protocol.Message;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class HandshakeTest {

    /** Runs the server side on a real socket; returns its verdict. */
    private static CompletableFuture<Boolean> serve(ServerSocket listener, ClusterToken token) {
        return CompletableFuture.supplyAsync(() -> {
            try (Socket s = listener.accept()) {
                return Handshake.server(s, new TcpMessageReader(s.getInputStream()),
                        new TcpMessageWriter(s.getOutputStream()), token, "hello");
            } catch (IOException e) {
                return false;
            }
        });
    }

    private static void connectAsClient(ServerSocket listener, ClusterToken token) throws IOException {
        try (Socket s = new Socket("localhost", listener.getLocalPort())) {
            Handshake.client(new TcpMessageReader(s.getInputStream()), new TcpMessageWriter(s.getOutputStream()), token);
        }
    }

    @Test
    void sameToken_bothSidesAccept() throws Exception {
        ClusterToken token = ClusterToken.generate();
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Boolean> server = serve(listener, token);
            connectAsClient(listener, token);
            assertTrue(server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void wrongToken_isRejectedByTheServer() throws Exception {
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Boolean> server = serve(listener, ClusterToken.generate());
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, ClusterToken.generate()));
            assertTrue(e.getMessage().contains("rejected"), e.getMessage());
            assertFalse(server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void anImpostorServer_cannotFoolTheClient() throws Exception {
        // A fake server that sends a challenge but can't produce the right proof
        ClusterToken real = ClusterToken.generate();
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Void> impostor = CompletableFuture.runAsync(() -> {
                try (Socket s = listener.accept()) {
                    TcpMessageReader r = new TcpMessageReader(s.getInputStream());
                    TcpMessageWriter w = new TcpMessageWriter(s.getOutputStream());
                    w.send(new Message("WELCOME", "{\"challenge\":\"" + "ab".repeat(32) + "\",\"ephemeral\":\""
                            + KeyExchange.encode(KeyExchange.generate().getPublic()) + "\"}"), null);
                    r.read(); // the client's AUTH
                    w.send(new Message("AUTH_OK", "{\"proof\":\"" + "00".repeat(32) + "\"}"), null);
                    r.read();
                } catch (IOException ignored) {
                }
            });
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, real));
            assertTrue(e.getMessage().contains("prove"), e.getMessage());
            impostor.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aClientExpectingAuthentication_refusesAnOpenServer() throws Exception {
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            serve(listener, null);
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, ClusterToken.generate()));
            assertTrue(e.getMessage().contains("does not authenticate"), e.getMessage());
        }
    }

    @Test
    void aClientWithoutAToken_isToldOneIsNeeded() throws Exception {
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            serve(listener, ClusterToken.generate());
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, null));
            assertTrue(e.getMessage().contains("requires a cluster token"), e.getMessage());
        }
    }

    @Test
    void skippingAuthentication_getsAnErrorAndNothingElse() throws Exception {
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Boolean> server = serve(listener, ClusterToken.generate());
            try (Socket s = new Socket("localhost", listener.getLocalPort())) {
                TcpMessageReader r = new TcpMessageReader(s.getInputStream());
                TcpMessageWriter w = new TcpMessageWriter(s.getOutputStream());
                r.read(); // WELCOME
                w.send(new Message("CHUNK_DOWNLOAD", "{\"hash\":\"" + "a".repeat(64) + "\"}"), null);
                ReceivedMessage reply = r.read();
                assertEquals("ERROR", reply.getHeader().getType());
                assertNull(reply.getBody());
            }
            assertFalse(server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void anImpostorEchoingTheClientsOwnProof_isRejected() throws Exception {
        // Without distinct "client"/"server" labels, a server could just reflect the client's proof
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Void> impostor = CompletableFuture.runAsync(() -> {
                try (Socket s = listener.accept()) {
                    TcpMessageReader r = new TcpMessageReader(s.getInputStream());
                    TcpMessageWriter w = new TcpMessageWriter(s.getOutputStream());
                    w.send(new Message("WELCOME", "{\"challenge\":\"" + "cd".repeat(32) + "\",\"ephemeral\":\""
                            + KeyExchange.encode(KeyExchange.generate().getPublic()) + "\"}"), null);
                    String auth = r.read().getHeader().getData();
                    String clientProof = new com.google.gson.Gson().fromJson(auth, com.google.gson.JsonObject.class)
                            .get("proof").getAsString();
                    w.send(new Message("AUTH_OK", "{\"proof\":\"" + clientProof + "\"}"), null);
                    r.read();
                } catch (IOException ignored) {
                }
            });
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, ClusterToken.generate()));
            assertTrue(e.getMessage().contains("prove"), e.getMessage());
            impostor.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void beforeAuthenticating_aPeerCannotMakeTheServerAllocateLargeBuffers() throws Exception {
        try (ServerSocket listener = VerifiedListener.open(0).socket()) { // immune to other programs on the port
            CompletableFuture<Boolean> server = serve(listener, ClusterToken.generate());
            try (Socket s = new Socket("localhost", listener.getLocalPort())) {
                TcpMessageReader r = new TcpMessageReader(s.getInputStream());
                java.io.DataOutputStream out = new java.io.DataOutputStream(s.getOutputStream());
                r.read(); // WELCOME
                byte[] header = ("{\"type\":\"AUTH\",\"bodyLength\":" + TcpMessageReader.MAX_BODY_BYTES + "}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.writeInt(header.length);
                out.write(header);
                out.flush();
                assertFalse(server.get(5, TimeUnit.SECONDS), "rejected from the header alone, nothing allocated");
            }
        }
    }

    @Test
    void aPeerOfferingAnUnsafeKeyExchangeValue_isRejected() throws Exception {
        // An all-zero X25519 public key is a "low-order" point: it would force a predictable secret
        String zeroKey = java.util.Base64.getEncoder().encodeToString(java.util.HexFormat.of().parseHex(
                "302a300506032b656e032100" + "00".repeat(32)));
        try (ServerSocket listener = VerifiedListener.open(0).socket()) {
            CompletableFuture<Void> impostor = CompletableFuture.runAsync(() -> {
                try (Socket s = listener.accept()) {
                    TcpMessageWriter w = new TcpMessageWriter(s.getOutputStream());
                    w.send(new Message("WELCOME", "{\"challenge\":\"" + "ef".repeat(32) + "\",\"ephemeral\":\"" + zeroKey + "\"}"), null);
                    s.getInputStream().read();
                } catch (IOException ignored) {
                }
            });
            IOException e = assertThrows(IOException.class, () -> connectAsClient(listener, ClusterToken.generate()));
            assertTrue(e.getMessage().contains("Unsafe") || e.getMessage().contains("Key exchange"), e.getMessage());
            impostor.get(5, TimeUnit.SECONDS);
        }
    }
}
