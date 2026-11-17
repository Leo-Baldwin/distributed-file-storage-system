package com.leo.dfss.integration;

import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.node.NodeServer;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Phase 4: only machines holding the cluster token can take part. */
class AuthenticationTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    @Test
    void clientsWithoutTheRightToken_cannotUseTheCluster() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        Path file = Files.writeString(tempDir.resolve("f.txt"), "data");

        RuntimeException none = assertThrows(RuntimeException.class,
                () -> new UploadOrchestratorClient(cluster.client().withClusterToken(null)).uploadFile(file));
        assertTrue(none.getMessage().contains("requires a cluster token"), none.getMessage());

        RuntimeException wrong = assertThrows(RuntimeException.class,
                () -> new UploadOrchestratorClient(cluster.client().withClusterToken(ClusterToken.generate())).uploadFile(file));
        assertTrue(wrong.getMessage().contains("rejected"), wrong.getMessage());

        assertNotNull(new UploadOrchestratorClient(cluster.client()).uploadFile(file), "the right token works");
    }

    @Test
    void aNodeWithTheWrongToken_cannotJoin() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        NodeConfig intruderConfig = NodeConfig.local(0, tempDir.resolve("intruder"), cluster.coordinator.getPort())
                .withClusterToken(ClusterToken.generate());
        NodeServer intruder = new NodeServer(intruderConfig);
        Thread t = new Thread(intruder::start);
        t.setDaemon(true);
        t.start();
        intruder.awaitReady(5, TimeUnit.SECONDS);
        try {
            Thread.sleep(1_000); // several registration attempts
            assertFalse(cluster.coordinator.getNodes().containsKey(intruder.getNodeId()));
            assertFalse(intruder.isRegistered());
        } finally {
            intruder.shutdown();
        }
    }

    @Test
    void aNode_servesNoDataToAnUnauthenticatedConnection() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        Path file = Files.writeString(tempDir.resolve("f.txt"), "private bytes");
        new UploadOrchestratorClient(cluster.client()).uploadFile(file);
        String someHash = cluster.coordinator.getChunkLocations()
                .hashesOf(cluster.nodes.get(0).getNodeId()).iterator().next();

        try (Socket s = new Socket("localhost", cluster.nodes.get(0).getPort())) {
            TcpMessageReader r = new TcpMessageReader(s.getInputStream());
            TcpMessageWriter w = new TcpMessageWriter(s.getOutputStream());
            r.read(); // WELCOME with a challenge we can't answer
            w.send(new Message("CHUNK_DOWNLOAD", "{\"hash\":\"" + someHash + "\"}"), null);
            ReceivedMessage reply = r.read();
            assertEquals("ERROR", reply.getHeader().getType());
            assertNull(reply.getBody(), "no chunk data");
            assertNull(r.read(), "and the connection is closed");
        }
    }
}
