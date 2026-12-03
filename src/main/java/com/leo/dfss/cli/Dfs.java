package com.leo.dfss.cli;

import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.config.CoordinatorConfig;
import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.coordinator.CoordinatorServer;
import com.leo.dfss.node.NodeServer;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import com.leo.dfss.client.StatusClient;
import com.leo.dfss.protocol.StatusResponse;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * The single {@code dfs} command-line entry point.
 *
 * Every option can also be set with an environment variable (shown in --help); a flag on the
 * command line wins over the environment variable, which wins over the built-in default.
 */
@Command(name = "dfs",
        mixinStandardHelpOptions = true,
        version = "dfs 1.1-SNAPSHOT",
        description = "Distributed, replicated file storage.",
        subcommands = {
                Dfs.Init.class,
                Dfs.ClusterTokenCmd.class,
                Dfs.Coordinator.class,
                Dfs.Node.class,
                Dfs.Put.class,
                Dfs.Get.class,
                Dfs.Status.class,
                Dfs.Backup.class,
                Dfs.Snapshots.class,
                Dfs.Ls.class,
                Dfs.Restore.class,
                Dfs.Forget.class,
                Dfs.Gc.class,
                Dfs.Invite.class,
                Dfs.Join.class,
                Dfs.Check.class,
                Dfs.DashboardCmd.class,
                CommandLine.HelpCommand.class
        })
public final class Dfs {

    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** Runs the CLI and returns the exit code (separate from main so it can be tested). */
    public static int run(String... args) {
        ConfigFileDefaults settings;
        try {
            settings = new ConfigFileDefaults();
        } catch (IllegalStateException e) {
            System.err.println("error: " + e.getMessage());
            return 1;
        }
        return new CommandLine(new Dfs())
                .setDefaultValueProvider(settings) // settings written by 'dfs join'
                .setExecutionExceptionHandler((e, cmd, parsed) -> {
                    cmd.getErr().println("error: " + rootMessage(e));
                    return 1;
                })
                .execute(args);
    }

