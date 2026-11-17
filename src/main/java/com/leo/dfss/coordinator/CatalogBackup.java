package com.leo.dfss.coordinator;

import com.google.gson.Gson;
import com.leo.dfss.client.NodeSession;
import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.meta.CatalogSnapshot;
import com.leo.dfss.meta.MetadataStore;
import com.leo.dfss.protocol.NodeTask;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Keeps an encrypted backup of the Coordinator's catalog inside the cluster itself, so losing the
 * Coordinator's machine doesn't lose the map of which chunks make up which files.
 *
 * <b>Backup</b> (whenever files have changed, every {@code catalogIntervalMs}): export every
 * committed file → JSON → gzip → AES-256-GCM under a key derived from the cluster token → split
 * into chunks stored like any other data (and kept at 3 copies by the replication engine). Every
 * node is then handed a small <b>pointer</b>: the generation number and chunk hashes, with an
 * HMAC so only a cluster member could have made it. Nodes keep the newest pointer they've seen.
 *
 * <b>Recovery</b> ({@code dfs coordinator --recover-catalog} with an empty data directory): nodes
 * send their pointers when they register; once new pointers stop arriving, the newest valid one
 * is chosen, its chunks are fetched from the nodes, decrypted and imported.
 *
 * <b>What it protects against:</b> outsiders without the cluster token learn nothing. Machines
 * holding the token could read the catalog, which reveals file sizes and which chunks belong
 * together, but encrypted files' names stay encrypted under the user's data key, and each
 * encrypted file's own manifest tag is still checked by clients on download, so forged entries
 * for encrypted files are rejected.
 */
final class CatalogBackup {

    /** Where the newest backup lives. */
    record Pointer(long generation, long createdEpochMs, boolean encrypted, List<String> chunkHashes, String mac) {
    }

    static final int PIECE_BYTES = 4 * 1024 * 1024;
    static final int COPIES = 3;
    private static final String SETTING_GENERATION = "catalog.generation";
    private static final String SETTING_POINTER = "catalog.pointer";
    private static final Gson GSON = new Gson();

    private final CoordinatorServer coordinator;
    private final MetadataStore store;
    private final ClusterToken token;
    private final byte[] encryptionKey; // null without a cluster token (insecure clusters)
    private final long settleMs;

    private volatile boolean dirty;
    private long generation;
    private Pointer current;

    // Recovery state
    private volatile boolean recovering;
    private Pointer bestOffered;
    private long lastNewPointerEpochMs;

    CatalogBackup(CoordinatorServer coordinator, MetadataStore store, ClusterToken token, boolean recover, long settleMs) {
        this.coordinator = coordinator;
        this.store = store;
        this.token = token;
        this.encryptionKey = token == null ? null : token.mac(bytes("dfs catalog encryption v1"));
        this.settleMs = settleMs;
        String gen = store.getSetting(SETTING_GENERATION);
        this.generation = gen == null ? 0 : Long.parseLong(gen);
        String pointer = store.getSetting(SETTING_POINTER);
        this.current = pointer == null ? null : GSON.fromJson(pointer, Pointer.class);
        this.recovering = recover;
        this.dirty = !recover && current == null && !store.exportCatalog().isEmpty();
    }

    /** Hashes of the current backup's chunks (kept at {@link #COPIES} copies by the repair loop). */
    synchronized List<String> currentChunks() {
        return current == null ? List.of() : current.chunkHashes();
    }

    void markDirty() {
        dirty = true;
    }

    boolean isRecovering() {
        return recovering;
    }

    // ------------------------------------------------------------------ backup

    /** Takes a backup if the catalog changed since the last one. Called periodically. */
    synchronized void maybeBackUp() {
        if (!dirty || recovering) {
            return;
        }
        List<NodeInfo> targets = coordinator.selectPlacement(COPIES);
        if (targets.isEmpty()) {
            return;
        }
        dirty = false;
        try {
            long gen = generation + 1;
            CatalogSnapshot snapshot = new CatalogSnapshot(gen, System.currentTimeMillis(), store.exportCatalog());
            byte[] blob = seal(gzip(GSON.toJson(snapshot).getBytes(StandardCharsets.UTF_8)));

            List<String> hashes = new ArrayList<>();
            for (int off = 0; off < Math.max(1, blob.length); off += PIECE_BYTES) {
                byte[] piece = Arrays.copyOfRange(blob, off, Math.min(blob.length, off + PIECE_BYTES));
                String hash = ChunkHashes.sha256Hex(piece);
                int stored = 0;
                for (NodeInfo t : targets) {
                    try (NodeSession s = NodeSession.open(t.getHost(), t.getPort(), token)) {
                        s.uploadChunk(hash, piece);
                        stored++;
                    } catch (IOException e) {
                        System.out.println("Catalog backup: couldn't store a piece on " + t.getNodeId() + " (" + e.getMessage() + ")");
                    }
                }
                if (stored == 0) {
                    throw new IOException("no node accepted catalog piece " + hash);
                }
                hashes.add(hash);
            }

            Pointer pointer = new Pointer(gen, snapshot.createdEpochMs(), encryptionKey != null, hashes, null);
            pointer = new Pointer(gen, pointer.createdEpochMs(), pointer.encrypted(), hashes, mac(pointer));
            List<String> previous = currentChunks();
            generation = gen;
            current = pointer;
            store.putSetting(SETTING_GENERATION, Long.toString(gen));
            store.putSetting(SETTING_POINTER, GSON.toJson(pointer));
            coordinator.catalogChunksChanged(previous, hashes);

            String json = GSON.toJson(pointer);
            for (NodeInfo n : coordinator.getNodes().values()) {
                if (n.getStatus() == NodeInfo.Status.UP) {
                    coordinator.enqueueTask(n.getNodeId(), NodeTask.storeCatalogPointer(json, coordinator.getConfig().taskTtlMs()));
                }
            }
            System.out.println("Catalog backup generation " + gen + ": " + snapshot.files().size() + " file(s), "
                    + blob.length + " bytes in " + hashes.size() + " chunk(s)");
        } catch (IOException | RuntimeException e) {
            dirty = true; // try again next interval
            System.out.println("Catalog backup failed: " + e.getMessage());
        }
    }

