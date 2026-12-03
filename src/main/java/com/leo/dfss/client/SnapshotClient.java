package com.leo.dfss.client;

import com.leo.dfss.backup.SnapshotManifest;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.ChunkCipher;
import com.leo.dfss.protocol.ChunkLocationsResponse;
import com.leo.dfss.protocol.ChunkPlacements;
import com.leo.dfss.protocol.NodeEndpoint;
import com.leo.dfss.protocol.SnapshotGetRequest;
import com.leo.dfss.protocol.SnapshotGetResponse;
import com.leo.dfss.protocol.SnapshotInfo;
import com.leo.dfss.protocol.SnapshotsListResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads backup snapshots: lists them (decrypting their labels), loads a snapshot's manifest
 * (checking its authentication tag first), and restores files.
 */
public final class SnapshotClient {

    /** A snapshot as listed. {@code label} is null if this key can't decrypt it (someone else's). */
    public record Listed(String snapshotId, long createdEpochMs, SnapshotLabel label, int dataChunks) {
    }

    private final ClientConfig config;
    private final ChunkCipher cipher;

    public SnapshotClient(ClientConfig config) {
        if (config.keys() == null) {
            throw new IllegalArgumentException("Snapshots are encrypted: a key file is required");
        }
        this.config = config;
        this.cipher = new ChunkCipher(config.keys());
    }

    /** @return every snapshot, oldest first */
    public List<Listed> list() throws IOException {
        byte[] body = CoordinatorClient.call(config, "SNAPSHOTS_LIST_REQUEST", new Object(), null,
                "SNAPSHOTS_LIST_RESPONSE", Object.class).body();
        SnapshotsListResponse response = body == null ? null : new com.google.gson.Gson().fromJson(
                new String(body, java.nio.charset.StandardCharsets.UTF_8), SnapshotsListResponse.class);
        List<SnapshotInfo> infos = response == null ? null : response.snapshots();
        List<Listed> out = new ArrayList<>();
        for (SnapshotInfo i : infos == null ? List.<SnapshotInfo>of() : infos) {
            SnapshotLabel label;
            try {
                label = SnapshotLabel.fromJson(cipher.decryptName(i.label()));
            } catch (ChunkCipher.DecryptionException e) {
                label = null;
            }
            out.add(new Listed(i.snapshotId(), i.createdEpochMs(), label, i.dataChunks()));
        }
        return out;
    }

    /**
     * @param ref a snapshot ID, a unique prefix of one (at least 4 characters), or "latest"
     * @return the full snapshot ID
     */
    public String resolve(String ref) throws IOException {
        List<Listed> all = list().stream().filter(l -> l.label() != null).toList();
        if ("latest".equals(ref)) {
            if (all.isEmpty()) throw new IOException("There are no snapshots");
            return all.get(all.size() - 1).snapshotId();
        }
        if (ref == null || ref.length() < 4) throw new IOException("Give at least 4 characters of the snapshot ID");
        List<Listed> matches = all.stream().filter(l -> l.snapshotId().startsWith(ref)).toList();
        if (matches.size() != 1) {
            throw new IOException(matches.isEmpty() ? "No snapshot " + ref : "More than one snapshot starts with " + ref);
        }
        return matches.get(0).snapshotId();
    }

    /** Downloads, authenticates and decrypts a snapshot's manifest. */
    public SnapshotManifest manifest(String snapshotId) throws IOException {
        CoordinatorClient.Reply<SnapshotGetResponse> reply = CoordinatorClient.call(config, "SNAPSHOT_GET_REQUEST",
                new SnapshotGetRequest(snapshotId), null, "SNAPSHOT_GET_RESPONSE", SnapshotGetResponse.class);
        SnapshotInfo info = reply.value().snapshot();
        List<NodeEndpoint> nodes = reply.value().nodes() == null ? List.of() : reply.value().nodes();
        List<ChunkPlacements.Placement> pieces = ChunkPlacements.decode(reply.body(), nodes.size());
        List<String> hashes = pieces.stream().map(ChunkPlacements.Placement::hash).toList();
        // Before trusting anything: is this exactly the snapshot our key recorded?
        if (!info.snapshotId().equals(snapshotId) || hashes.size() != info.manifestChunks()
                || !cipher.verifySnapshot(info.manifestMac(), info.snapshotId(), info.createdEpochMs(), info.label(),
                info.copies(), hashes)) {
            throw new IOException("Snapshot " + snapshotId + " failed its authenticity check (wrong key, or tampered with)");
        }
        try (Fetcher fetcher = new Fetcher()) {
            ByteArrayOutputStream sealed = new ByteArrayOutputStream();
            for (ChunkPlacements.Placement p : pieces) {
                sealed.writeBytes(fetcher.fetch(p.hash(), holders(p, nodes)));
            }
            return SnapshotManifest.decode(cipher.decryptChunk(sealed.toByteArray()));
        } catch (ChunkCipher.DecryptionException | IllegalArgumentException e) {
            throw new IOException("Snapshot " + snapshotId + "'s manifest is unreadable: " + e.getMessage(), e);
        }
    }

