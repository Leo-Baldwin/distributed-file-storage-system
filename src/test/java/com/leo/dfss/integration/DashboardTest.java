package com.leo.dfss.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.dashboard.Dashboard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class DashboardTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private Dashboard dashboard;
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void tearDown() {
        if (dashboard != null) dashboard.close();
        if (cluster != null) cluster.close();
    }

    private JsonObject state() throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "api/state")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private JsonObject awaitState(java.util.function.Predicate<JsonObject> condition, String what) throws Exception {
        JsonObject[] last = new JsonObject[1];
        TestCluster.awaitTrue(() -> {
            try {
                last[0] = state();
                return condition.test(last[0]);
            } catch (Exception e) {
                return false;
            }
        }, () -> what + "; last reading: " + last[0]);
        return last[0];
    }

    private static boolean hasEvent(JsonObject s, String text) {
        for (JsonElement e : s.getAsJsonArray("events")) {
            if (e.getAsJsonObject().get("text").getAsString().contains(text)) return true;
        }
        return false;
    }

    @Test
    void showsCoordinatorsNodesAndHealth_andFollowsANewLeaderWhenTheOldOneDies() throws Exception {
        cluster = TestCluster.startReplicated(tempDir.resolve("cluster"), 3, 3);
        byte[] data = new byte[100_000];
        new Random(1).nextBytes(data);
        Path file = Files.write(tempDir.resolve("a.bin"), data);
        new UploadOrchestratorClient(cluster.client().withChunkSize(32 * 1024)).uploadFile(file);
        CoordinatorServer old = cluster.leader();
        String oldAddress = cluster.coordinatorAddresses.get(cluster.indexOf(old)).toString();

        dashboard = Dashboard.start(cluster.client(), 0, 250);
        JsonObject s = awaitState(x -> !x.get("leader").isJsonNull() && !x.get("status").isJsonNull()
                && x.getAsJsonObject("status").get("chunks").getAsInt() > 0, "a full reading");
        assertEquals(oldAddress, s.get("leader").getAsString());
        JsonArray coordinators = s.getAsJsonArray("coordinators");
        assertEquals(3, coordinators.size());
        int leaders = 0, followers = 0;
        for (JsonElement c : coordinators) {
            String role = c.getAsJsonObject().get("role").getAsString();
            if (role.equals("leader")) leaders++;
            if (role.equals("follower")) followers++;
        }
        assertEquals(1, leaders);
        assertEquals(2, followers);
        JsonObject status = s.getAsJsonObject("status");
        assertEquals(3, status.getAsJsonArray("nodes").size());
        assertEquals(status.get("chunks").getAsInt(), status.get("healthy").getAsInt());
        assertEquals(0, s.getAsJsonObject("snapshots").get("count").getAsInt());

        cluster.stopMember(cluster.indexOf(old));
        s = awaitState(x -> !x.get("leader").isJsonNull() && !x.get("leader").getAsString().equals(oldAddress)
                && hasEvent(x, "stopped answering"), "the new leader shown");
        assertTrue(hasEvent(s, "is now the leader"), s.toString());
        for (JsonElement c : s.getAsJsonArray("coordinators")) {
            if (c.getAsJsonObject().get("address").getAsString().equals(oldAddress)) {
                assertEquals("unreachable", c.getAsJsonObject().get("role").getAsString());
            }
        }
    }

    @Test
    void aNodeGoingDown_isShownAndLogged() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 3);
        dashboard = Dashboard.start(cluster.client(), 0, 250);
        awaitState(x -> !x.get("status").isJsonNull() && x.getAsJsonObject("status").getAsJsonArray("nodes").size() == 3,
                "three nodes");
        cluster.nodes.get(0).shutdown();
        JsonObject s = awaitState(x -> hasEvent(x, "is down") || hasEvent(x, "considered lost"), "the node reported down");
        long notUp = 0;
        for (JsonElement n : s.getAsJsonObject("status").getAsJsonArray("nodes")) {
            if (!n.getAsJsonObject().get("state").getAsString().equals("UP")) notUp++;
        }
        assertEquals(1, notUp);
    }

    @Test
    void servesThePage_onlyToThisMachineByItsOwnName_andIsReadOnly() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        dashboard = Dashboard.start(cluster.client(), 0, 1_000);

        HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(dashboard.url())).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("dfs cluster"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
        for (String f : new String[]{"app.js", "style.css"}) {
            assertEquals(200, http.send(HttpRequest.newBuilder(URI.create(dashboard.url() + f)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals(404, http.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "../pom.xml")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(405, http.send(HttpRequest.newBuilder(URI.create(dashboard.url() + "api/state"))
                .POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.discarding()).statusCode());

        // A browser sent here by a rebound name (evil.example -> 127.0.0.1) says so in its Host header
        assertTrue(rawRequest("evil.example:" + dashboard.port()).startsWith("HTTP/1.1 403"));
        assertTrue(rawRequest("localhost:" + dashboard.port()).startsWith("HTTP/1.1 200"));

        // Not reachable from other machines: it listens on the loopback address only, not on all addresses
        assertTrue(dashboard.listeningOn().getAddress().isLoopbackAddress(), dashboard.listeningOn().toString());
    }

    private String rawRequest(String host) throws IOException {
        try (Socket s = new Socket("127.0.0.1", dashboard.port())) {
            s.getOutputStream().write(("GET /api/state HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
