package com.leo.dfss.client;

import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.protocol.ChunkPlacements;
import com.leo.dfss.protocol.FilesGetRequest;
import com.leo.dfss.protocol.FilesGetResponse;
import com.leo.dfss.protocol.NodeEndpoint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client-side download orchestrator.
 *
 * 1. FILES_GET_REQUEST: the Coordinator returns the file's metadata and, for every chunk, the
 *    nodes currently holding it.
 * 2. Each chunk is fetched from one of its holders and verified against its hash. A node that
 *    fails or returns bad data is skipped and the next holder is tried.
 * 3. Chunks are written in order to a temporary file, which is moved into place only once the
 *    whole file has arrived.
 */
public class DownloadOrchestratorClient {

    // How long to wait for nodes to report chunks before failing a download
    private static final long HOLDER_WAIT_MS = 30_000;

    private final ClientConfig config;
    private final boolean allowUnencrypted;

    public DownloadOrchestratorClient(ClientConfig config) {
        this(config, false);
    }

    /**
     * @param allowUnencrypted with keys configured, also accept files that were stored unencrypted.
     *                         Off by default: otherwise someone able to tamper with metadata could
     *                         substitute a planted unencrypted file for one of yours.
     */
    public DownloadOrchestratorClient(ClientConfig config, boolean allowUnencrypted) {
        this.config = config;
        this.allowUnencrypted = allowUnencrypted;
    }

