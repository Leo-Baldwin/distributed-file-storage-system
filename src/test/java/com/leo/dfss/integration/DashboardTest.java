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

    private String base() {
        return "http://127.0.0.1:" + dashboard.port() + "/";
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create(base() + path)).header("Cookie", dashboard.cookie());
    }

    private JsonObject state() throws Exception {
        HttpResponse<String> r = http.send(get("api/state").build(), HttpResponse.BodyHandlers.ofString());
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

    /** Empty fields are left out of the JSON altogether. */
    private static boolean absent(JsonObject o, String field) {
        return !o.has(field) || o.get(field).isJsonNull();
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
        JsonObject s = awaitState(x -> !absent(x, "leader") && !absent(x, "status")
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
        s = awaitState(x -> !absent(x, "leader") && !x.get("leader").getAsString().equals(oldAddress)
                && hasEvent(x, "stopped answering") && absent(x, "problem"), "the new leader shown, settled");
        assertTrue(hasEvent(s, "is now the leader"), s.toString());
        // While the new leader's nodes reconnected, nothing was really down or missing: no false alarms
        assertFalse(hasEvent(s, "is down"), s.toString());
        assertFalse(hasEvent(s, "no reachable copy"), s.toString());
        assertFalse(hasEvent(s, "is answering again"), "coordinators that were just starting are 'up', not 'again'");
        for (JsonElement n : s.getAsJsonObject("status").getAsJsonArray("nodes")) {
            assertEquals("UP", n.getAsJsonObject().get("state").getAsString());
        }
        assertEquals(0, s.getAsJsonObject("status").get("unavailable").getAsInt());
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
        awaitState(x -> !absent(x, "status") && x.getAsJsonObject("status").getAsJsonArray("nodes").size() == 3,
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
    void aHungCoordinator_doesntHoldUpTheReadings() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        // Accepts connections (the kernel does that) but never says a word, like a frozen machine
        try (com.leo.dfss.transport.VerifiedListener hung = com.leo.dfss.transport.VerifiedListener.open(0)) {
            var coordinators = java.util.List.of(new com.leo.dfss.config.HostPort("127.0.0.1", cluster.coordinator.getPort()),
                    new com.leo.dfss.config.HostPort("127.0.0.1", hung.socket().getLocalPort()));
            dashboard = Dashboard.start(cluster.client().withCoordinators(coordinators), 0, 250);
            JsonObject first = awaitState(x -> !absent(x, "leader")
                    && x.getAsJsonArray("coordinators").get(1).getAsJsonObject().get("role").getAsString().equals("unreachable"),
                    "a reading with the hung coordinator");
            long t1 = first.get("updatedEpochMs").getAsLong();
            JsonObject next = awaitState(x -> x.get("updatedEpochMs").getAsLong() > t1, "the next reading");
            long gap = next.get("updatedEpochMs").getAsLong() - t1;
            assertTrue(gap < 6_000, "readings " + gap + " ms apart: the hung coordinator held them up");
            assertFalse(absent(next, "leader"));
        }
    }

    @Test
    void servesThePage_onlyWithThisRunsKey_onlyToThisMachineByItsOwnName_andIsReadOnly() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        dashboard = Dashboard.start(cluster.client(), 0, 1_000);

        // Without the key: refused, even from this machine
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base() + "api/state")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base() + "?key=" + "0".repeat(32))).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(base() + "api/state"))
                .header("Cookie", "dfs_dashboard_" + dashboard.port() + "=" + "0".repeat(32)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        // The printed address sets the cookie and drops the key from the address bar
        HttpResponse<Void> first = http.send(HttpRequest.newBuilder(URI.create(dashboard.url())).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(303, first.statusCode());
        String setCookie = first.headers().firstValue("Set-Cookie").orElse("");
        assertTrue(setCookie.startsWith(dashboard.cookie() + ";") && setCookie.contains("HttpOnly")
                && setCookie.contains("SameSite=Strict"), setCookie);
        assertEquals("/", first.headers().firstValue("Location").orElse(""));

        HttpResponse<String> page = http.send(get("").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("dfs cluster"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
        for (String f : new String[]{"app.js", "style.css"}) {
            assertEquals(200, http.send(get(f).build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals(404, http.send(get("secret.txt").build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(405, http.send(get("api/state").POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        HttpResponse<String> head = http.send(get("api/state").method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, head.statusCode());
        assertEquals("", head.body());

        // A browser sent here by a rebound name (evil.example -> 127.0.0.1) says so in its Host header
        assertTrue(rawRequest("HTTP/1.1", "Host: evil.example:" + dashboard.port()).startsWith("HTTP/1.1 403"));
        assertTrue(rawRequest("HTTP/1.0", null).startsWith("HTTP/1.1 403"), "no Host header at all");
        assertTrue(rawRequest("HTTP/1.1", "Host: LOCALHOST:" + dashboard.port()).startsWith("HTTP/1.1 200"));
        assertTrue(rawRequest("HTTP/1.1", "Host: [::1]:" + dashboard.port()).startsWith("HTTP/1.1 200"));

        // Not reachable from other machines: it listens on the loopback address only, not on all addresses
        assertTrue(dashboard.listeningOn().getAddress().isLoopbackAddress(), dashboard.listeningOn().toString());
    }

    private String rawRequest(String version, String hostHeader) throws IOException {
        try (Socket s = new Socket("127.0.0.1", dashboard.port())) {
            s.getOutputStream().write(("GET /api/state " + version + "\r\n" + (hostHeader == null ? "" : hostHeader + "\r\n")
                    + "Cookie: " + dashboard.cookie() + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