    private static String rootMessage(Throwable e) {
        String message = e.getMessage();
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t.getMessage() != null) message = t.getMessage();
        }
        return message;
    }

    /** "host:port[,host:port...]" parsing for the commands that talk to coordinators. */
    static java.util.List<com.leo.dfss.config.HostPort> coordinatorList(String value) {
        try {
            return com.leo.dfss.config.HostPort.parseList(value);
        } catch (IllegalArgumentException e) {
            throw new CommandLine.TypeConversionException(e.getMessage());
        }
    }

    @Command(name = "coordinator", mixinStandardHelpOptions = true,
            description = "Run the Coordinator (tracks files and nodes; never stores file data).")
    static final class Coordinator implements Callable<Integer> {

        @Option(names = "--port", description = "Port to listen on (env DFS_PORT, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_PORT:-9000}")
        int port;

        @Option(names = "--data-dir",
                description = "Where metadata is stored (env DFS_DATA_DIR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_DATA_DIR:-coordinator-data}")
        Path dataDir;

        @Option(names = "--replication-factor",
                description = "Default copies of each file (env DFS_REPLICATION_FACTOR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_REPLICATION_FACTOR:-3}")
        int replicationFactor;

        @Option(names = "--cluster-token-file", description = "Cluster token (env DFS_CLUSTER_TOKEN_FILE).",
                defaultValue = "${env:DFS_CLUSTER_TOKEN_FILE}")
        Path clusterTokenFile;

        @Option(names = "--insecure-no-auth", description = "Accept connections without a cluster token. Unsafe.")
        boolean insecure;

        @Option(names = "--recover-catalog",
                description = "Rebuild the file catalog from the newest backup the nodes hold. For a replacement "
                        + "Coordinator after the original's data was lost; start it with an empty --data-dir.")
        boolean recoverCatalog;

        @Option(names = "--catalog-interval-seconds",
                description = "How often to back up the catalog into the cluster if it changed "
                        + "(env DFS_CATALOG_INTERVAL_SECONDS, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_CATALOG_INTERVAL_SECONDS:-60}")
        long catalogIntervalSeconds;

        @Option(names = "--coordinators", paramLabel = "HOST:PORT,...",
                description = "Run as one of several coordinators kept in step: every coordinator's address, "
                        + "including this one's (env DFS_COORDINATORS). Use 3 or 5; a majority must be up.",
                defaultValue = "${env:DFS_COORDINATORS}")
        String coordinators;

        @Option(names = "--coordinator-key-file",
                description = "With --coordinators: the coordinators' own key (make it like a cluster token; copy it "
                        + "to coordinator machines only). Env DFS_COORDINATOR_KEY_FILE.",
                defaultValue = "${env:DFS_COORDINATOR_KEY_FILE}")
        Path coordinatorKeyFile;

        @Option(names = "--advertise", paramLabel = "HOST:PORT",
                description = "This coordinator's address as listed in --coordinators (env DFS_ADVERTISE).",
                defaultValue = "${env:DFS_ADVERTISE}")
        String advertise;

        @Option(names = "--rejoin", defaultValue = "${env:DFS_REJOIN:-false}",
                description = "This coordinator replaces one whose data was lost (start it with an empty --data-dir): "
                        + "it won't vote until the leader has caught it up. Harmless once it has its data back "
                        + "(env DFS_REJOIN).")
        boolean rejoin;

        @Option(names = "--gc-grace-seconds",
                description = "Garbage collection only frees chunks nothing has needed or touched for this long "
                        + "(env DFS_GC_GRACE_SECONDS, default ${DEFAULT-VALUE}: 6 hours).",
                defaultValue = "${env:DFS_GC_GRACE_SECONDS:-21600}")
        long gcGraceSeconds;

        @Option(names = "--lost-after-minutes",
                description = "How long a node may be down before its copies are recreated elsewhere "
                        + "(env DFS_LOST_AFTER_MINUTES, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_LOST_AFTER_MINUTES:-10}")
        double lostAfterMinutes; // fractions allowed (e.g. 0.25 for a demo)

        @Override
        public Integer call() throws Exception {
            // At least one heartbeat timeout, or a node would go straight from up to lost after any
            // short blip; at most 30 days, so the figure stays meaningful
            double min = CoordinatorConfig.DEFAULT_HEARTBEAT_TIMEOUT_MS / 60_000.0;
            if (!(lostAfterMinutes >= min && lostAfterMinutes <= 30 * 24 * 60)) {
                throw new IllegalArgumentException("--lost-after-minutes must be between " + min + " and 43200 (30 days)");
            }
            CoordinatorConfig config = new CoordinatorConfig(port, dataDir, replicationFactor,
                    CoordinatorConfig.DEFAULT_HEARTBEAT_TIMEOUT_MS,
                    CoordinatorConfig.DEFAULT_SWEEP_INTERVAL_MS,
                    Math.round(lostAfterMinutes * 60_000),
                    CoordinatorConfig.DEFAULT_REPAIR_INTERVAL_MS,
                    CoordinatorConfig.DEFAULT_TASK_TTL_MS,
                    serverToken(clusterTokenFile, insecure), catalogIntervalSeconds * 1000, recoverCatalog)
                    .withGcGrace(gcGraceSeconds * 1000);
            if (coordinators != null && !coordinators.isBlank()) {
                if (advertise == null || advertise.isBlank()) {
                    throw new CommandLine.ParameterException(new CommandLine(this),
                            "--advertise is required with --coordinators");
                }
                try {
                    config = config.withCluster(com.leo.dfss.config.HostPort.parse(advertise), coordinatorList(coordinators))
                            .withRejoin(rejoin);
                    if (coordinatorKeyFile != null) {
                        config = config.withCoordinatorKey(com.leo.dfss.crypto.ClusterToken.load(coordinatorKeyFile));
                    }
                } catch (IllegalArgumentException e) {
                    throw new CommandLine.ParameterException(new CommandLine(this), e.getMessage());
                }
            } else if (rejoin) {
                throw new CommandLine.ParameterException(new CommandLine(this), "--rejoin needs --coordinators");
            }
            new CoordinatorServer(config).start();
            return 0;
        }
    }

    @Command(name = "node", mixinStandardHelpOptions = true,
            description = "Run a storage node.")
    static final class Node implements Callable<Integer> {

        @Option(names = "--port", description = "Port for chunk traffic (env DFS_PORT, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_PORT:-9100}")
        int port;

        @Option(names = "--data-dir", description = "Where chunks are stored (env DFS_DATA_DIR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_DATA_DIR:-node-data}")
        Path dataDir;

        @Option(names = "--coordinator", paramLabel = "HOST:PORT",
                description = "Coordinator address, or several separated by commas (env DFS_COORDINATOR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_COORDINATOR:-localhost:9000}")
        String coordinator;

        @Option(names = "--advertise-host",
                description = "Address clients should use to reach this node (env DFS_ADVERTISE_HOST). "
                        + "Default: the address this node connects to the Coordinator from.",
                defaultValue = "${env:DFS_ADVERTISE_HOST}")
        String advertiseHost;

        @Option(names = "--failure-domain",
                description = "What this node fails together with, e.g. the machine name "
                        + "(env DFS_FAILURE_DOMAIN). Default: this machine's host name.",
                defaultValue = "${env:DFS_FAILURE_DOMAIN}")
        String failureDomain;

        @Option(names = "--cluster-token-file", description = "Cluster token (env DFS_CLUSTER_TOKEN_FILE).",
                defaultValue = "${env:DFS_CLUSTER_TOKEN_FILE}")
        Path clusterTokenFile;

        @Option(names = "--insecure-no-auth", description = "Accept connections without a cluster token. Unsafe.")
        boolean insecure;

        @Option(names = "--quota-gb",
                description = "Most chunk data to store on this node, in GB; 0 = limited only by the disk "
                        + "(env DFS_QUOTA_GB, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_QUOTA_GB:-0}")
        double quotaGb;

        @Option(names = "--scrub-interval-hours",
                description = "Hours between background integrity scans; 0 disables "
                        + "(env DFS_SCRUB_INTERVAL_HOURS, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_SCRUB_INTERVAL_HOURS:-6}")
        double scrubIntervalHours;

        @Override
        public Integer call() throws Exception {
            var c = coordinatorList(coordinator);
            new NodeServer(new NodeConfig(port, dataDir, advertiseHost, c.get(0).host(), c.get(0).port(), failureDomain,
                    NodeConfig.DEFAULT_HEARTBEAT_INTERVAL_MS, (long) (scrubIntervalHours * 3_600_000),
                    NodeConfig.DEFAULT_SCRUB_BYTES_PER_SECOND, (long) (quotaGb * 1_000_000_000L),
                    serverToken(clusterTokenFile, insecure)).withCoordinators(c)).start();
            return 0;
        }
    }

    /** Where the key file lives unless --key-file or DFS_KEY_FILE says otherwise. */
    static Path defaultKeyFile() {
        return Path.of(System.getProperty("user.home"), ".config", "dfs", "key");
    }

    /**
     * Reads a passphrase from, in order: a passphrase file (its first line), DFS_PASSPHRASE, or
     * the terminal. Files and the environment variable are for scheduled jobs.
     */
    static char[] readPassphrase(String prompt, boolean confirm, Path passphraseFile) throws java.io.IOException {
        return readPassphrase(prompt, confirm, passphraseFile, "DFS_PASSPHRASE");
    }

    /**
     * @param envVar the environment variable that may hold it. Invites use their own: they travel
     *               on USB sticks, so must never be sealed with the data key's passphrase by accident.
     */
    static char[] readPassphrase(String prompt, boolean confirm, Path passphraseFile, String envVar)
            throws java.io.IOException {
        if (passphraseFile != null) {
            com.leo.dfss.crypto.SecretFiles.warnIfExposed(passphraseFile);
            String line = java.nio.file.Files.readAllLines(passphraseFile).stream().findFirst().orElse("");
            return line.strip().toCharArray();
        }
        String fromEnv = System.getenv(envVar);
        if (fromEnv != null && !fromEnv.isEmpty()) {
            return fromEnv.toCharArray();
        }
        java.io.Console console = System.console();
        if (console == null) {
            throw new IllegalStateException("No terminal to ask for the passphrase; set " + envVar);
        }
        char[] first = console.readPassword("%s: ", prompt);
        if (confirm) {
            char[] again = console.readPassword("Repeat it: ");
            if (!java.util.Arrays.equals(first, again)) {
                throw new IllegalArgumentException("The passphrases didn't match");
            }
        }
        return first;
    }

    @Command(name = "init", mixinStandardHelpOptions = true,
            description = "Create your encryption key file (or rebuild it from your recovery key).")
    static final class Init implements Callable<Integer> {

        @Option(names = "--key-file", description = "Where to write it (env DFS_KEY_FILE, default ~/.config/dfs/key).",
                defaultValue = "${env:DFS_KEY_FILE}")
        Path keyFile;

        @Option(names = "--passphrase-file", description = "Read the passphrase from this file's first line "
                + "(env DFS_PASSPHRASE_FILE) instead of DFS_PASSPHRASE or the terminal.",
                defaultValue = "${env:DFS_PASSPHRASE_FILE}")
        Path passphraseFile;

        @Option(names = "--recover",
                description = "Rebuild the key file from your recovery key (read from DFS_RECOVERY_KEY or the terminal).")
        boolean recover;

        @Override
        public Integer call() throws Exception {
            Path file = keyFile != null ? keyFile : defaultKeyFile();
            com.leo.dfss.crypto.DataKeys keys;
            if (recover) {
                String code = System.getenv("DFS_RECOVERY_KEY");
                if (code == null) {
                    java.io.Console console = System.console();
                    if (console == null) throw new IllegalStateException("Set DFS_RECOVERY_KEY or run in a terminal");
                    code = console.readLine("Recovery key: ");
                }
                keys = com.leo.dfss.crypto.KeyFile.fromRecoveryKey(code);
            } else {
                keys = com.leo.dfss.crypto.DataKeys.generate();
            }
            char[] passphrase = readPassphrase("New passphrase (at least 8 characters)", true, passphraseFile);
            com.leo.dfss.crypto.KeyFile.create(file, keys, passphrase, com.leo.dfss.crypto.KeyFile.Argon2Settings.DEFAULT);
            java.util.Arrays.fill(passphrase, ' ');

            System.err.println("Key file written to " + file.toAbsolutePath());
            if (!recover) {
                System.err.println();
                System.err.println("Your RECOVERY KEY is below. Write it down and keep it somewhere safe and offline.");
                System.err.println("If you lose both your passphrase and this key, your data cannot be recovered by anyone.");
                System.out.println(com.leo.dfss.crypto.KeyFile.recoveryKey(keys));
            }
            return 0;
        }
    }

    /** Loads the cluster token for a server, or refuses to run without one unless explicitly insecure. */
    static com.leo.dfss.crypto.ClusterToken serverToken(Path tokenFile, boolean insecure) throws java.io.IOException {
        if (tokenFile != null) {
            return com.leo.dfss.crypto.ClusterToken.load(tokenFile);
        }
        if (insecure) {
            System.err.println("WARNING: running without authentication; anyone who can reach this port can use it");
            return null;
        }
        throw new IllegalStateException("No cluster token. Create one with 'dfs cluster-token --out FILE', copy it "
                + "to every machine, and pass --cluster-token-file (or DFS_CLUSTER_TOKEN_FILE). "
                + "To run without authentication anyway, pass --insecure-no-auth.");
    }

    @Command(name = "cluster-token", mixinStandardHelpOptions = true,
            description = "Create the cluster token: the shared secret every machine in the cluster needs.")
    static final class ClusterTokenCmd implements Callable<Integer> {

        @Option(names = "--out", required = true, description = "File to write (never overwritten).")
        Path out;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.crypto.ClusterToken.generate().save(out);
            System.err.println("Cluster token written to " + out.toAbsolutePath() + ". Copy it to every machine in the "
                    + "cluster and keep it private: whoever has it can join the cluster (but can't read your data, "
                    + "which needs your separate encryption key).");
            return 0;
        }
    }

    /** Options shared by the client commands. */
    static class ClientOptions {
        @Option(names = "--cluster-token-file", description = "Cluster token (env DFS_CLUSTER_TOKEN_FILE).",
                defaultValue = "${env:DFS_CLUSTER_TOKEN_FILE}")
        Path clusterTokenFile;

        @Option(names = "--coordinator", paramLabel = "HOST:PORT",
                description = "Coordinator address, or several separated by commas (env DFS_COORDINATOR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_COORDINATOR:-localhost:9000}")
        String coordinator;

        @Option(names = "--chunk-size-kib",
                description = "Chunk size in KiB for uploads (env DFS_CHUNK_SIZE_KIB, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_CHUNK_SIZE_KIB:-4096}")
        int chunkSizeKib;

        @Option(names = "--key-file", description = "Encryption key file (env DFS_KEY_FILE, default ~/.config/dfs/key).",
                defaultValue = "${env:DFS_KEY_FILE}")
        Path keyFile;

        @Option(names = "--passphrase-file", description = "Read the passphrase from this file's first line "
                + "(env DFS_PASSPHRASE_FILE) instead of DFS_PASSPHRASE or the terminal.",
                defaultValue = "${env:DFS_PASSPHRASE_FILE}")
        Path passphraseFile;

        @Option(names = "--no-encryption",
                description = "Upload without encryption: storage hosts can read the data. Not recommended.")
        boolean noEncryption;

        /** Client settings without keys (for commands that never touch file contents). */
        ClientConfig toConfig() throws java.io.IOException {
            var c = coordinatorList(coordinator);
            return new ClientConfig(c.get(0).host(), c.get(0).port(), Math.multiplyExact(chunkSizeKib, 1024), null,
                    clusterTokenFile == null ? null : com.leo.dfss.crypto.ClusterToken.load(clusterTokenFile))
                    .withCoordinators(c);
        }

        /** Client settings with the data keys unlocked, unless --no-encryption. */
        ClientConfig toConfigWithKeys() throws Exception {
            ClientConfig config = toConfig();
            if (noEncryption) {
                return config;
            }
            Path file = keyFile != null ? keyFile : defaultKeyFile();
            if (!java.nio.file.Files.exists(file)) {
                throw new IllegalStateException("No key file at " + file + ". Run 'dfs init' first "
                        + "(or pass --no-encryption to store data unencrypted).");
            }
            char[] passphrase = readPassphrase("Passphrase for " + file, false, passphraseFile);
            try {
                return config.withKeys(com.leo.dfss.crypto.KeyFile.unlock(file, passphrase));
            } finally {
                java.util.Arrays.fill(passphrase, ' ');
            }
        }
    }

    @Command(name = "put", mixinStandardHelpOptions = true,
            description = "Upload files. Prints one 'FILE_ID  NAME' line per file.")
    static final class Put extends ClientOptions implements Callable<Integer> {

        @Parameters(paramLabel = "FILE", arity = "1..*", description = "Files to upload.")
        List<Path> files;

        @Option(names = "--copies", description = "Copies to keep of these files (default: the cluster's setting).",
                defaultValue = "0")
        int copies;

        @Option(names = "--erasure", paramLabel = "K+M",
                description = "Store with erasure coding instead of full copies: each chunk becomes K data "
                        + "and M parity pieces on K+M different machines; any K rebuild it, so M machines "
                        + "can be lost. E.g. 4+2 survives 2 losses at 1.5x storage.")
        String erasure;

        @Override
        public Integer call() throws Exception {
            ClientConfig config = toConfigWithKeys();
            try {
                return upload(new UploadOrchestratorClient(config));
            } finally {
                if (config.keys() != null) config.keys().destroy(); // don't leave key material in memory
            }
        }

        private Integer upload(UploadOrchestratorClient client) {
            int k = 0, m = 0;
            if (erasure != null) {
                String[] parts = erasure.split("\\+");
                try {
                    k = Integer.parseInt(parts[0].trim());
                    m = Integer.parseInt(parts[1].trim());
                } catch (RuntimeException e) {
                    throw new CommandLine.ParameterException(new CommandLine(this), "--erasure must look like 4+2");
                }
                if (copies != 0) {
                    throw new CommandLine.ParameterException(new CommandLine(this), "use either --copies or --erasure");
                }
            }
            for (Path file : files) {
                String fileId = k > 0 ? client.uploadErasureCoded(file, k, m) : client.uploadFile(file, copies);
                System.out.println(fileId + "  " + file.getFileName());
            }
            return 0;
        }
    }

    @Command(name = "get", mixinStandardHelpOptions = true,
            description = "Download a file by its ID.")
    static final class Get extends ClientOptions implements Callable<Integer> {

        @Parameters(paramLabel = "FILE_ID", description = "ID printed by 'dfs put'.")
        String fileId;

        @Option(names = {"-o", "--output-dir"}, description = "Directory to write into (default: current directory).",
                defaultValue = ".")
        Path outputDir;

        @Option(names = "--allow-unencrypted",
                description = "Also download files that were stored without encryption (their integrity can't be "
                        + "checked with your key).")
        boolean allowUnencrypted;

        @Override
        public Integer call() throws Exception {
            ClientConfig config = toConfigWithKeys();
            try {
                new DownloadOrchestratorClient(config, allowUnencrypted).downloadFile(fileId, outputDir);
            } finally {
                if (config.keys() != null) config.keys().destroy();
            }
            return 0;
        }
    }

    /** Snapshot commands: always encrypted, so the key file is required. */
    abstract static class SnapshotCommand extends ClientOptions {
        ClientConfig keyedConfig() throws Exception {
            if (noEncryption) {
                throw new IllegalStateException("Backups are always encrypted; --no-encryption isn't available here");
            }
            return toConfigWithKeys();
        }
    }

    @Command(name = "backup", mixinStandardHelpOptions = true,
            description = "Back up a folder as a snapshot (only what changed since its last snapshot is uploaded). "
                    + "Prints the snapshot ID.")
    static final class Backup extends SnapshotCommand implements Callable<Integer> {

        @Parameters(paramLabel = "FOLDER", description = "The folder to back up.")
        Path folder;

        @Option(names = "--host", description = "Name for this machine in the snapshot list (default: its host name).")
        String host;

        @Override
        public Integer call() throws Exception {
            String h = host != null ? host : java.net.InetAddress.getLocalHost().getHostName();
            long start = System.currentTimeMillis();
            com.leo.dfss.client.BackupClient.Result r = new com.leo.dfss.client.BackupClient(keyedConfig()).backup(folder, h);
            System.err.printf("Snapshot %s: %d file(s), %d folder(s), %d link(s); read %d file(s); uploaded %d new chunk(s) "
                            + "(%,d bytes), reused %d; %.1f s%n", r.snapshotId().substring(0, 8), r.files(), r.directories(),
                    r.symlinks(), r.filesRead(), r.chunksUploaded(), r.bytesUploaded(), r.chunksReused(),
                    (System.currentTimeMillis() - start) / 1000.0);
            System.out.println(r.snapshotId());
            if (r.skipped() > 0) {
                System.err.println("WARNING: " + r.skipped() + " item(s) couldn't be read and are NOT in this snapshot (see above)");
                return 3; // incomplete: the snapshot exists, but scheduled runs must not report success
            }
            return 0;
        }
    }

    @Command(name = "snapshots", mixinStandardHelpOptions = true, description = "List backup snapshots, oldest first.")
    static final class Snapshots extends SnapshotCommand implements Callable<Integer> {
        @Override
        public Integer call() throws Exception {
            java.time.format.DateTimeFormatter time = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(java.time.ZoneId.systemDefault());
            System.out.printf("%-9s %-17s %-20s %8s  %s%n", "ID", "TIME", "HOST", "CHUNKS", "FOLDER");
            for (com.leo.dfss.client.SnapshotClient.Listed l : new com.leo.dfss.client.SnapshotClient(keyedConfig()).list()) {
                System.out.printf("%-9s %-17s %-20s %8d  %s%n", l.snapshotId().substring(0, 8),
                        time.format(java.time.Instant.ofEpochMilli(l.createdEpochMs())),
                        l.label() == null ? "(another key)" : l.label().host(), l.dataChunks(),
                        l.label() == null ? "" : l.label().path());
            }
            return 0;
        }
    }

    @Command(name = "ls", mixinStandardHelpOptions = true, description = "List what a snapshot contains.")
    static final class Ls extends SnapshotCommand implements Callable<Integer> {

        @Parameters(index = "0", paramLabel = "SNAPSHOT", description = "Snapshot ID (or its first characters), or 'latest'.")
        String snapshot;

        @Parameters(index = "1", arity = "0..1", paramLabel = "PATH", description = "Only this file or folder.")
        String path;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.client.SnapshotClient client = new com.leo.dfss.client.SnapshotClient(keyedConfig());
            java.time.format.DateTimeFormatter time = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                    .withZone(java.time.ZoneId.systemDefault());
            for (com.leo.dfss.backup.SnapshotManifest.Entry e : client.manifest(client.resolve(snapshot)).entries()) {
                if (path != null && !e.path().equals(path) && !e.path().startsWith(path + "/")) continue;
                String kind = switch (e.type()) { case FILE -> "-"; case DIRECTORY -> "d"; case SYMLINK -> "l"; };
                System.out.printf("%s%04o %12d %s %s%s%n", kind, e.mode(), e.size(),
                        time.format(java.time.Instant.ofEpochMilli(e.modifiedEpochMs())), e.path(),
                        e.type() == com.leo.dfss.backup.SnapshotManifest.Type.SYMLINK ? " -> " + e.linkTarget() : "");
            }
            return 0;
        }
    }

    @Command(name = "restore", mixinStandardHelpOptions = true,
            description = "Restore a snapshot (or one file or folder from it) into a new or empty folder.")
    static final class Restore extends SnapshotCommand implements Callable<Integer> {

        @Parameters(index = "0", paramLabel = "SNAPSHOT", description = "Snapshot ID (or its first characters), or 'latest'.")
        String snapshot;

        @Option(names = "--target", required = true, description = "Folder to restore into (must not exist, or be empty).")
        Path target;

        @Option(names = "--path", description = "Only this file or folder from the snapshot.")
        String path;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.client.SnapshotClient client = new com.leo.dfss.client.SnapshotClient(keyedConfig());
            com.leo.dfss.client.SnapshotClient.RestoreResult r = client.restore(client.resolve(snapshot), target, path);
            System.err.printf("Restored %d file(s) (%,d bytes), %d folder(s), %d link(s) into %s%n",
                    r.files(), r.bytes(), r.directories(), r.symlinks(), target);
            return 0;
        }
    }

    @Command(name = "forget", mixinStandardHelpOptions = true,
            description = "Forget snapshots: by ID, or by keep rules applied to each host and folder's series. "
                    + "Space is freed afterwards by garbage collection.")
    static final class Forget extends SnapshotCommand implements Callable<Integer> {

        @Parameters(arity = "0..*", paramLabel = "SNAPSHOT", description = "Snapshots to forget (IDs or their first characters).")
        List<String> snapshots = new ArrayList<>();

        @Option(names = "--keep-last", description = "Keep the newest N.") int last;
        @Option(names = "--keep-daily", description = "Keep the newest of each of the last N days.") int daily;
        @Option(names = "--keep-weekly", description = "Keep the newest of each of the last N weeks.") int weekly;
        @Option(names = "--keep-monthly", description = "Keep the newest of each of the last N months.") int monthly;
        @Option(names = "--keep-yearly", description = "Keep the newest of each of the last N years.") int yearly;
        @Option(names = "--host", description = "Only this host's snapshots.") String host;
        @Option(names = "--path", description = "Only snapshots of this folder.") String path;
        @Option(names = "--dry-run", description = "Show what would be forgotten, without forgetting.") boolean dryRun;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.client.SnapshotClient client = new com.leo.dfss.client.SnapshotClient(keyedConfig());
            com.leo.dfss.backup.RetentionPolicy policy = new com.leo.dfss.backup.RetentionPolicy(last, daily, weekly, monthly, yearly);
            List<String> ids = new ArrayList<>();
            if (!snapshots.isEmpty()) {
                if (!policy.isEmpty()) throw new IllegalArgumentException("Give snapshot IDs or keep rules, not both");
                for (String s : snapshots) ids.add(client.resolve(s));
            } else {
                if (policy.isEmpty()) {
                    throw new IllegalArgumentException("Nothing to do: give snapshot IDs or at least one --keep-... rule");
                }
                // Snapshots are labelled with the folder's real path (links resolved): match it the same way
                String folder = path;
                if (folder != null && java.nio.file.Files.exists(java.nio.file.Path.of(folder))) {
                    folder = java.nio.file.Path.of(folder).toRealPath().toString();
                }
                com.leo.dfss.client.SnapshotClient.ForgetPlan plan = client.plan(policy, host, folder, java.time.ZoneId.systemDefault());
                for (com.leo.dfss.client.SnapshotClient.Listed l : plan.forget()) ids.add(l.snapshotId());
                System.err.println("Keeping " + plan.keep().size() + " snapshot(s), forgetting " + plan.forget().size());
            }
            for (String id : ids) System.out.println((dryRun ? "would forget " : "forget ") + id);
            if (!dryRun && !ids.isEmpty()) {
                System.err.println("Forgot " + client.forget(ids) + " snapshot(s); run 'dfs gc' to free their space");
            }
            return 0;
        }
    }

    @Command(name = "gc", mixinStandardHelpOptions = true,
            description = "Free space: delete chunks that no file, snapshot or catalog backup needs any more "
                    + "(only ones untouched for the grace period).")
    static final class Gc extends ClientOptions implements Callable<Integer> {
        @Option(names = "--dry-run", description = "Only count what would be freed.") boolean dryRun;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.protocol.GcResponse r = new com.leo.dfss.client.StatusClient(toConfig()).collectGarbage(dryRun);
            System.out.println(r.message());
            return r.ran() ? 0 : 3; // 3: declined for now (e.g. just after a coordinator change); safe to retry later
        }
    }

    @Command(name = "check", mixinStandardHelpOptions = true,
            description = "Check every file and snapshot is fully readable; --read-data also downloads and verifies "
                    + "every chunk of one snapshot.")
    static final class Check extends SnapshotCommand implements Callable<Integer> {
        @Option(names = "--read-data", paramLabel = "SNAPSHOT",
                description = "Also read back and verify every chunk of this snapshot (ID, first characters, or 'latest').")
        String readData;

        @Override
        public Integer call() throws Exception {
            com.leo.dfss.protocol.CheckResponse r = new com.leo.dfss.client.StatusClient(toConfig()).check();
            System.out.printf("%d file(s), %d snapshot(s): %d damaged file(s), %d damaged snapshot(s), %d chunk(s) with no copy%n",
                    r.files(), r.snapshots(), r.damagedFilesTotal(), r.damagedSnapshotsTotal(), r.unavailableChunks());
            for (String id : r.damagedFiles()) System.out.println("damaged file " + id);
            for (String id : r.damagedSnapshots()) System.out.println("damaged snapshot " + id);
            if (r.damagedFilesTotal() + r.damagedSnapshotsTotal() > r.damagedFiles().size() + r.damagedSnapshots().size()) {
                System.out.println("(only the first " + com.leo.dfss.protocol.CheckResponse.LISTED + " of each are listed)");
            }
            boolean bad = r.damagedFilesTotal() > 0 || r.damagedSnapshotsTotal() > 0;
            if (readData != null) {
                com.leo.dfss.client.SnapshotClient client = new com.leo.dfss.client.SnapshotClient(keyedConfig());
                com.leo.dfss.client.SnapshotClient.VerifyResult v = client.verifyData(client.resolve(readData));
                System.out.printf("Read back %d file(s), %d chunk(s), %,d bytes: %d problem(s)%n",
                        v.files(), v.chunks(), v.bytes(), v.problems().size());
                v.problems().forEach(p -> System.out.println("problem: " + p));
                bad |= !v.problems().isEmpty();
            }
            return bad ? 2 : 0;
        }
    }

    @Command(name = "invite", mixinStandardHelpOptions = true,
            description = "Write an invite file for a new machine (e.g. onto a USB stick): the cluster token and "
                    + "coordinator addresses, sealed with a passphrase you choose. Never includes your data key.")
    static final class Invite extends ClientOptions implements Callable<Integer> {

        @Option(names = "--out", required = true, description = "Invite file to write (never overwritten).")
        Path out;

        @Option(names = "--valid-days", defaultValue = "7", description = "Days until it expires (default ${DEFAULT-VALUE}).")
        int validDays;

        @Option(names = "--invite-passphrase-file", description = "Read the invite's passphrase from this file "
                + "instead of asking.")
        Path invitePassphraseFile;

        @Override
        public Integer call() throws Exception {
            if (clusterTokenFile == null) throw new IllegalArgumentException("--cluster-token-file is required");
            if (validDays < 1 || validDays > 365) throw new IllegalArgumentException("--valid-days must be 1 to 365");
            List<String> coordinators = coordinatorList(coordinator).stream().map(Object::toString).toList();
            char[] passphrase = readPassphrase("Passphrase for the invite, at least 12 characters (you'll type it on "
                    + "the new machine)", true, invitePassphraseFile, "DFS_INVITE_PASSPHRASE");
            if (passphrase.length < com.leo.dfss.crypto.InviteFile.MIN_PASSPHRASE_CHARS) {
                java.util.Arrays.fill(passphrase, ' ');
                throw new IllegalArgumentException("The invite's passphrase must be at least "
                        + com.leo.dfss.crypto.InviteFile.MIN_PASSPHRASE_CHARS + " characters: a lost invite can be "
                        + "attacked offline, and it carries the cluster token");
            }
            try {
                com.leo.dfss.crypto.InviteFile.create(out, new com.leo.dfss.crypto.InviteFile.Invite(
                                com.leo.dfss.crypto.ClusterToken.load(clusterTokenFile), coordinators,
                                System.currentTimeMillis() + validDays * 86_400_000L),
                        passphrase, com.leo.dfss.crypto.KeyFile.Argon2Settings.DEFAULT);
            } finally {
                java.util.Arrays.fill(passphrase, ' ');
            }
            System.err.println("Invite written to " + out + " (valid for " + validDays + " day(s)). On the new machine: "
                    + "dfs join " + out.getFileName());
            return 0;
        }
    }

    @Command(name = "join", mixinStandardHelpOptions = true,
            description = "Set this machine up from an invite: as a storage node (with a service file) or as a "
                    + "client that backs up and restores.")
    static final class Join implements Callable<Integer> {

        @Parameters(paramLabel = "INVITE", description = "The invite file from 'dfs invite'.")
        Path invite;

        @Option(names = "--role", defaultValue = "node", description = "node or client (default ${DEFAULT-VALUE}).")
        String role;

        @Option(names = "--config-dir", description = "Where to write settings (default /etc/dfs as root, "
                + "else ~/.config/dfs).")
        Path configDir;

        @Option(names = "--data-dir", description = "node: where to store chunks.") Path dataDir;
        @Option(names = "--port", description = "node: port for chunk traffic.") Integer port;
        @Option(names = "--failure-domain", description = "node: what it fails together with (default: host name).")
        String failureDomain;
        @Option(names = "--advertise-host", description = "node: the address others should use to reach it.")
        String advertiseHost;
        @Option(names = "--install-service", description = "node, on Linux as root: install and start the service now.")
        boolean installService;
        @Option(names = "--invite-passphrase-file", description = "Read the invite's passphrase from this file.")
        Path invitePassphraseFile;

        @Override
        public Integer call() throws Exception {
            if ("coordinator".equals(role)) {
                throw new IllegalArgumentException("Coordinators are listed when they start (--coordinators), so one "
                        + "can't join on its own yet: restart every coordinator with the new list (see the README)");
            }
            com.leo.dfss.deploy.Joiner.Role r = switch (role) {
                case "node" -> com.leo.dfss.deploy.Joiner.Role.NODE;
                case "client" -> com.leo.dfss.deploy.Joiner.Role.CLIENT;
                default -> throw new IllegalArgumentException("--role must be node or client");
            };
            Path dir = configDir != null ? configDir : "root".equals(System.getProperty("user.name"))
                    ? Path.of("/etc/dfs") : Path.of(System.getProperty("user.home"), ".config", "dfs");
            char[] passphrase = readPassphrase("Passphrase for " + invite, false, invitePassphraseFile, "DFS_INVITE_PASSPHRASE");
            com.leo.dfss.crypto.InviteFile.Invite inv;
            try {
                inv = com.leo.dfss.crypto.InviteFile.open(invite, passphrase);
            } catch (com.leo.dfss.crypto.KeyFile.WrongPassphraseException e) {
                throw new IllegalArgumentException("Wrong passphrase for " + invite);
            } finally {
                java.util.Arrays.fill(passphrase, ' ');
            }
            com.leo.dfss.deploy.Joiner.Result result = com.leo.dfss.deploy.Joiner.join(inv,
                    new com.leo.dfss.deploy.Joiner.Request(r, dir, dataDir, port, failureDomain, advertiseHost,
                            com.leo.dfss.deploy.Joiner.launchCommand()));
            System.err.println("Joined: the cluster's leader is " + result.leader() + ". Settings: " + result.settingsFile());
            if (result.serviceFile() != null) {
                if (installService) {
                    com.leo.dfss.deploy.Joiner.installService(result.serviceFile());
                    System.err.println("The storage node service is installed and running.");
                } else {
                    System.err.println("Start the node with: DFS_CONFIG_FILE=" + result.nodeSettingsFile() + " dfs node");
                    System.err.println("Or, on Linux as root, install it as a service: cp " + result.serviceFile()
                            + " /etc/systemd/system/ && systemctl enable --now dfs-node");
                }
            } else {
                System.err.println("This machine can now back up and restore (copy your key file here too, or "
                        + "recreate it from your recovery key). Commands read " + result.settingsFile()
                        + (dir.equals(Path.of(System.getProperty("user.home"), ".config", "dfs")) || dir.equals(Path.of("/etc/dfs"))
                        ? " automatically." : " when DFS_CONFIG_FILE points at it."));
            }
            return 0;
        }
    }

    @Command(name = "dashboard", mixinStandardHelpOptions = true,
            description = "Show the cluster in a web page on this machine (read-only; only this machine can open it).")
    static final class DashboardCmd extends ClientOptions implements Callable<Integer> {

        @Option(names = "--port", description = "Local port for the page (default ${DEFAULT-VALUE}; env DFS_DASHBOARD_PORT).",
                defaultValue = "${env:DFS_DASHBOARD_PORT:-9800}")
        int port;

        @Option(names = "--refresh-ms", description = "How often to read the cluster, in ms "
                + "(default ${DEFAULT-VALUE}; env DFS_DASHBOARD_REFRESH_MS).",
                defaultValue = "${env:DFS_DASHBOARD_REFRESH_MS:-2000}")
        long refreshMs;

        @Override
        public Integer call() throws Exception {
            if (refreshMs < 250) throw new IllegalArgumentException("--refresh-ms must be at least 250");
            try (com.leo.dfss.dashboard.Dashboard d = com.leo.dfss.dashboard.Dashboard.start(toConfig(), port, refreshMs)) {
                System.err.println("Dashboard: " + d.url() + "\n  (only this address opens it, and only on this machine; "
                        + "Ctrl-C to stop)");
                System.out.println(d.url());
                Thread.currentThread().join(); // until Ctrl-C
            }
            return 0;
        }
    }

    @Command(name = "status", mixinStandardHelpOptions = true,
            description = "Show hosts and replication health.")
    static final class Status extends ClientOptions implements Callable<Integer> {

        @Option(names = "--json", description = "Print machine-readable JSON.")
        boolean json;

        @Override
        public Integer call() throws Exception {
            StatusResponse s = new StatusClient(toConfig()).fetch();
            if (json) {
                System.out.println(new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(s));
                return 0;
            }
            System.out.printf("%-6s %-20s %-22s %-20s %8s %10s%n", "STATE", "NODE", "ADDRESS", "DOMAIN", "CHUNKS", "FREE");
            for (StatusResponse.NodeStatus n : s.nodes()) {
                System.out.printf("%-6s %-20s %-22s %-20s %8d %10s%n", n.state(), shorten(n.nodeId(), 20),
                        n.host() + ":" + n.port(), shorten(n.failureDomain(), 20), n.chunks(), human(n.freeBytes()));
            }
            System.out.println();
            System.out.printf("Chunks: %d total, %d healthy, %d under-replicated, %d unavailable%n",
                    s.chunks(), s.healthy(), s.underReplicated(), s.unavailable());
            System.out.printf("Activity: %d in progress; %d repairs, %d rebalancing moves, %d surplus copies removed, %d timed out%n",
                    s.tasksInFlight(), s.repairsCompleted(), s.movesCompleted(), s.surplusRemoved(), s.tasksAbandoned());
            if (s.catalogBackupWarning() != null) {
                System.out.println("WARNING: " + s.catalogBackupWarning()
                        + " (until this is fixed, the catalog can't be rebuilt if every coordinator is lost)");
            }
            return s.unavailable() > 0 ? 2 : 0; // non-zero lets scripts alert on unreadable data
        }

        private static String shorten(String s, int max) {
            return s.length() <= max ? s : s.substring(0, max - 1) + "…";
        }

        private static String human(long bytes) {
            String[] units = {"B", "KiB", "MiB", "GiB", "TiB"};
            double v = bytes;
            int u = 0;
            while (v >= 1024 && u < units.length - 1) {
                v /= 1024;
                u++;
            }
            return String.format("%.1f %s", v, units[u]);
        }
    }
}