    /** Uses a Coordinator on localhost at the default port. */
    public DownloadOrchestratorClient() {
        this(ClientConfig.defaults());
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("Usage: DownloadOrchestratorClient <fileId> <outputDir>");
            return;
        }
        new DownloadOrchestratorClient().downloadFile(args[0], Path.of(args[1]));
    }

    /**
     * Downloads a file into {@code outputDir}, under the name it was uploaded with.
     *
     * @return the path of the downloaded file
     */
    public Path downloadFile(String fileId, Path outputDir) throws IOException {
        FilesGetResponse info;
        List<ChunkPlacements.Placement> placements;

        // If some chunk has no known holder, nodes may still be re-sending their inventories (e.g.
        // just after a Coordinator restart), so wait briefly and ask again before giving up
        long deadline = System.currentTimeMillis() + HOLDER_WAIT_MS;
        while (true) {
            {
                CoordinatorClient.Reply<FilesGetResponse> reply = CoordinatorClient.call(config, "FILES_GET_REQUEST",
                        new FilesGetRequest(fileId), null, "FILES_GET_RESPONSE", FilesGetResponse.class);
                info = reply.value();
                List<NodeEndpoint> nodes = info.nodes() == null ? List.of() : info.nodes();
                placements = ChunkPlacements.decode(reply.body(), nodes.size());
            }
            int entriesPerChunk = 1 + info.dataShards() + info.parityShards();
            if (placements.size() != info.totalChunks() * (info.dataShards() > 0 ? entriesPerChunk : 1)) {
                throw new IOException("Coordinator listed " + placements.size() + " entries for "
                        + info.totalChunks() + " chunks");
            }
            long unheld = info.dataShards() > 0
                    ? unreadableStripes(placements, info.dataShards(), entriesPerChunk)
                    : placements.stream().filter(p -> p.nodeIndexes().length == 0).count();
            if (unheld == 0 || System.currentTimeMillis() > deadline) {
                break; // if chunks are still unheld, downloadChunk reports which one
            }
            System.err.println(unheld + " chunk(s) have no available copy yet; waiting for nodes...");
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for nodes", e);
            }
        }

        com.leo.dfss.crypto.ChunkCipher cipher = null;
        String name = info.filename();
        if (!info.encrypted() && config.keys() != null && !allowUnencrypted) {
            throw new IOException("This file was stored without encryption, so its integrity can't be verified "
                    + "with your key; download it with --allow-unencrypted if you expect that");
        }
        if (info.encrypted()) {
            if (config.keys() == null) {
                throw new IOException("This file is encrypted; a key is required to download it");
            }
            cipher = new com.leo.dfss.crypto.ChunkCipher(config.keys());
            try {
                name = cipher.decryptName(info.filename());
            } catch (com.leo.dfss.crypto.ChunkCipher.DecryptionException e) {
                throw new IOException("Can't decrypt this file with your key (" + e.getMessage() + ")", e);
            }
            // Check our own tag over the metadata before fetching anything: catches reordered or
            // spliced chunks and swapped names, which per-chunk decryption alone would accept
            List<String> hashes = placements.stream().map(ChunkPlacements.Placement::hash).toList();
            if (!cipher.verifyManifest(info.manifestMac(), info.fileId(), info.filename(), info.totalSizeBytes(),
                    info.chunkSizeBytes(), info.dataShards(), info.parityShards(), hashes)) {
                throw new IOException("This file's metadata failed verification (it may have been tampered with)");
            }
        }

        System.err.println("Downloading " + name + " (" + info.totalSizeBytes() + " bytes, "
                + info.totalChunks() + " chunk(s))");

        Files.createDirectories(outputDir);
        Path outputPath = outputDir.resolve(safeFileName(name));

        // Write to a temporary file, then move it into place, so a failed download never leaves a
        // truncated file under the real name
        Path tempPath = Files.createTempFile(outputDir, ".dfs-download-", ".part");
        Map<NodeEndpoint, NodeSession> sessions = new HashMap<>();
        Set<NodeEndpoint> failed = new HashSet<>();
        try {
            try (var out = Files.newOutputStream(tempPath)) {
                if (info.dataShards() > 0) {
                    com.leo.dfss.common.ReedSolomon rs =
                            new com.leo.dfss.common.ReedSolomon(info.dataShards(), info.parityShards());
                    int perChunk = 1 + rs.totalShards();
                    for (int c = 0; c < info.totalChunks(); c++) {
                        int plainLen = (int) Math.min(info.chunkSizeBytes(), info.totalSizeBytes() - (long) c * info.chunkSizeBytes());
                        int storedLen = plainLen + (cipher == null ? 0 : com.leo.dfss.crypto.ChunkCipher.OVERHEAD);
                        out.write(decrypt(cipher, decodeChunk(placements.subList(c * perChunk, (c + 1) * perChunk), rs,
                                storedLen, info.nodes(), sessions, failed)));
                    }
                } else {
                    for (ChunkPlacements.Placement p : placements) {
                        out.write(decrypt(cipher, downloadChunk(p, info.nodes(), sessions, failed)));
                    }
                }
            }
            if (Files.size(tempPath) != info.totalSizeBytes()) {
                throw new IOException("Downloaded " + Files.size(tempPath) + " bytes, expected " + info.totalSizeBytes());
            }
            Files.move(tempPath, outputPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tempPath);
            throw e instanceof IOException io ? io : new IOException("Failed to reconstruct file: " + e.getMessage(), e);
        } finally {
            sessions.values().forEach(NodeSession::close);
        }

        System.err.println("Download complete: " + outputPath.toAbsolutePath());
        return outputPath;
    }

    /**
     * Decrypts a downloaded chunk (already verified against its hash). GCM authentication fails
     * on a wrong key or modified data, so wrong bytes are never written out.
     */
    private static byte[] decrypt(com.leo.dfss.crypto.ChunkCipher cipher, byte[] stored) throws IOException {
        if (cipher == null) {
            return stored;
        }
        try {
            return cipher.decryptChunk(stored);
        } catch (com.leo.dfss.crypto.ChunkCipher.DecryptionException e) {
            throw new IOException("Can't decrypt a chunk (" + e.getMessage() + ")", e);
        }
    }

    /** @return how many stripes have fewer than k shards with a known holder */
    private static long unreadableStripes(List<ChunkPlacements.Placement> placements, int k, int perChunk) {
        long unreadable = 0;
        for (int c = 0; c < placements.size(); c += perChunk) {
            int held = 0;
            for (int s = c + 1; s < c + perChunk; s++) {
                if (placements.get(s).nodeIndexes().length > 0) held++;
            }
            if (held < k) unreadable++;
        }
        return unreadable;
    }

    /**
     * Fetches an erasure-coded chunk: data shards first (if they all arrive, no decoding is
     * needed), then parity shards until k good shards are in hand, then decodes. Every shard is
     * verified against its hash, and the decoded chunk against the chunk's own hash.
     *
     * @param group the chunk's entry (its hash) followed by its k + m shard entries
     */
    private byte[] decodeChunk(List<ChunkPlacements.Placement> group, com.leo.dfss.common.ReedSolomon rs,
                               int chunkLen, List<NodeEndpoint> nodes,
                               Map<NodeEndpoint, NodeSession> sessions, Set<NodeEndpoint> failed) throws IOException {
        String chunkHash = group.get(0).hash();
        byte[][] shards = new byte[rs.totalShards()][];
        int have = 0;
        for (int i = 0; i < rs.totalShards() && have < rs.dataShards(); i++) {
            try {
                byte[] shard = downloadChunk(group.get(1 + i), nodes, sessions, failed);
                if (shard.length != rs.shardSize(chunkLen)) {
                    // A stripe that doesn't fit this chunk (e.g. written by a buggy client); never decode with it
                    throw new IOException("shard has " + shard.length + " bytes, expected " + rs.shardSize(chunkLen));
                }
                shards[i] = shard;
                have++;
            } catch (IOException e) {
                System.err.println("Shard " + i + " of chunk " + chunkHash + " unavailable; using parity");
            }
        }
        if (have < rs.dataShards()) {
            throw new IOException("Only " + have + " of the " + rs.dataShards()
                    + " shards needed for chunk " + chunkHash + " are available");
        }
        boolean dataComplete = true;
        for (int i = 0; i < rs.dataShards(); i++) {
            dataComplete &= shards[i] != null;
        }
        if (!dataComplete) {
            rs.reconstruct(shards);
        }
        byte[] chunk = rs.join(shards, chunkLen);
        if (!com.leo.dfss.common.ChunkHashes.sha256Hex(chunk).equals(chunkHash)) {
            throw new IOException("Decoded chunk failed its integrity check: " + chunkHash);
        }
        return chunk;
    }

    /**
     * Fetches one chunk from any node holding it, reusing one session per node.
     * - A node whose connection fails is skipped for the rest of this download.
     * - A node that is reachable but has a bad or missing copy of this chunk is only skipped for
     *   this chunk: its other chunks may be the only good copies.
     */
    private byte[] downloadChunk(ChunkPlacements.Placement placement, List<NodeEndpoint> nodes,
                                 Map<NodeEndpoint, NodeSession> sessions, Set<NodeEndpoint> failed)
            throws IOException {
        IOException lastError = null;
        for (int index : placement.nodeIndexes()) {
            NodeEndpoint node = nodes.get(index);
            if (failed.contains(node)) {
                continue;
            }
            try {
                NodeSession session = sessions.get(node);
                if (session == null) {
                    session = NodeSession.open(node.host(), node.port(), config.clusterToken());
                    sessions.put(node, session);
                }
                return session.downloadChunk(placement.hash());
            } catch (NodeSession.BadChunkException e) {
                lastError = e;
                System.err.println("Chunk " + placement.hash() + ": " + e.getMessage() + ", trying another copy...");
            } catch (IOException e) {
                lastError = e;
                failed.add(node);
                NodeSession broken = sessions.remove(node);
                if (broken != null) broken.close();
                System.err.println("Node " + node + " failed (" + e.getMessage() + "), using other copies");
            }
        }
        throw new IOException("No available copy of chunk " + placement.hash()
                + (lastError == null ? " (no node holding it is up)" : ""), lastError);
    }

    /**
     * The filename comes from whoever uploaded the file, so never let it choose a path:
     * it must be a single plain name with no directory parts.
     */
    static String safeFileName(String name) {
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Refusing unsafe file name from server: " + name);
        }
        return name;
    }
}
