package com.leo.dfss.integration;

import com.leo.dfss.config.HostPort;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.crypto.InviteFile;
import com.leo.dfss.deploy.Joiner;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Joining a new machine from an invite, with generated settings only. */
class JoinTest {

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private NodeServer joined;

    @AfterEach
    void stop() {
        if (joined != null) joined.shutdown();
        if (cluster != null) cluster.close();
    }

    private InviteFile.Invite invite(String... coordinators) {
        return new InviteFile.Invite(cluster.token, List.of(coordinators), System.currentTimeMillis() + 60_000);
    }

    /** Reads a dfs.env file the way the dfs command does. */
    @SuppressWarnings("unchecked")
    private static Map<String, String> settings(Path file) throws Exception {
        var load = Class.forName("com.leo.dfss.cli.ConfigFileDefaults").getDeclaredMethod("load", Path.class);
        load.setAccessible(true);
        return (Map<String, String>) load.invoke(null, file);
    }

    @Test
    void aNodeSetUpFromAnInvite_joinsTheCluster() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        String coordinator = "127.0.0.1:" + cluster.coordinator.getPort();
        Joiner.Result r = Joiner.join(invite(coordinator), new Joiner.Request(Joiner.Role.NODE, tempDir.resolve("etc"),
                tempDir.resolve("node-data"), 0, "the-new-box", null, "/usr/bin/java -jar /opt/dfs/dfs.jar"));

        assertEquals(java.util.Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(r.tokenFile()));
        assertTrue(Files.readString(r.serviceFile()).contains("EnvironmentFile=" + r.nodeSettingsFile()));
        assertFalse(settings(r.settingsFile()).containsKey("DFS_DATA_DIR"),
                "the shared settings leave room for a coordinator on the same machine");

        // Start a node purely from what join wrote
        Map<String, String> s = settings(r.nodeSettingsFile());
        HostPort c = HostPort.parse(s.get("DFS_COORDINATOR"));
        NodeConfig config = new NodeConfig(Integer.parseInt(s.get("DFS_PORT")), Path.of(s.get("DFS_DATA_DIR")), null,
                c.host(), c.port(), s.get("DFS_FAILURE_DOMAIN"), TestCluster.FAST_HEARTBEAT_MS, 0, Long.MAX_VALUE, 0,
                com.leo.dfss.crypto.ClusterToken.load(Path.of(s.get("DFS_CLUSTER_TOKEN_FILE"))));
        joined = new NodeServer(config);
        Thread t = new Thread(joined::start);
        t.setDaemon(true);
        t.start();
        joined.awaitReady(5, TimeUnit.SECONDS);
        cluster.awaitActiveNodes(3);
        assertTrue(cluster.coordinator.getNodes().values().stream().anyMatch(n -> n.getFailureDomain().equals("the-new-box")));
    }

    @Test
    void anUnreachableCluster_writesNothing_andJoiningTwiceIsRefused() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        Path etc = tempDir.resolve("etc");
        IOException e = assertThrows(IOException.class, () -> Joiner.join(invite("127.0.0.1:1"),
                new Joiner.Request(Joiner.Role.CLIENT, etc, null, null, null, null, "java")));
        assertTrue(e.getMessage().contains("Can't reach"), e.getMessage());
        assertFalse(Files.exists(etc), "nothing is written for an invite that doesn't work");

        String coordinator = "127.0.0.1:" + cluster.coordinator.getPort();
        Joiner.join(invite(coordinator), new Joiner.Request(Joiner.Role.CLIENT, etc, null, null, null, null, "java"));
        assertThrows(IOException.class, () -> Joiner.join(invite(coordinator),
                new Joiner.Request(Joiner.Role.CLIENT, etc, null, null, null, null, "java")));
    }

    @Test
    void settingsValuesWithSpacesQuotesAndBackslashes_surviveTheRoundTrip() throws Exception {
        java.lang.reflect.Method quote = Joiner.class.getDeclaredMethod("quote", String.class);
        quote.setAccessible(true);
        Path f = tempDir.resolve("tricky.env");
        String[] values = {"/srv/my data", "say \"hi\"", "C:\\dir\\", "end\\\"", "plain"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) sb.append("K").append(i).append('=').append(quote.invoke(null, values[i])).append('\n');
        Files.writeString(f, sb.toString());
        Map<String, String> back = settings(f);
        for (int i = 0; i < values.length; i++) assertEquals(values[i], back.get("K" + i));
    }

    @Test
    void aCoordinatorMachine_canAlsoJoinAsANode_withTheSameToken_butNotAnotherClusters() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        String coordinator = "127.0.0.1:" + cluster.coordinator.getPort();
        Path etc = Files.createDirectories(tempDir.resolve("etc"));
        cluster.token.save(etc.resolve("cluster.token")); // as set up for its coordinator
        Joiner.Result r = Joiner.join(invite(coordinator), new Joiner.Request(Joiner.Role.NODE, etc,
                tempDir.resolve("data"), 0, null, null, "/opt/dfs/bin/dfs"));
        assertTrue(Files.exists(r.nodeSettingsFile()));

        Path other = Files.createDirectories(tempDir.resolve("other"));
        com.leo.dfss.crypto.ClusterToken.generate().save(other.resolve("cluster.token"));
        IOException e = assertThrows(IOException.class, () -> Joiner.join(invite(coordinator),
                new Joiner.Request(Joiner.Role.NODE, other, tempDir.resolve("d2"), 0, null, null, "/opt/dfs/bin/dfs")));
        assertTrue(e.getMessage().contains("different cluster"), e.getMessage());
    }

    @Test
    void aJoinThatFailsPartWay_leavesNothingBehind_andUnsafePathsAreRefusedUpFront() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        String coordinator = "127.0.0.1:" + cluster.coordinator.getPort();
        Path etc = tempDir.resolve("etc");
        Files.createDirectories(etc.resolve("dfs-node.service").resolve("in-the-way")); // writing the unit will fail
        assertThrows(IOException.class, () -> Joiner.join(invite(coordinator), new Joiner.Request(Joiner.Role.NODE, etc,
                tempDir.resolve("data"), 0, null, null, "/opt/dfs/bin/dfs")));
        assertFalse(Files.exists(etc.resolve("cluster.token")));
        assertFalse(Files.exists(etc.resolve("dfs.env")));
        assertFalse(Files.exists(etc.resolve("node.env")));

        Path spaced = tempDir.resolve("my config");
        IOException e = assertThrows(IOException.class, () -> Joiner.join(invite(coordinator),
                new Joiner.Request(Joiner.Role.NODE, spaced, tempDir.resolve("d"), 0, null, null, "/opt/dfs/bin/dfs")));
        assertTrue(e.getMessage().contains("service file"), e.getMessage());
        assertFalse(Files.exists(spaced), "refused before writing anything");
    }
}
