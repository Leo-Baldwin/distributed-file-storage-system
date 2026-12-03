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
 * the shared settings ({@code dfs.env}: coordinators and token, read by the {@code dfs} command),
 * and for a storage node its own settings ({@code node.env}: shared plus node settings, so a
 * coordinator on the same machine can have its own) and a systemd service file. If the system user
 * {@code dfs} exists (created by the installer) and this runs as root, the service runs as that
 * user and is given the token and data folder. Nothing is overwritten: joining twice is refused.
 */
public final class Joiner {

    public enum Role { NODE, CLIENT }

    /** What to set up. Optional values may be null (built-in defaults apply). */
    public record Request(Role role, Path configDir, Path dataDir, Integer port, String failureDomain,
                          String advertiseHost, String launchCommand) {
    }

    /** What was written. */
    public record Result(Path tokenFile, Path settingsFile, Path nodeSettingsFile, Path serviceFile, HostPort leader) {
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
        Path token = dir.resolve("cluster.token");
        Path settings = dir.resolve("dfs.env");
        Path nodeSettings = r.role() == Role.NODE ? dir.resolve("node.env") : null;
        Path service = r.role() == Role.NODE ? dir.resolve("dfs-node.service") : null;
        Path roleFile = r.role() == Role.NODE ? nodeSettings : settings;
        if (Files.exists(roleFile)) {
            throw new IOException(roleFile + " already exists: this machine has joined as a " + r.role().name().toLowerCase()
                    + " already (remove it to join again)");
        }
        // A machine already in the cluster in another role (e.g. running a coordinator) keeps its
        // token, if it's the same one; a different token means a different cluster
        boolean reuseToken = Files.exists(token);
        if (reuseToken && !java.util.Arrays.equals(com.leo.dfss.crypto.ClusterToken.load(token).mac(PROBE),
                invite.token().mac(PROBE))) {
            throw new IOException(token + " holds a different cluster's token: this machine belongs to another cluster");
        }
        Path data = r.role() == Role.NODE ? (r.dataDir() != null ? r.dataDir() : defaultNodeDataDir()).toAbsolutePath() : null;
        if (service != null) {
            unitSafe(nodeSettings);
            for (String part : r.launchCommand().split(" ")) unitSafe(Path.of(part));
        }

        // Every file this join creates is removed again if anything fails, so it can simply be retried
        List<Path> created = new ArrayList<>();
        try {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
                created.add(dir);
            }
            if (!reuseToken) {
                invite.token().save(token); // readable only by its owner
                created.add(token);
            }
            StringBuilder env = new StringBuilder("# Written by 'dfs join'. Read by the dfs command and the systemd units.\n");
            env.append("DFS_COORDINATOR=").append(quote(String.join(",", invite.coordinators()))).append('\n');
            env.append("DFS_CLUSTER_TOKEN_FILE=").append(quote(token.toString())).append('\n');
            if (!Files.exists(settings)) {
                Files.writeString(settings, env.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);
                created.add(settings);
            }

            java.nio.file.attribute.UserPrincipal serviceUser = asRoot() ? systemUser("dfs") : null;
            if (r.role() == Role.NODE) {
                StringBuilder node = new StringBuilder(env).append("# The storage node's own settings\n");
                node.append("DFS_DATA_DIR=").append(quote(data.toString())).append('\n');
                if (r.port() != null) node.append("DFS_PORT=").append(r.port()).append('\n');
                if (r.failureDomain() != null) node.append("DFS_FAILURE_DOMAIN=").append(quote(r.failureDomain())).append('\n');
                if (r.advertiseHost() != null) node.append("DFS_ADVERTISE_HOST=").append(quote(r.advertiseHost())).append('\n');
                Files.writeString(nodeSettings, node.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);
                created.add(nodeSettings);
                Files.writeString(service, nodeUnit(nodeSettings, r.launchCommand(), serviceUser != null ? "dfs" : null),
                        StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
                created.add(service);
                if (serviceUser != null) {
                    Files.createDirectories(data);
                    Files.setOwner(data, serviceUser);
                    Files.setOwner(token, serviceUser); // the service must read it; still 0600
                }
            }
        } catch (IOException | RuntimeException e) {
            for (int k = created.size() - 1; k >= 0; k--) {
                try {
                    Files.deleteIfExists(created.get(k));
                } catch (IOException ignored) {
                    // best effort
                }
            }
            throw e;
        }
        return new Result(token, settings, nodeSettings, service, leader);
    }

    private static final byte[] PROBE = "dfs-same-token?".getBytes(StandardCharsets.US_ASCII);

    /** systemd can't safely take paths with spaces, '%', quotes or backslashes in these lines. */
    private static void unitSafe(Path p) throws IOException {
        if (!p.toString().matches("[A-Za-z0-9/._+@:-]+")) {
            throw new IOException("A service file can't use the path " + p + " (spaces, %, quotes and the like aren't "
                    + "safe there); choose another --config-dir or install location");
        }
    }

    private static boolean asRoot() {
        return "root".equals(System.getProperty("user.name"));
    }

    /** @return the named system user, or null if there is none */
    private static java.nio.file.attribute.UserPrincipal systemUser(String name) {
        try {
            return java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(name);
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }

    /** Where a node keeps its chunks unless told otherwise: an absolute path, never the current folder. */
    static Path defaultNodeDataDir() {
        return asRoot() ? Path.of("/var/lib/dfs/node")
                : Path.of(System.getProperty("user.home"), ".local", "share", "dfs", "node");
    }

    /** A systemd unit that runs this machine's storage node, restarting it if it stops. */
    static String nodeUnit(Path settings, String launchCommand, String user) {
        return """
                [Unit]
                Description=DFS storage node
                Wants=network-online.target
                After=network-online.target

                [Service]
                EnvironmentFile=%s
                ExecStart=%s node
                %sRestart=always
                RestartSec=5

                [Install]
                WantedBy=multi-user.target
                """.formatted(settings, launchCommand, user == null ? "" : "User=" + user + "\n");
    }

    /**
     * @return how the service should start dfs: the installed launcher if present (it finds Java each
     * time, so upgrading Java doesn't break the service), else {@code /usr/bin/env java -jar} this jar
     */
    public static String launchCommand() {
        if (Files.isExecutable(Path.of("/opt/dfs/bin/dfs"))) return "/opt/dfs/bin/dfs";
        try {
            Path code = Path.of(Joiner.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (code.toString().endsWith(".jar")) return "/usr/bin/env java -jar " + code.toAbsolutePath();
        } catch (Exception ignored) {
        }
        return "/opt/dfs/bin/dfs";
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
        // The installer already put a generic copy there: this one (with this machine's paths) replaces it
        Files.copy(serviceFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        for (String[] cmd : new String[][]{{"systemctl", "daemon-reload"},
                {"systemctl", "enable", "--now", serviceFile.getFileName().toString()}}) {
            Process p = new ProcessBuilder(cmd).inheritIO().start();
            if (p.waitFor() != 0) throw new IOException(String.join(" ", cmd) + " failed");
        }
    }

    /** Double-quoted, with backslashes and quotes escaped (systemd reads it the same way). */
    static String quote(String v) {
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