    /** A forget decision: which of this key's snapshots stay and which go. */
    public record ForgetPlan(List<Listed> keep, List<Listed> forget) {
    }

    /**
     * Applies a retention policy to each series (same host and folder) of the snapshots this key
     * can read, optionally only those of one host or folder. Other keys' snapshots are never
     * touched.
     */
    public ForgetPlan plan(com.leo.dfss.backup.RetentionPolicy policy, String host, String path, java.time.ZoneId zone)
            throws IOException {
        Map<SnapshotLabel, List<Listed>> series = new java.util.LinkedHashMap<>();
        for (Listed l : list()) {
            if (l.label() == null) continue;
            if (host != null && !host.equals(l.label().host())) continue;
            if (path != null && !path.equals(l.label().path())) continue;
            series.computeIfAbsent(l.label(), k -> new ArrayList<>()).add(l);
        }
        List<Listed> keep = new ArrayList<>(), forget = new ArrayList<>();
        for (List<Listed> s : series.values()) {
            java.util.Set<String> kept = policy.keep(s.stream()
                    .map(l -> new com.leo.dfss.backup.RetentionPolicy.Snapshot(l.snapshotId(), l.createdEpochMs())).toList(), zone);
            for (Listed l : s) (kept.contains(l.snapshotId()) ? keep : forget).add(l);
        }
        return new ForgetPlan(keep, forget);
    }

    /** Forgets snapshots (their data is freed by garbage collection). @return how many were forgotten */
    public int forget(List<String> snapshotIds) throws IOException {
        int n = 0;
        for (int from = 0; from < snapshotIds.size(); from += 1_000) {
            n += CoordinatorClient.call(config, "SNAPSHOTS_FORGET_REQUEST",
                    new com.leo.dfss.protocol.SnapshotsForgetRequest(snapshotIds.subList(from, Math.min(snapshotIds.size(), from + 1_000)),
                            snapshotIds.subList(from, Math.min(snapshotIds.size(), from + 1_000)).stream()
                                    .map(cipher::forgetProof).toList()),
                    null, "SNAPSHOTS_FORGET_RESPONSE", com.leo.dfss.protocol.SnapshotsForgetResponse.class).value().forgotten();
        }
        return n;
    }

    /** What reading back every chunk of a snapshot found. */
    public record VerifyResult(int files, int chunks, long bytes, List<String> problems) {
    }

    /**
     * Reads every chunk of every file in a snapshot back from the cluster, verifying its hash and
     * decrypting it, without writing anything: proof the snapshot can be restored.
     */
    public VerifyResult verifyData(String snapshotId) throws IOException {
        SnapshotManifest manifest = manifest(snapshotId);
        List<String> problems = new ArrayList<>();
        int files = 0, chunks = 0;
        long bytes = 0;
        try (Fetcher fetcher = new Fetcher()) {
            for (SnapshotManifest.Entry e : manifest.entries()) {
                if (e.type() != SnapshotManifest.Type.FILE) continue;
                files++;
                long size = 0;
                try {
                    for (int from = 0; from < e.chunks().size(); from += 10_000) {
                        List<String> batch = e.chunks().subList(from, Math.min(e.chunks().size(), from + 10_000));
                        CoordinatorClient.Reply<ChunkLocationsResponse> reply = CoordinatorClient.call(config,
                                "CHUNK_LOCATIONS_REQUEST", new Object(), ChunkHashes.pack(batch), "CHUNK_LOCATIONS_RESPONSE",
                                ChunkLocationsResponse.class);
                        List<NodeEndpoint> nodes = reply.value().nodes() == null ? List.of() : reply.value().nodes();
                        for (ChunkPlacements.Placement p : matching(batch, ChunkPlacements.decode(reply.body(), nodes.size()))) {
                            size += cipher.decryptChunk(fetcher.fetch(p.hash(), holders(p, nodes))).length;
                            chunks++;
                        }
                    }
                    if (size != e.size()) problems.add(e.path() + ": " + size + " bytes, expected " + e.size());
                } catch (IOException | ChunkCipher.DecryptionException ex) {
                    problems.add(e.path() + ": " + ex.getMessage());
                }
                bytes += size;
            }
        }
        return new VerifyResult(files, chunks, bytes, problems);
    }

