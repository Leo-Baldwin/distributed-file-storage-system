package com.leo.dfss.client;

import com.google.gson.Gson;
import com.leo.dfss.backup.SnapshotManifest;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.common.ContentChunker;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.ChunkCipher;
import com.leo.dfss.protocol.NodeEndpoint;
import com.leo.dfss.protocol.SnapshotCommitAck;
import com.leo.dfss.protocol.SnapshotCommitRequest;
import com.leo.dfss.protocol.UploadTargetsRequest;
import com.leo.dfss.protocol.UploadTargetsResponse;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Backs up a folder as a snapshot.
 *
 * 1. Every file is cut into content-defined chunks, encrypted and hashed. A file whose size and
 *    modification time match the previous snapshot of the same folder isn't read again: its
 *    chunk list is reused.
 * 2. The coordinator says which chunks the cluster already holds; only the others are uploaded,
 *    straight to the nodes it picks (one per machine).
 * 3. The manifest (every entry, with its chunks) is compressed, encrypted and stored as chunks.
 * 4. The snapshot is committed: its encrypted label, authentication tag, manifest chunks and the
 *    data chunks it needs. Like a file commit, it is accepted once nodes report every chunk.
 *
 * Backups are always encrypted: this client needs the data key.
 */
public final class BackupClient {

    /** Upload new chunks in batches of up to this many bytes (memory held while asking what's new). */
    private static final long BATCH_BYTES = 32L * 1024 * 1024;
    private static final int BATCH_CHUNKS = 256;
    /** Manifest pieces: ordinary chunks of at most this size. */
    static final int MANIFEST_PIECE_BYTES = 4 * 1024 * 1024;
    private static final long COMMIT_RETRY_MS = 60_000;
    private static final Gson gson = new Gson();

    /** What a backup did. */
    /** @param skipped items that couldn't be read and are not in the snapshot */
    public record Result(String snapshotId, int files, int directories, int symlinks, int filesRead,
                         int chunksUploaded, long bytesUploaded, int chunksReused, int skipped) {
    }

    private final ClientConfig config;
    private final ChunkCipher cipher;
    private final byte[] chunkingSeed;

    public BackupClient(ClientConfig config) {
        if (config.keys() == null) {
            throw new IllegalArgumentException("Backups are always encrypted: a key file is required");
        }
        this.config = config;
        this.cipher = new ChunkCipher(config.keys());
        this.chunkingSeed = config.keys().chunkingSeed();
    }

    /**
     * @param folder what to back up
     * @param host   which machine this is (part of the snapshot's label)
     */
    public Result backup(Path folder, String host) throws IOException {
        Path root = folder.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException(folder + " is not a directory");
        }
        String labelPlain = SnapshotLabel.of(host, root.toString()).toJson();
        if (cipher.encryptName(labelPlain).length() > com.leo.dfss.meta.MetadataStore.MAX_LABEL_CHARS) {
            throw new IOException("The folder path is too long to label a snapshot with (" + root.toString().length()
                    + " characters)");
        }
        Map<String, SnapshotManifest.Entry> parent = previousEntries(host, root.toString());

