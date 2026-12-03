package com.leo.dfss.integration;

import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.coordinator.FileMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Three coordinators kept in step by the replicated log: every catalog holds every file, and the
 * cluster keeps working when the leader is lost.
 */
class MultiCoordinatorTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    private Path randomFile(String name, int size, long seed) throws IOException {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return Files.write(tempDir.resolve(name), b);
    }

    private ClientConfig client() {
        return cluster.client().withChunkSize(32 * 1024);
    }

    private String upload(Path file) throws IOException {
        return new UploadOrchestratorClient(client()).uploadFile(file);
    }

    private byte[] download(String fileId, String outName) throws IOException {
        return Files.readAllBytes(new DownloadOrchestratorClient(client()).downloadFile(fileId, tempDir.resolve(outName)));
    }

    /** Downloads, retrying while a new leader relearns where chunks are. */
    private byte[] downloadEventually(String fileId) throws Exception {
        byte[][] out = new byte[1][];
        TestCluster.awaitTrue(() -> {
            try {
                out[0] = download(fileId, "out-" + System.nanoTime());
                return true;
            } catch (IOException e) {
                return false;
            }
        }, () -> "file " + fileId + " never became downloadable");
        return out[0];
    }

    private void awaitInEveryCatalog(String fileId) throws InterruptedException {
        TestCluster.awaitTrue(() -> cluster.coordinators.stream().allMatch(c -> c == null
                        || c.getFile(fileId).map(f -> f.status() == FileMetadata.Status.COMPLETE).orElse(false)),
                () -> "file " + fileId + " missing from some coordinator's catalog");
    }

    @Test
    void aFileCommittedThroughTheLeader_isInEveryCoordinatorsCatalog() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        long leaders = cluster.coordinators.stream().filter(CoordinatorServer::isLeader).count();
        assertEquals(1, leaders, "exactly one leader");

        Path input = randomFile("a.bin", 200_000, 1);
        String id = upload(input);
        awaitInEveryCatalog(id);
        for (CoordinatorServer c : cluster.coordinators) {
            assertEquals(cluster.leader().getFileChunks(id), c.getFileChunks(id));
        }
        assertArrayEquals(Files.readAllBytes(input), download(id, "a"));
    }

    @Test
    void aClientPointedAtAFollower_isSentToTheLeader() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        CoordinatorServer leader = cluster.leader();
        int follower = cluster.coordinators.indexOf(cluster.coordinators.stream()
                .filter(c -> c != leader).findFirst().orElseThrow());
        // List the follower first: it must answer "not me, try the leader"
        List<com.leo.dfss.config.HostPort> order = new java.util.ArrayList<>(cluster.coordinatorAddresses);
        order.remove(follower);
        order.add(0, cluster.coordinatorAddresses.get(follower));
        ClientConfig viaFollower = client().withCoordinators(order);

        Path input = randomFile("f.bin", 100_000, 2);
        String id = new UploadOrchestratorClient(viaFollower).uploadFile(input);
        assertArrayEquals(Files.readAllBytes(input),
                Files.readAllBytes(new DownloadOrchestratorClient(viaFollower).downloadFile(id, tempDir.resolve("f"))));
    }

    @Test
    void aFollower_refusesClientAndNodeRequests_namingTheLeader() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 1);
        CoordinatorServer leader = cluster.leader();
        int f = cluster.coordinators.indexOf(cluster.coordinators.stream().filter(c -> c != leader).findFirst().orElseThrow());
        com.leo.dfss.config.HostPort follower = cluster.coordinatorAddresses.get(f);
        String leaderAddress = cluster.coordinatorAddresses.get(cluster.indexOf(leader)).toString();
        TestCluster.awaitTrue(() -> leaderAddress.equals(cluster.coordinators.get(f).leaderHint()),
                () -> "the follower never learned who leads");
        try (java.net.Socket s = new java.net.Socket(follower.host(), follower.port())) {
            var reader = new com.leo.dfss.transport.TcpMessageReader(s.getInputStream());
            var writer = new com.leo.dfss.transport.TcpMessageWriter(s.getOutputStream());
            com.leo.dfss.transport.Handshake.client(s, reader, writer, cluster.token);
            for (String type : List.of("FILES_GET_REQUEST", "FILES_INIT_REQUEST", "NODE_REGISTER", "STATUS_REQUEST")) {
                writer.send(new com.leo.dfss.protocol.Message(type, "{}"), null);
                var reply = reader.read().getHeader();
                assertEquals("NOT_LEADER", reply.getType(), type + " must not be served by a follower");
                assertEquals(leaderAddress, reply.getData());
            }
        }
    }

    @Test
    void aMachineWithOnlyTheClusterToken_cantSendCoordinatorMessages() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 1);
        CoordinatorServer leader = cluster.leader();
        com.leo.dfss.config.HostPort addr = cluster.coordinatorAddresses.get(cluster.indexOf(leader));
        String someMember = cluster.coordinatorAddresses.get((cluster.indexOf(leader) + 1) % 3).toString();
        try (java.net.Socket s = new java.net.Socket(addr.host(), addr.port())) {
            var reader = new com.leo.dfss.transport.TcpMessageReader(s.getInputStream());
            var writer = new com.leo.dfss.transport.TcpMessageWriter(s.getOutputStream());
            com.leo.dfss.transport.Handshake.client(s, reader, writer, cluster.token); // a node or client: token only
            // A forged message claiming to be a coordinator, from a far-future term
            com.leo.dfss.raft.RaftMessage forged = new com.leo.dfss.raft.RaftMessage.AppendRequest(1_000_000, someMember,
                    addr.toString(), 0, 0, List.of(), 0);
            writer.send(new com.leo.dfss.protocol.Message("RAFT", ""), com.leo.dfss.raft.RaftCodec.encode(forged));
            s.setSoTimeout(5_000);
            assertNull(reader.read(), "the connection is closed");
        }
        Thread.sleep(500);
        assertTrue(leader.isLeader(), "the forged message had no effect");
    }

    @Test
    void whenTheLeaderIsLost_anotherTakesOver_andTheClusterCarriesOn() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        Path before = randomFile("before.bin", 200_000, 3);
        String beforeId = upload(before);
        awaitInEveryCatalog(beforeId);

        CoordinatorServer old = cluster.leader();
        cluster.stopMember(cluster.indexOf(old));

        CoordinatorServer next = cluster.leader();
        assertNotSame(old, next);
        cluster.awaitActiveNodes(3); // nodes found the new leader and re-registered
        assertArrayEquals(Files.readAllBytes(before), downloadEventually(beforeId));

        Path after = randomFile("after.bin", 150_000, 4);
        String afterId = upload(after);
        assertArrayEquals(Files.readAllBytes(after), download(afterId, "after"));
    }

    @Test
    void anUploadStartedTheMomentACoordinatorTakesOver_waitsForTheNodes() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        cluster.restartCoordinator(); // no node has reconnected yet
        Path input = randomFile("eager.bin", 100_000, 8);
        String id = upload(input); // used to fail: "No active storage nodes available"
        assertEquals(3, cluster.coordinator.getFile(id).orElseThrow().copies());
        for (String hash : cluster.coordinator.getFileChunks(id)) {
            assertEquals(3, cluster.coordinator.getChunkLocations().nodesFor(hash).size(),
                    "placed on all three hosts, not on whichever reconnected first");
        }
        assertArrayEquals(Files.readAllBytes(input), download(id, "eager"));
    }

    @Test
    void aCoordinatorThatWasDown_catchesUpOnReturn() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        CoordinatorServer leader = cluster.leader();
        int follower = cluster.coordinators.indexOf(cluster.coordinators.stream()
                .filter(c -> c != leader).findFirst().orElseThrow());
        cluster.stopMember(follower);

        String id = upload(randomFile("while-down.bin", 100_000, 5)); // 2 of 3 is still a majority
        cluster.restartMember(follower);
        awaitInEveryCatalog(id);
    }

    @Test
    void aCoordinatorThatLostItsData_isRebuiltFromTheOthers() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        String a = upload(randomFile("a.bin", 100_000, 6));
        String b = upload(randomFile("b.bin", 100_000, 7));
        CoordinatorServer leader = cluster.leader();
        int follower = cluster.coordinators.indexOf(cluster.coordinators.stream()
                .filter(c -> c != leader).findFirst().orElseThrow());

        cluster.replaceMemberAfterLosingItsData(follower);
        awaitInEveryCatalog(a);
        awaitInEveryCatalog(b);
        assertEquals(leader.getFileChunks(a), cluster.coordinators.get(follower).getFileChunks(a));
    }

    @Test
    void withoutAMajority_noCoordinatorLeads() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 1);
        CoordinatorServer leader = cluster.leader();
        int survivor = cluster.indexOf(leader);
        for (int i = 0; i < 3; i++) {
            if (i != survivor) cluster.stopMember(i);
        }
        // Check quorum: a leader cut off from the majority steps down rather than carry on alone
        TestCluster.awaitTrue(() -> !leader.isLeader(), () -> "a lone coordinator kept leading");
        assertEquals(0, leader.countActiveNodes(), "its live view of the nodes is dropped, not left to go stale");
        assertEquals(1, leader.getNodes().size(), "the node is still remembered, as DOWN until it registers");
        Thread.sleep(2_000);
        assertFalse(leader.isLeader(), "one of three can never be elected");
    }
}
