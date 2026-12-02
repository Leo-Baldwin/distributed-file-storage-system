package com.leo.dfss.deploy;

import com.leo.dfss.client.LeaderLocator;
import com.leo.dfss.config.HostPort;
import com.leo.dfss.crypto.InviteFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Sets a machine up from an invite: checks the cluster is reachable, then writes the cluster token,
 * a settings file ({@code dfs.env}, read by the {@code dfs} command and by systemd), and for a
 * storage node a systemd service file. Nothing is overwritten: joining twice is refused.
 */
public final class Joiner {

    public enum Role { NODE, CLIENT }

    /** What to set up. Optional values may be null (built-in defaults apply). */
    public record Request(Role role, Path configDir, Path dataDir, Integer port, String failureDomain,
                          String advertiseHost, String launchCommand) {
    }

    /** What was written. */
    public record Result(Path tokenFile, Path settingsFile, Path serviceFile, HostPort leader) {
    }

    private Joiner() {
    }

    public static Result join(InviteFile.Invite invite, Request r) throws IOException {
        List<HostPort> coordinators = new ArrayList<>();
        for (String c : invite.coordinators()) coordinators.add(HostPort.parse(c));
        // Prove the invite and the network work before writing anything
        HostPort leader;
        try (LeaderLocator.Connection c = LeaderLocator.connect(coordinators, invite.token(), 15_000, 15_000)) {
            leader = c.leader();
        } catch (IOException e) {
            throw new IOException("Can't reach the cluster with this invite: " + e.getMessage(), e);
        }

        Path dir = r.configDir().toAbsolutePath();
        Files.createDirectories(dir);
        Path token = dir.resolve("cluster.token");
        Path settings = dir.resolve("dfs.env");
        Path service = r.role() == Role.NODE ? dir.resolve("dfs-node.service") : null;
        for (Path p : new Path[]{token, settings, service}) {
            if (p != null && Files.exists(p)) {
                throw new IOException(p + " already exists: this machine has joined already (remove it to join again)");
            }
        }

        invite.token().save(token); // readable only by its owner
        StringBuilder env = new StringBuilder("# Written by 'dfs join'. Read by the dfs command and the systemd units.\n");
        env.append("DFS_COORDINATOR=").append(String.join(",", invite.coordinators())).append('\n');
        env.append("DFS_CLUSTER_TOKEN_FILE=").append(quote(token.toString())).append('\n');
        if (r.role() == Role.NODE) {
            if (r.dataDir() != null) env.append("DFS_DATA_DIR=").append(quote(r.dataDir().toAbsolutePath().toString())).append('\n');
            if (r.port() != null) env.append("DFS_PORT=").append(r.port()).append('\n');
            if (r.failureDomain() != null) env.append("DFS_FAILURE_DOMAIN=").append(quote(r.failureDomain())).append('\n');
            if (r.advertiseHost() != null) env.append("DFS_ADVERTISE_HOST=").append(quote(r.advertiseHost())).append('\n');
        }
        Files.writeString(settings, env.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);

        if (service != null) {
            Files.writeString(service, nodeUnit(settings, r.launchCommand()), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        return new Result(token, settings, service, leader);
    }

    /** A systemd unit that runs this machine's storage node, restarting it if it stops. */
    static String nodeUnit(Path settings, String launchCommand) {
        return """
                [Unit]
                Description=DFS storage node
                Wants=network-online.target
                After=network-online.target

                [Service]
                EnvironmentFile=%s
                ExecStart=%s node
                Restart=always
                RestartSec=5

                [Install]
                WantedBy=multi-user.target
                """.formatted(settings, launchCommand);
    }

    /** @return how this program was started, for the service file ({@code java -jar <this jar>}) */
    public static String launchCommand() {
        String java = ProcessHandle.current().info().command().orElse("/usr/bin/java");
        try {
            Path code = Path.of(Joiner.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (code.toString().endsWith(".jar")) return java + " -jar " + code.toAbsolutePath();
        } catch (Exception ignored) {
        }
        return java + " -jar /opt/dfs/dfs.jar";
    }

    /**
     * Installs and starts a service file with systemd. Only on Linux, as root.
     *
     * @throws IOException with an explanation if that isn't possible here
     */
    public static void installService(Path serviceFile) throws IOException, InterruptedException {
        if (!System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            throw new IOException("Installing a service needs Linux with systemd; on this machine, start it with: dfs node");
        }
        Path target = Path.of("/etc/systemd/system", serviceFile.getFileName().toString());
        Files.copy(serviceFile, target);
        for (String[] cmd : new String[][]{{"systemctl", "daemon-reload"},
                {"systemctl", "enable", "--now", serviceFile.getFileName().toString()}}) {
            Process p = new ProcessBuilder(cmd).inheritIO().start();
            if (p.waitFor() != 0) throw new IOException(String.join(" ", cmd) + " failed");
        }
    }

    private static String quote(String v) {
        return v.contains(" ") ? "\"" + v + "\"" : v;
    }
}