    /** Handing the newest pointer to a node that (re)registers keeps every node up to date. */
    synchronized String currentPointerJson() {
        return current == null ? null : GSON.toJson(current);
    }

    // ------------------------------------------------------------------ recovery

    /** A node reported the newest pointer it holds. Only valid pointers are considered. */
    synchronized void offerPointer(String json) {
        if (json == null || !recovering) {
            return;
        }
        Pointer p;
        try {
            p = GSON.fromJson(json, Pointer.class);
        } catch (RuntimeException e) {
            return;
        }
        if (p == null || p.chunkHashes() == null || p.chunkHashes().isEmpty()
                || !p.chunkHashes().stream().allMatch(ChunkHashes::isValid) || !validMac(p)) {
            System.out.println("Catalog recovery: ignoring an invalid pointer");
            return;
        }
        if (bestOffered == null || p.generation() > bestOffered.generation()) {
            bestOffered = p;
            lastNewPointerEpochMs = System.currentTimeMillis();
        }
    }

    /**
     * Once pointers have stopped improving for a while and every chunk of the newest one is held
     * by a node, fetches, decrypts and imports it. Called periodically while recovering.
     */
    synchronized void maybeRecover() {
        if (!recovering || bestOffered == null || System.currentTimeMillis() - lastNewPointerEpochMs < settleMs) {
            return;
        }
        Pointer p = bestOffered;
        try {
            ByteArrayOutputStream blob = new ByteArrayOutputStream();
            for (String hash : p.chunkHashes()) {
                blob.writeBytes(fetch(hash));
            }
            byte[] json = gunzip(open(blob.toByteArray(), p.encrypted()));
            CatalogSnapshot snapshot = GSON.fromJson(new String(json, StandardCharsets.UTF_8), CatalogSnapshot.class);
            if (snapshot == null || snapshot.generation() != p.generation()) {
                throw new IOException("catalog contents don't match their pointer");
            }
            int imported = store.importCatalog(snapshot.files(), System.currentTimeMillis());
            generation = p.generation();
            current = p;
            store.putSetting(SETTING_GENERATION, Long.toString(generation));
            store.putSetting(SETTING_POINTER, GSON.toJson(p));
            coordinator.reloadCatalog();
            recovering = false;
            System.out.println("Catalog recovered from the cluster: generation " + p.generation() + ", "
                    + imported + " file(s) imported");
        } catch (IOException | RuntimeException e) {
            System.out.println("Catalog recovery: not yet possible (" + e.getMessage() + "); will retry");
        }
    }

    /** Fetches one catalog chunk from any UP node that holds it (verified against its hash). */
    private byte[] fetch(String hash) throws IOException {
        IOException last = null;
        for (String id : coordinator.getChunkLocations().nodesFor(hash)) {
            NodeInfo n = coordinator.getNodes().get(id);
            if (n == null || n.getStatus() != NodeInfo.Status.UP) continue;
            try (NodeSession s = NodeSession.open(n.getHost(), n.getPort(), token)) {
                return s.downloadChunk(hash);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("no node holds catalog chunk " + hash + " yet");
    }

    // ------------------------------------------------------------------ crypto helpers

    private byte[] seal(byte[] plain) throws IOException {
        if (encryptionKey == null) {
            return plain; // insecure cluster: no token to derive a key from
        }
        try {
            byte[] nonce = new byte[12];
            new SecureRandom().nextBytes(nonce);
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, nonce));
            gcm.updateAAD(bytes("dfs-catalog-v1"));
            byte[] ct = gcm.doFinal(plain);
            byte[] out = Arrays.copyOf(nonce, 12 + ct.length);
            System.arraycopy(ct, 0, out, 12, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IOException("catalog encryption failed", e);
        }
    }

    private byte[] open(byte[] sealed, boolean encrypted) throws IOException {
        if (!encrypted) {
            return sealed;
        }
        if (encryptionKey == null) {
            throw new IOException("the catalog backup is encrypted; this Coordinator needs the cluster token");
        }
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(encryptionKey, "AES"), new GCMParameterSpec(128, sealed, 0, 12));
            gcm.updateAAD(bytes("dfs-catalog-v1"));
            return gcm.doFinal(sealed, 12, sealed.length - 12);
        } catch (GeneralSecurityException e) {
            throw new IOException("catalog backup couldn't be decrypted (different cluster token, or tampered)", e);
        }
    }

    /** HMAC over everything in the pointer; without a token, a plain checksum (insecure clusters). */
    private String mac(Pointer p) {
        byte[] message = bytes("dfs-catalog-pointer-v1|" + p.generation() + "|" + p.createdEpochMs() + "|"
                + p.encrypted() + "|" + String.join(",", p.chunkHashes()));
        byte[] tag = token == null ? ChunkHashes.sha256Hex(message).getBytes(StandardCharsets.US_ASCII)
                : token.mac(message);
        return HexFormat.of().formatHex(tag);
    }

    private boolean validMac(Pointer p) {
        if (p.mac() == null) return false;
        return MessageDigest.isEqual(bytes(mac(p)), bytes(p.mac()));
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return gz.readAllBytes();
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
