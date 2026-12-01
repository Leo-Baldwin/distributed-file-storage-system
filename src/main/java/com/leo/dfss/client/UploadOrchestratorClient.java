package com.leo.dfss.client;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.protocol.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Client-side upload orchestrator.
 *
 * 1. FILES_INIT_REQUEST: the Coordinator creates a file record and picks target nodes,
 *    one per failure domain.
 * 2. The file is split into fixed-size chunks; each is hashed (SHA-256) and written to every
 *    target in parallel. Nodes verify the hash and store each distinct chunk only once.
 * 3. FILES_COMMIT with the ordered chunk hashes: the Coordinator checks every chunk is held by a
 *    node, then marks the file COMPLETE.
 *
 * Progress goes to stderr; {@link #main} prints only the file ID to stdout.
 */
public class UploadOrchestratorClient {

    // Nodes report new chunks within ~100 ms, so a commit can briefly race them. Allow longer for
    // the case where the Coordinator restarted mid-upload and nodes are re-sending inventories.
    private static final long COMMIT_RETRY_TIMEOUT_MS = 60_000;

    private final ClientConfig config;

    public UploadOrchestratorClient(ClientConfig config) {
        this.config = config;
    }

    /** Uses a Coordinator on localhost at the default port, with the default chunk size. */
    public UploadOrchestratorClient() {
        this(ClientConfig.defaults());
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: UploadOrchestratorClient <filePath>");
            return;
        }
        System.out.println(new UploadOrchestratorClient().uploadFile(Path.of(args[0])));
    }

    /**
     * Uploads a file with the cluster's default number of copies.
     *
     * @return the new file's ID
     */
    public String uploadFile(Path filePath) {
        return uploadFile(filePath, 0);
    }

    /**
     * Performs a full upload workflow for the given file.
     *
     * @param copies how many copies the cluster should keep (0 for the cluster default)
     * @return the new file's ID
     */
    public String uploadFile(Path filePath, int copies) {
        return uploadFile(filePath, copies, 0, 0);
    }

    /**
     * Uploads a file with erasure coding: each chunk is split into {@code dataShards} pieces plus
     * {@code parityShards} parity pieces, each stored on a different machine. Any
     * {@code dataShards} of them rebuild the chunk.
     *
     * @return the new file's ID
     */
    public String uploadErasureCoded(Path filePath, int dataShards, int parityShards) {
        return uploadFile(filePath, 0, dataShards, parityShards);
    }

    private String uploadFile(Path filePath, int copies, int dataShards, int parityShards) {
        long fileSize;
        String fileName;
        try {
            fileSize = Files.size(filePath);
            fileName = filePath.getFileName().toString();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read file metadata", e);
        }

        // With keys, the Coordinator and nodes only ever see the encrypted name and encrypted chunks
        com.leo.dfss.crypto.ChunkCipher cipher = config.keys() == null ? null : new com.leo.dfss.crypto.ChunkCipher(config.keys());
        String storedName = cipher == null ? fileName : cipher.encryptName(fileName);

        FilesInitResponse init;
        try {
            init = CoordinatorClient.call(config, "FILES_INIT_REQUEST",
                    new FilesInitRequest(storedName, fileSize, config.chunkSizeBytes(), copies, dataShards, parityShards,
                            cipher != null), null,
                    "FILES_INIT_RESPONSE", FilesInitResponse.class).value();
        } catch (IOException e) {
            throw new RuntimeException("Failed to start upload with Coordinator: " + e.getMessage(), e);
        }

        System.err.println("Uploading " + fileName + " (" + fileSize + " bytes, " + init.totalChunks()
                + " chunk(s)) to " + init.uploadTargets());
        if (init.warning() != null) {
            System.err.println("WARNING: " + init.warning());
        }

        List<String> hashes = init.dataShards() > 0 ? uploadStripes(filePath, init, cipher) : uploadChunks(filePath, init, cipher);
        // Our own tag over everything the Coordinator will store about this file, checked on download
        String manifestMac = cipher == null ? null : cipher.manifestMac(init.fileId(), storedName, fileSize,
                init.chunkSizeBytes(), init.dataShards(), init.parityShards(), hashes);
        commit(init.fileId(), hashes, manifestMac);
        return init.fileId();
    }

    /**
     * Uploads every chunk to all targets, in parallel across targets, over one connection each.
     * Strict acknowledgement: every target must ACK a chunk before moving on.
     *
     * @return the file's chunk hashes, in order
     */
    private List<String> uploadChunks(Path filePath, FilesInitResponse init, com.leo.dfss.crypto.ChunkCipher cipher) {
        List<NodeEndpoint> targets = init.uploadTargets();
        if (targets == null || targets.isEmpty()) {
            throw new IllegalStateException("Coordinator returned no upload targets");
        }

        int chunkSizeBytes = init.chunkSizeBytes();
        List<String> hashes = new ArrayList<>(init.totalChunks());
        List<NodeSession> sessions = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(targets.size());
        try (var in = Files.newInputStream(filePath)) {
            for (NodeEndpoint target : targets) {
                sessions.add(NodeSession.open(target.host(), target.port(), config.clusterToken()));
            }

            byte[] buffer = new byte[chunkSizeBytes];
            while (true) {
                // readNBytes fills the whole buffer unless EOF is reached, so chunk boundaries
                // always match the Coordinator's plan (a plain read() may return short reads)
                int bytesRead = in.readNBytes(buffer, 0, chunkSizeBytes);
                if (bytesRead == 0) {
                    break; // EOF
                }

                byte[] plain = Arrays.copyOf(buffer, bytesRead);
                // Encrypt first: the stored bytes, and so the hash nodes address them by, are ciphertext
                byte[] chunk = cipher == null ? plain : cipher.encryptChunk(plain);
                String hash = ChunkHashes.sha256Hex(chunk);

                List<Future<?>> writes = new ArrayList<>();
                for (NodeSession session : sessions) {
                    writes.add(pool.submit(() -> {
                        session.uploadChunk(hash, chunk);
                        return null;
                    }));
                }
                for (Future<?> write : writes) {
                    write.get();
                }
                hashes.add(hash);
            }

            if (hashes.size() != init.totalChunks()) {
                throw new IllegalStateException("File changed during upload: read " + hashes.size()
                        + " chunks, expected " + init.totalChunks());
            }

        } catch (ExecutionException e) {
            throw new RuntimeException("Failed during chunk uploads: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Upload interrupted", e);
        } catch (IOException e) {
            throw new RuntimeException("Failed during chunk uploads: " + e.getMessage(), e);
        } finally {
            pool.shutdownNow();
            sessions.forEach(NodeSession::close);
        }
        return hashes;
    }

    /**
     * Erasure-coded upload: each chunk is encoded into k + m shards and shard i is written to
     * target i (each on a different machine), in parallel.
     *
     * @return per chunk: the chunk's hash, then its k + m shard hashes
     */
    private List<String> uploadStripes(Path filePath, FilesInitResponse init, com.leo.dfss.crypto.ChunkCipher cipher) {
        List<NodeEndpoint> targets = init.uploadTargets();
        com.leo.dfss.common.ReedSolomon rs = new com.leo.dfss.common.ReedSolomon(init.dataShards(), init.parityShards());
        if (targets == null || targets.size() != rs.totalShards()) {
            throw new IllegalStateException("Coordinator returned " + (targets == null ? 0 : targets.size())
                    + " targets for " + rs.totalShards() + " shards");
        }

        int chunkSizeBytes = init.chunkSizeBytes();
        List<String> hashes = new ArrayList<>();
        List<NodeSession> sessions = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(targets.size());
        try (var in = Files.newInputStream(filePath)) {
            for (NodeEndpoint target : targets) {
                sessions.add(NodeSession.open(target.host(), target.port(), config.clusterToken()));
            }
            byte[] buffer = new byte[chunkSizeBytes];
            int chunks = 0;
            while (true) {
                int bytesRead = in.readNBytes(buffer, 0, chunkSizeBytes);
                if (bytesRead == 0) {
                    break;
                }
                byte[] plain = Arrays.copyOf(buffer, bytesRead);
                byte[] chunk = cipher == null ? plain : cipher.encryptChunk(plain); // erasure-code the ciphertext
                byte[][] shards = rs.encode(chunk);
                hashes.add(ChunkHashes.sha256Hex(chunk));

                List<Future<?>> writes = new ArrayList<>();
                for (int i = 0; i < shards.length; i++) {
                    byte[] shard = shards[i];
                    String shardHash = ChunkHashes.sha256Hex(shard);
                    hashes.add(shardHash);
                    NodeSession session = sessions.get(i);
                    writes.add(pool.submit(() -> {
                        session.uploadChunk(shardHash, shard);
                        return null;
                    }));
                }
                for (Future<?> write : writes) {
                    write.get();
                }
                chunks++;
            }
            if (chunks != init.totalChunks()) {
                throw new IllegalStateException("File changed during upload: read " + chunks
                        + " chunks, expected " + init.totalChunks());
            }
        } catch (ExecutionException e) {
            throw new RuntimeException("Failed during shard uploads: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Upload interrupted", e);
        } catch (IOException e) {
            throw new RuntimeException("Failed during shard uploads: " + e.getMessage(), e);
        } finally {
            pool.shutdownNow();
            sessions.forEach(NodeSession::close);
        }
        return hashes;
    }

    /**
     * Commits the file. Retries while the Coordinator reports MISSING_CHUNKS, which only means the
     * nodes haven't finished reporting chunks they just stored.
     */
    private void commit(String fileId, List<String> hashes, String manifestMac) {
        long deadline = System.currentTimeMillis() + COMMIT_RETRY_TIMEOUT_MS;
        long backoffMs = 50;
        try {
            while (true) {
                // Each attempt finds the current leader; a commit retried after a failover is
                // answered OK if the first attempt took effect
                FilesCommitAck ack = CoordinatorClient.call(config, "FILES_COMMIT", new FilesCommitRequest(fileId, manifestMac),
                        ChunkHashes.pack(hashes), "FILES_COMMIT_ACK", FilesCommitAck.class).value();
                if ("OK".equals(ack.status())) {
                    System.err.println("Committed " + fileId);
                    return;
                }
                if (!"MISSING_CHUNKS".equals(ack.status()) || System.currentTimeMillis() > deadline) {
                    throw new RuntimeException("Commit failed: " + ack.message());
                }
                Thread.sleep(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 1_000);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to commit upload with Coordinator: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Commit interrupted", e);
        }
    }
}
