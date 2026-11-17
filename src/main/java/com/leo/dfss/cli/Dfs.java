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
                Dfs.Coordinator.class,
                Dfs.Node.class,
                Dfs.Put.class,
                Dfs.Get.class,
                Dfs.Status.class,
                CommandLine.HelpCommand.class
        })
public final class Dfs {

    public static void main(String[] args) {
        System.exit(run(args));
    }

    /** Runs the CLI and returns the exit code (separate from main so it can be tested). */
    public static int run(String... args) {
        return new CommandLine(new Dfs())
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

    /** "host:port" parsing shared by the commands that talk to a Coordinator. */
    static final class CoordinatorAddress {
        final String host;
        final int port;

        CoordinatorAddress(String value) {
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon == value.length() - 1) {
                throw new CommandLine.TypeConversionException("expected HOST:PORT but was '" + value + "'");
            }
            this.host = value.substring(0, colon);
            try {
                this.port = Integer.parseInt(value.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new CommandLine.TypeConversionException("invalid port in '" + value + "'");
            }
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

        @Option(names = "--lost-after-minutes",
                description = "How long a node may be down before its copies are recreated elsewhere "
                        + "(env DFS_LOST_AFTER_MINUTES, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_LOST_AFTER_MINUTES:-10}")
        long lostAfterMinutes;

        @Override
        public Integer call() {
            new CoordinatorServer(new CoordinatorConfig(port, dataDir, replicationFactor,
                    CoordinatorConfig.DEFAULT_HEARTBEAT_TIMEOUT_MS,
                    CoordinatorConfig.DEFAULT_SWEEP_INTERVAL_MS,
                    lostAfterMinutes * 60_000,
                    CoordinatorConfig.DEFAULT_REPAIR_INTERVAL_MS,
                    CoordinatorConfig.DEFAULT_TASK_TTL_MS)).start();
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
                description = "Coordinator address (env DFS_COORDINATOR, default ${DEFAULT-VALUE}).",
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
        public Integer call() {
            CoordinatorAddress c = new CoordinatorAddress(coordinator);
            new NodeServer(new NodeConfig(port, dataDir, advertiseHost, c.host, c.port, failureDomain,
                    NodeConfig.DEFAULT_HEARTBEAT_INTERVAL_MS, (long) (scrubIntervalHours * 3_600_000),
                    NodeConfig.DEFAULT_SCRUB_BYTES_PER_SECOND, (long) (quotaGb * 1_000_000_000L))).start();
            return 0;
        }
    }

    /** Options shared by the client commands. */
    static class ClientOptions {
        @Option(names = "--coordinator", paramLabel = "HOST:PORT",
                description = "Coordinator address (env DFS_COORDINATOR, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_COORDINATOR:-localhost:9000}")
        String coordinator;

        @Option(names = "--chunk-size-kib",
                description = "Chunk size in KiB for uploads (env DFS_CHUNK_SIZE_KIB, default ${DEFAULT-VALUE}).",
                defaultValue = "${env:DFS_CHUNK_SIZE_KIB:-4096}")
        int chunkSizeKib;

        ClientConfig toConfig() {
            CoordinatorAddress c = new CoordinatorAddress(coordinator);
            return new ClientConfig(c.host, c.port, Math.multiplyExact(chunkSizeKib, 1024));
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
        public Integer call() {
            UploadOrchestratorClient client = new UploadOrchestratorClient(toConfig());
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

        @Override
        public Integer call() throws Exception {
            new DownloadOrchestratorClient(toConfig()).downloadFile(fileId, outputDir);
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