        UploadTargetsResponse placement = CoordinatorClient.call(config, "UPLOAD_TARGETS_REQUEST",
                new UploadTargetsRequest(0), null, "UPLOAD_TARGETS_RESPONSE", UploadTargetsResponse.class).value();
        int copies = placement.copies();
        try (Uploader uploader = new Uploader(placement.targets())) {
            List<SnapshotManifest.Entry> entries = new ArrayList<>();
            int[] counts = new int[5]; // files, dirs, symlinks, files read, skipped
            Set<String> reusedPaths = new HashSet<>();

            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        entries.add(new SnapshotManifest.Entry(SnapshotManifest.Type.DIRECTORY, rel(root, dir),
                                mode(dir, 0755), attrs.lastModifiedTime().toMillis(), 0, List.of(), null));
                        counts[1]++;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String path = rel(root, file);
                    if (attrs.isSymbolicLink()) {
                        entries.add(new SnapshotManifest.Entry(SnapshotManifest.Type.SYMLINK, path, 0777,
                                attrs.lastModifiedTime().toMillis(), 0, List.of(), Files.readSymbolicLink(file).toString()));
                        counts[2]++;
                    } else if (attrs.isRegularFile()) {
                        long mtime = attrs.lastModifiedTime().toMillis();
                        SnapshotManifest.Entry before = parent.get(path);
                        if (before != null && before.type() == SnapshotManifest.Type.FILE
                                && before.size() == attrs.size() && before.modifiedEpochMs() == mtime) {
                            // Unchanged since the last snapshot: reuse its chunks without reading
                            entries.add(new SnapshotManifest.Entry(SnapshotManifest.Type.FILE, path, mode(file, 0644),
                                    mtime, before.size(), before.chunks(), null));
                            reusedPaths.add(path);
                        } else {
                            SnapshotManifest.Entry read = readFileOrSkip(root, file, mtime, uploader);
                            if (read == null) {
                                counts[4]++;
                                return FileVisitResult.CONTINUE;
                            }
                            entries.add(read);
                            counts[3]++;
                        }
                        counts[0]++;
                    } else {
                        System.err.println("Skipping " + path + " (not a regular file, directory or link)");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    System.err.println("Skipping " + file + " (" + e.getMessage() + ")");
                    counts[4]++;
                    return FileVisitResult.CONTINUE;
                }
            });
            uploader.flush();

            // Reused chunks must really still be in the cluster; re-read any file that lost some
            Set<String> reusedHashes = new LinkedHashSet<>();
            for (SnapshotManifest.Entry e : entries) {
                if (e.type() == SnapshotManifest.Type.FILE && reusedPaths.contains(e.path())) {
                    reusedHashes.addAll(e.chunks());
                }
            }
            Set<String> missing = uploader.absent(new ArrayList<>(reusedHashes));
            if (!missing.isEmpty()) {
                for (int i = 0; i < entries.size(); i++) {
                    SnapshotManifest.Entry e = entries.get(i);
                    if (e.type() == SnapshotManifest.Type.FILE && e.chunks().stream().anyMatch(missing::contains)) {
                        entries.set(i, readFile(root, root.resolve(e.path()), e.modifiedEpochMs(), uploader));
                        counts[3]++;
                    }
                }
                uploader.flush();
            }

            // Just before committing, ask again about every chunk the snapshot needs: this renews the
            // claims (a long backup's early ones may have expired), and any chunk that has gone
            // meanwhile is read and uploaded again
            for (int round = 0; round < 2; round++) {
                Set<String> all = new LinkedHashSet<>();
                for (SnapshotManifest.Entry e : entries) all.addAll(e.chunks());
                Set<String> gone = uploader.absent(new ArrayList<>(all));
                if (gone.isEmpty()) break;
                if (round == 1) throw new IOException(gone.size() + " chunk(s) keep disappearing; is garbage collection misconfigured?");
                uploader.forget(gone);
                for (int i = 0; i < entries.size(); i++) {
                    SnapshotManifest.Entry e = entries.get(i);
                    if (e.type() == SnapshotManifest.Type.FILE && e.chunks().stream().anyMatch(gone::contains)) {
                        SnapshotManifest.Entry again = readFileOrSkip(root, root.resolve(e.path()), e.modifiedEpochMs(), uploader);
                        if (again == null) {
                            entries.remove(i--);
                            counts[4]++;
                        } else {
                            entries.set(i, again);
                        }
                    }
                }
                uploader.flush();
            }

            LinkedHashSet<String> dataHashes = new LinkedHashSet<>();
            for (SnapshotManifest.Entry e : entries) dataHashes.addAll(e.chunks());

            // The manifest: compressed, encrypted, stored as chunks
            byte[] sealed = cipher.encryptChunk(new SnapshotManifest(entries).encode());
            List<String> manifestHashes = new ArrayList<>();
            for (int off = 0; off < sealed.length; off += MANIFEST_PIECE_BYTES) {
                byte[] piece = Arrays.copyOfRange(sealed, off, Math.min(sealed.length, off + MANIFEST_PIECE_BYTES));
                String h = ChunkHashes.sha256Hex(piece);
                manifestHashes.add(h);
                uploader.add(h, piece);
            }
            uploader.flush();

            if (manifestHashes.size() + dataHashes.size() > com.leo.dfss.meta.MetadataStore.MAX_SNAPSHOT_CHUNKS) {
                throw new IOException("This folder needs " + dataHashes.size() + " chunks; one snapshot can hold at most "
                        + com.leo.dfss.meta.MetadataStore.MAX_SNAPSHOT_CHUNKS + " (back up its subfolders separately)");
            }

            String id = UUID.randomUUID().toString();
            long created = System.currentTimeMillis();
            String label = cipher.encryptName(labelPlain);
            String mac = cipher.snapshotMac(id, created, label, copies, manifestHashes);
            commit(new SnapshotCommitRequest(id, created, label, mac, copies, manifestHashes.size(),
                            ChunkCipher.verifierOf(cipher.forgetProof(id))),
                    manifestHashes, new ArrayList<>(dataHashes));
            return new Result(id, counts[0], counts[1], counts[2], counts[3], uploader.uploaded, uploader.uploadedBytes,
                    dataHashes.size() - uploader.uploadedData, counts[4]);
        }
    }

    /** As {@link #readFile}, but a file that can't be read is reported and skipped (null). */
    private SnapshotManifest.Entry readFileOrSkip(Path root, Path file, long mtime, Uploader uploader) throws IOException {
        try {
            return readFile(root, file, mtime, uploader);
        } catch (java.nio.file.AccessDeniedException | java.nio.file.NoSuchFileException e) {
            System.err.println("Skipping " + rel(root, file) + " (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    /** Chunks, encrypts and queues one file. */
    private SnapshotManifest.Entry readFile(Path root, Path file, long mtime, Uploader uploader) throws IOException {
        List<String> chunks = new ArrayList<>();
        long size = 0;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            ContentChunker chunker = new ContentChunker(in, chunkingSeed, ContentChunker.Sizes.BACKUP);
            for (byte[] plain; (plain = chunker.next()) != null; ) {
                size += plain.length;
                byte[] sealed = cipher.encryptChunk(plain);
                String h = ChunkHashes.sha256Hex(sealed);
                chunks.add(h);
                uploader.addData(h, sealed);
            }
        }
        return new SnapshotManifest.Entry(SnapshotManifest.Type.FILE, rel(root, file), mode(file, 0644), mtime, size,
                chunks, null);
    }

    private void commit(SnapshotCommitRequest request, List<String> manifestHashes, List<String> dataHashes)
            throws IOException {
        List<String> all = new ArrayList<>(manifestHashes);
        all.addAll(dataHashes);
        byte[] body = ChunkHashes.pack(all);
        long deadline = System.currentTimeMillis() + COMMIT_RETRY_MS;
        long backoff = 50;
        while (true) {
            SnapshotCommitAck ack = CoordinatorClient.call(config, "SNAPSHOT_COMMIT", request, body,
                    "SNAPSHOT_COMMIT_ACK", SnapshotCommitAck.class).value();
            if ("OK".equals(ack.status())) {
                return;
            }
            if (!"MISSING_CHUNKS".equals(ack.status()) || System.currentTimeMillis() > deadline) {
                throw new IOException("Snapshot commit failed: " + ack.message());
            }
            try {
                Thread.sleep(backoff); // nodes are still reporting the chunks they just stored
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            backoff = Math.min(1_000, backoff * 2);
        }
    }

    /** The previous snapshot of this host and folder, by path (empty if none). */
    private Map<String, SnapshotManifest.Entry> previousEntries(String host, String folder) throws IOException {
        SnapshotClient snapshots = new SnapshotClient(config);
        SnapshotClient.Listed latest = null;
        for (SnapshotClient.Listed s : snapshots.list()) {
            if (s.label() != null && s.label().host().equals(host) && s.label().path().equals(folder)) {
                latest = s; // oldest first, so the last match is the newest
            }
        }
        Map<String, SnapshotManifest.Entry> byPath = new HashMap<>();
        if (latest != null) {
            for (SnapshotManifest.Entry e : snapshots.manifest(latest.snapshotId()).entries()) {
                byPath.put(e.path(), e);
            }
        }
        return byPath;
    }

    private static String rel(Path root, Path p) {
        StringBuilder sb = new StringBuilder();
        for (Path part : root.relativize(p)) {
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.toString();
    }

    /** POSIX permission bits, or {@code fallback} where the file system has none. */
    static int mode(Path p, int fallback) {
        try {
            int m = 0;
            for (PosixFilePermission perm : Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)) {
                m |= 1 << (8 - perm.ordinal()); // OWNER_READ(0) = 0400 ... OTHERS_EXECUTE(8) = 0001
            }
            return m;
        } catch (UnsupportedOperationException | IOException e) {
            return fallback;
        }
    }

    /** Uploads only chunks the cluster doesn't hold yet, to every target node in parallel. */
    private final class Uploader implements AutoCloseable {
        private final List<NodeEndpoint> targets;
        private final Map<NodeEndpoint, NodeSession> sessions = new HashMap<>();
        private final ExecutorService pool;
        private final Map<String, byte[]> pending = new LinkedHashMap<>();
        private final Set<String> pendingData = new HashSet<>();
        private final Set<String> seen = new HashSet<>();
        private long pendingBytes;
        int uploaded;
        int uploadedData;
        long uploadedBytes;

        Uploader(List<NodeEndpoint> targets) {
            this.targets = targets;
            this.pool = Executors.newFixedThreadPool(Math.max(1, targets.size()));
        }

        /** Lets chunks that have since disappeared from the cluster be uploaded again. */
        void forget(Set<String> hashes) {
            seen.removeAll(hashes);
        }

        void addData(String hash, byte[] bytes) throws IOException {
            if (seen.add(hash)) {
                if (seen.size() > com.leo.dfss.meta.MetadataStore.MAX_SNAPSHOT_CHUNKS) {
                    throw new IOException("This folder needs more than " + com.leo.dfss.meta.MetadataStore.MAX_SNAPSHOT_CHUNKS
                            + " chunks, the most one snapshot can hold; back up its subfolders separately");
                }
                pendingData.add(hash);
                queue(hash, bytes);
            }
        }

        void add(String hash, byte[] bytes) throws IOException {
            if (seen.add(hash)) queue(hash, bytes);
        }

        private void queue(String hash, byte[] bytes) throws IOException {
            pending.put(hash, bytes);
            pendingBytes += bytes.length;
            if (pendingBytes >= BATCH_BYTES || pending.size() >= BATCH_CHUNKS) flush();
        }

        /** @return those of {@code hashes} that no node holds */
        Set<String> absent(List<String> hashes) throws IOException {
            Set<String> out = new HashSet<>();
            for (int from = 0; from < hashes.size(); from += 50_000) {
                List<String> batch = hashes.subList(from, Math.min(hashes.size(), from + 50_000));
                byte[] flags = CoordinatorClient.call(config, "CHUNKS_PRESENT_REQUEST", new Object(),
                        ChunkHashes.pack(batch), "CHUNKS_PRESENT_RESPONSE", Object.class).body();
                if (flags == null || flags.length != batch.size()) throw new IOException("bad presence reply");
                for (int i = 0; i < batch.size(); i++) if (flags[i] == 0) out.add(batch.get(i));
            }
            return out;
        }

        void flush() throws IOException {
            if (pending.isEmpty()) return;
            Set<String> missing = absent(new ArrayList<>(pending.keySet()));
            for (Map.Entry<String, byte[]> e : pending.entrySet()) {
                if (missing.contains(e.getKey())) {
                    upload(e.getKey(), e.getValue());
                    uploaded++;
                    uploadedBytes += e.getValue().length;
                    if (pendingData.contains(e.getKey())) uploadedData++;
                }
            }
            pending.clear();
            pendingData.clear();
            pendingBytes = 0;
        }

        /** Writes one chunk to every target; at least one must accept it (repair adds the rest). */
        private void upload(String hash, byte[] bytes) throws IOException {
            List<Future<Boolean>> writes = new ArrayList<>();
            for (NodeEndpoint t : targets) {
                writes.add(pool.submit(() -> {
                    try {
                        session(t).uploadChunk(hash, bytes);
                        return true;
                    } catch (IOException e) {
                        dropSession(t);
                        System.err.println("Couldn't store a chunk on " + t + ": " + e.getMessage());
                        return false;
                    }
                }));
            }
            int ok = 0;
            for (Future<Boolean> f : writes) {
                try {
                    if (f.get()) ok++;
                } catch (Exception e) {
                    // counted as a failure
                }
            }
            if (ok == 0) throw new IOException("No node accepted chunk " + hash);
        }

        private synchronized NodeSession session(NodeEndpoint t) throws IOException {
            NodeSession s = sessions.get(t);
            if (s == null) {
                s = NodeSession.open(t.host(), t.port(), config.clusterToken());
                sessions.put(t, s);
            }
            return s;
        }

        private synchronized void dropSession(NodeEndpoint t) {
            NodeSession s = sessions.remove(t);
            if (s != null) s.close();
        }

        @Override
        public void close() {
            pool.shutdownNow();
            for (NodeSession s : sessions.values()) s.close();
        }
    }
}
