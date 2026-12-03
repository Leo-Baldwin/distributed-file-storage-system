package com.leo.dfss.integration;

import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.transport.VerifiedListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** What someone recording the network between a client and the coordinator can read. */
class TrafficEncryptionTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    /** Relays connections to {@code targetPort}, recording every byte in both directions. */
    private static ByteArrayOutputStream tap(VerifiedListener listener, int targetPort) {
        ByteArrayOutputStream recorded = new ByteArrayOutputStream();
        Thread acceptor = new Thread(() -> {
            while (true) {
                try {
                    Socket in = listener.accept();
                    Socket out = new Socket("127.0.0.1", targetPort);
                    pump(in.getInputStream(), out.getOutputStream(), recorded);
                    pump(out.getInputStream(), in.getOutputStream(), recorded);
                } catch (Exception e) {
                    return;
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return recorded;
    }

    private static void pump(InputStream from, OutputStream to, ByteArrayOutputStream recorded) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                for (int n; (n = from.read(buf)) > 0; ) {
                    synchronized (recorded) {
                        recorded.write(buf, 0, n);
                    }
                    to.write(buf, 0, n);
                }
            } catch (Exception ignored) {
            } finally {
                try {
                    to.close();
                } catch (Exception ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @Test
    void chunkTrafficToANode_isUnreadableToo() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        try (VerifiedListener relay = VerifiedListener.open(0)) {
            ByteArrayOutputStream recorded = tap(relay, cluster.nodes.get(0).getPort());
            // Unencrypted content on purpose, so only the connection's encryption can hide it
            byte[] chunk = "VISIBLE-ONLY-IF-THE-CONNECTION-IS-UNENCRYPTED ".repeat(50).getBytes(StandardCharsets.US_ASCII);
            String hash = com.leo.dfss.common.ChunkHashes.sha256Hex(chunk);
            try (com.leo.dfss.client.NodeSession s = com.leo.dfss.client.NodeSession.open("127.0.0.1",
                    relay.socket().getLocalPort(), cluster.token)) {
                s.uploadChunk(hash, chunk);
                assertArrayEquals(chunk, s.downloadChunk(hash));
            }
            String wire;
            synchronized (recorded) {
                wire = recorded.toString(StandardCharsets.ISO_8859_1);
            }
            assertTrue(wire.contains("WELCOME"), "the tap really saw the conversation");
            for (String secret : new String[]{"VISIBLE-ONLY", hash, "CHUNK_UPLOAD", "CHUNK_DOWNLOAD"}) {
                assertFalse(wire.contains(secret), "'" + secret + "' was readable on the network");
            }
        }
    }

    @Test
    void afterTheHandshake_nothingIsReadableOnTheNetwork() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        try (VerifiedListener relay = VerifiedListener.open(0)) {
            ByteArrayOutputStream recorded = tap(relay, cluster.coordinator.getPort());
            ClientConfig viaTap = ClientConfig.local(relay.socket().getLocalPort()).withClusterToken(cluster.token);
            Path file = Files.write(tempDir.resolve("tax-return-2026.pdf"), new byte[20_000]);
            String id = new UploadOrchestratorClient(viaTap).uploadFile(file);
            assertNotNull(id);

            String wire;
            synchronized (recorded) {
                wire = recorded.toString(StandardCharsets.ISO_8859_1);
            }
            assertTrue(wire.contains("WELCOME"), "the tap really saw the conversation (the greeting is in the clear)");
            for (String secret : new String[]{"FILES_INIT_REQUEST", "FILES_INIT_RESPONSE", "FILES_COMMIT", "LEADER_CHECK",
                    id, "uploadTargets", "chunkSizeBytes"}) {
                assertFalse(wire.contains(secret), "'" + secret + "' was readable on the network");
            }
        }
    }
}
