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
}