    /** What a restore did. */
    public record RestoreResult(int files, int directories, int symlinks, long bytes) {
    }

    /**
     * Restores a snapshot (or the part under {@code onlyPath}) into {@code target}, which must
     * not exist yet or be empty. Every chunk is verified by its hash and decrypted; every path is
     * checked to stay inside {@code target}; symbolic links are created last, so nothing is ever
     * written through one.
     *
     * @param onlyPath a file or directory inside the snapshot, or null for everything
     */
    public RestoreResult restore(String snapshotId, Path target, String onlyPath) throws IOException {
        SnapshotManifest manifest = manifest(snapshotId);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try (var s = Files.list(target)) {
                if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || s.findAny().isPresent()) {
                    throw new IOException(target + " must not exist yet, or be an empty directory");
                }
            }
        }
        Files.createDirectories(target);
        Path root = target.toRealPath();
        String prefix = onlyPath == null ? null : SnapshotManifest.checkPath(onlyPath);
        List<SnapshotManifest.Entry> chosen = manifest.entries().stream()
                .filter(e -> prefix == null || e.path().equals(prefix) || e.path().startsWith(prefix + "/")).toList();
        if (chosen.isEmpty()) {
            throw new IOException(prefix == null ? "The snapshot is empty" : "No " + prefix + " in this snapshot");
        }

        int files = 0, dirs = 0, links = 0;
        long bytes = 0;
        try (Fetcher fetcher = new Fetcher()) {
            for (SnapshotManifest.Entry e : chosen) {
                Path dest = inside(root, e.path());
                switch (e.type()) {
                    case DIRECTORY -> {
                        Files.createDirectories(dest);
                        dirs++;
                    }
                    case FILE -> {
                        Files.createDirectories(dest.getParent());
                        bytes += restoreFile(e, dest, fetcher);
                        setMode(dest, e.mode());
                        Files.setLastModifiedTime(dest, FileTime.fromMillis(e.modifiedEpochMs()));
                        files++;
                    }
                    case SYMLINK -> { }
                }
            }
        }
        for (SnapshotManifest.Entry e : chosen) {
            if (e.type() == SnapshotManifest.Type.SYMLINK) {
                Path dest = inside(root, e.path());
                Files.createDirectories(dest.getParent());
                Files.createSymbolicLink(dest, Path.of(e.linkTarget()));
                links++;
            }
        }
        // Directory times last (writing into a directory changes its time), deepest first
        List<SnapshotManifest.Entry> dirEntries = new ArrayList<>(chosen.stream()
                .filter(e -> e.type() == SnapshotManifest.Type.DIRECTORY).toList());
        dirEntries.sort(Comparator.comparingInt((SnapshotManifest.Entry e) -> e.path().split("/").length).reversed());
        for (SnapshotManifest.Entry e : dirEntries) {
            Path dest = inside(root, e.path());
            setMode(dest, e.mode());
            Files.setLastModifiedTime(dest, FileTime.fromMillis(e.modifiedEpochMs()));
        }
        return new RestoreResult(files, dirs, links, bytes);
    }

    private long restoreFile(SnapshotManifest.Entry e, Path dest, Fetcher fetcher) throws IOException {
        long written = 0;
        try (OutputStream out = Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            List<String> chunks = e.chunks();
            for (int from = 0; from < chunks.size(); from += 10_000) {
                List<String> batch = chunks.subList(from, Math.min(chunks.size(), from + 10_000));
                CoordinatorClient.Reply<ChunkLocationsResponse> reply = CoordinatorClient.call(config,
                        "CHUNK_LOCATIONS_REQUEST", new Object(), ChunkHashes.pack(batch), "CHUNK_LOCATIONS_RESPONSE",
                        ChunkLocationsResponse.class);
                List<NodeEndpoint> nodes = reply.value().nodes() == null ? List.of() : reply.value().nodes();
                for (ChunkPlacements.Placement p : matching(batch, ChunkPlacements.decode(reply.body(), nodes.size()))) {
                    byte[] plain;
                    try {
                        plain = cipher.decryptChunk(fetcher.fetch(p.hash(), holders(p, nodes)));
                    } catch (ChunkCipher.DecryptionException ex) {
                        throw new IOException("A chunk of " + e.path() + " couldn't be decrypted (wrong key?)", ex);
                    }
                    out.write(plain);
                    written += plain.length;
                }
            }
        }
        if (written != e.size()) {
            throw new IOException(e.path() + " restored as " + written + " bytes, but the snapshot says " + e.size());
        }
        return written;
    }

    /**
     * The coordinator says where chunks are, but only the authenticated manifest says which chunks
     * a file is made of, in which order. Each fetched chunk is verified against the hash it is asked
     * for, so that hash must be the manifest's: otherwise a coordinator could reorder or swap
     * chunks (each would still decrypt, being ours) and a wrong file would be restored.
     *
     * @return {@code got}, if it lists exactly {@code expected}, in order
     */
    static List<ChunkPlacements.Placement> matching(List<String> expected, List<ChunkPlacements.Placement> got)
            throws IOException {
        if (got.size() != expected.size()) {
            throw new IOException("The coordinator's chunk list doesn't match the snapshot (tampered with?)");
        }
        for (int i = 0; i < got.size(); i++) {
            if (!got.get(i).hash().equals(expected.get(i))) {
                throw new IOException("The coordinator's chunk list doesn't match the snapshot (tampered with?)");
            }
        }
        return got;
    }

    /** @return {@code root/path}, refusing anything that would land outside {@code root} */
    private static Path inside(Path root, String path) throws IOException {
        Path p = root.resolve(SnapshotManifest.checkPath(path)).normalize();
        if (!p.startsWith(root) || p.equals(root)) {
            throw new IOException("Refusing to restore " + path + " outside " + root);
        }
        return p;
    }

    private static List<NodeEndpoint> holders(ChunkPlacements.Placement p, List<NodeEndpoint> nodes) {
        List<NodeEndpoint> list = new ArrayList<>();
        for (int i : p.nodeIndexes()) list.add(nodes.get(i));
        return list;
    }

    private static void setMode(Path p, int mode) {
        try {
            Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            for (PosixFilePermission perm : PosixFilePermission.values()) {
                if ((mode & (1 << (8 - perm.ordinal()))) != 0) perms.add(perm);
            }
            Files.setPosixFilePermissions(p, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // a file system without POSIX permissions
        }
    }

    /** Downloads chunks, trying each holder in turn; every copy is verified against its hash. */
    private final class Fetcher implements AutoCloseable {
        private final Map<String, NodeSession> sessions = new HashMap<>();

        byte[] fetch(String hash, List<NodeEndpoint> holders) throws IOException {
            IOException last = null;
            for (NodeEndpoint n : holders) {
                try {
                    return session(n).downloadChunk(hash);
                } catch (NodeSession.BadChunkException e) {
                    last = e; // this copy is bad; try another
                } catch (IOException e) {
                    last = e;
                    NodeSession s = sessions.remove(n.nodeId());
                    if (s != null) s.close();
                }
            }
            throw new IOException("No good copy of chunk " + hash + " could be fetched"
                    + (last == null ? " (no node holds it)" : " (" + last.getMessage() + ")"), last);
        }

        private NodeSession session(NodeEndpoint n) throws IOException {
            NodeSession s = sessions.get(n.nodeId());
            if (s == null) {
                s = NodeSession.open(n.host(), n.port(), config.clusterToken());
                sessions.put(n.nodeId(), s);
            }
            return s;
        }

        @Override
        public void close() {
            for (NodeSession s : sessions.values()) s.close();
        }
    }
}
