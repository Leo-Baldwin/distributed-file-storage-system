package com.leo.dfss.coordinator;

import com.google.gson.Gson;
import com.leo.dfss.client.NodeSession;
import com.leo.dfss.common.CatalogPointer;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Keeps an encrypted backup of the Coordinator's catalog inside the cluster itself, so losing the
 * Coordinator's machine doesn't lose the map of which chunks make up which files.
 *
 * <b>Backup</b>: when files have changed, every {@code catalogIntervalMs}, every committed file is
 * exported → JSON → gzip → AES-256-GCM under a key derived from the cluster token → stored as
 * chunks (kept at 3 copies by the replication engine). Every node is handed a signed
 * {@link CatalogPointer} and keeps its last few.
 *
 * <b>Merging, not choosing.</b> Nodes report their pointers whenever they register, to every
 * Coordinator, always. Any valid pointer this Coordinator hasn't already merged is fetched and
 * <i>merged</i> into the catalog. Merging only adds files, so restoring several generations, in
 * any order, never loses anything:
 * - a replacement Coordinator adopts the cluster's catalog even if started without
 *   {@code --recover-catalog}, instead of overwriting it;
 * - a node with a newer backup that registers late is still merged in;
 * - no backup is taken while a reported pointer is still unmerged, and every new backup's
 *   generation is above anything seen, so nodes never discard a pointer to unmerged data.
 *
 * {@code --recover-catalog} additionally waits for reports to settle before the first merge, and
 * reports clearly if no backup is found in time.
 *
 * <b>What it reveals:</b> outsiders without the token learn nothing. Token holders could read the
 * catalog (sizes, which chunks belong together); encrypted files' names stay encrypted under the
 * user's data key and their manifest tags are still checked on download.
 */
final class CatalogBackup {

    static final int PIECE_BYTES = 4 * 1024 * 1024;
    static final int COPIES = 3;
    /** Largest catalog accepted when restoring (decompressed), to bound memory. */
    static final long MAX_CATALOG_BYTES = 1L << 30;
    private static final String SETTING_GENERATION = "catalog.generation";
    private static final String SETTING_POINTER = "catalog.pointer";
    private static final Gson GSON = new Gson();

    private final CoordinatorServer coordinator;
    private final MetadataStore store;
    private final ClusterToken token;
    private final byte[] encryptionKey; // null without a cluster token (insecure clusters)
    private final long intervalMs;
    private final long settleMs;
    private final long giveUpMs;
    private final long startedEpochMs = System.currentTimeMillis();

    // Guarded by "this"; only the periodic tick does I/O, outside the lock
    private volatile CatalogPointer current;
    private volatile boolean dirty;
    private volatile boolean recovering;
    private long generation;            // highest generation this Coordinator has created or merged
    private long maxSeenGeneration;     // highest valid generation any node has reported
    private final Set<String> known = new HashSet<>();               // macs of pointers merged or created
    private final Map<String, CatalogPointer> pending = new HashMap<>(); // valid, not yet merged
    private final Map<String, Long> pendingSince = new HashMap<>();
    private long lastNewPointerEpochMs;
    private long lastBackupEpochMs = System.currentTimeMillis(); // first backup one interval after start
    private boolean mergedAny;
    private volatile String lastFailure; // shown by dfs status until a backup succeeds
    // Chunks of every catalog backup a node still points to (or this coordinator made): garbage
    // collection must keep them, since an older pointer may still need merging
    private final java.util.Set<String> protectedChunks = new java.util.HashSet<>();

    CatalogBackup(CoordinatorServer coordinator, MetadataStore store, ClusterToken token, boolean recover,
                  long intervalMs, long settleMs, long giveUpMs) {
        this.coordinator = coordinator;
        this.store = store;
        this.token = token;
        this.encryptionKey = token == null ? null : token.mac("dfs catalog encryption v1".getBytes(StandardCharsets.UTF_8));
        this.intervalMs = intervalMs;
        this.settleMs = settleMs;
        this.giveUpMs = giveUpMs;
        String gen = store.getSetting(SETTING_GENERATION);
        this.generation = gen == null ? 0 : Long.parseLong(gen);
        this.maxSeenGeneration = generation;
        this.current = CatalogPointer.fromJson(store.getSetting(SETTING_POINTER));
        if (current != null) {
            known.add(current.mac());
            protectedChunks.addAll(current.chunkHashes());
        }
        this.recovering = recover;
        // A new leader (or a restart) can't tell cheaply whether anything changed since the last
        // backup: file commits carry times, but snapshot commits and forgets don't. So it always
        // takes one fresh backup (on the normal schedule) once there is anything to back up.
        this.dirty = store.maxCommittedEpochMs() > 0 || !store.loadSnapshots().isEmpty()
                || !store.forgottenSnapshots().isEmpty();
    }

    /** Hashes of the current backup's chunks (kept at {@link #COPIES} copies by the repair loop). */
    List<String> currentChunks() {
        CatalogPointer c = current;
        return c == null ? List.of() : c.chunkHashes();
    }

    /** @return chunks of catalog backups that must not be garbage collected */
    synchronized java.util.Set<String> protectedChunks() {
        return new java.util.HashSet<>(protectedChunks);
    }

    void markDirty() {
        dirty = true;
    }

    /** @return why the last catalog backup failed, or null if it succeeded (or none was due) */
    String lastFailure() {
        return lastFailure;
    }

    /** @return true while some reported catalog backup hasn't been merged yet */
    synchronized boolean hasPendingMerges() {
        return !pending.isEmpty();
    }

    boolean isRecovering() {
        return recovering;
    }

    /** The newest pointer, handed to nodes as they register. Lock-free so registrations never wait. */
    String currentPointerJson() {
        CatalogPointer c = current;
        return c == null ? null : c.toJson();
    }

    // ------------------------------------------------------------------ pointers reported by nodes

    /** A node reported the pointers it holds. Valid ones not yet merged are queued for merging. */
    synchronized void offerPointers(List<String> jsons) {
        if (jsons == null) {
            return;
        }
        for (String json : jsons) {
            CatalogPointer p = CatalogPointer.fromJson(json);
            if (p == null || !p.isValid(token)) {
                System.out.println("Catalog: ignoring an invalid pointer reported by a node");
                continue;
            }
            maxSeenGeneration = Math.max(maxSeenGeneration, p.generation());
            protectedChunks.addAll(p.chunkHashes());
            if (known.contains(p.mac()) || pending.containsKey(p.mac())) {
                continue;
            }
            pending.put(p.mac(), p);
            pendingSince.put(p.mac(), System.currentTimeMillis());
            lastNewPointerEpochMs = System.currentTimeMillis();
        }
    }

    // ------------------------------------------------------------------ periodic work

    /** Merges reported backups, and takes a backup when one is due. Runs on one thread. */
    void tick() {
        long now = System.currentTimeMillis();
        mergePending(now);
        synchronized (this) {
            if (recovering && !mergedAny && now - startedEpochMs > giveUpMs && pending.isEmpty()) {
                recovering = false;
                System.out.println("WARNING: --recover-catalog found no catalog backup on any node within "
                        + (giveUpMs / 1000) + " s. Continuing with an empty catalog; backups reported later "
                        + "will still be merged.");
            }
        }
        if (now - lastBackupEpochMs >= intervalMs) {
            maybeBackUp();
        }
    }

    private void mergePending(long now) {
        List<CatalogPointer> candidates;
        synchronized (this) {
            if (pending.isEmpty()) {
                return;
            }
            // With --recover-catalog, let reports settle so the newest backups are merged first
            if (recovering && now - lastNewPointerEpochMs < settleMs) {
                return;
            }
            candidates = new ArrayList<>(pending.values());
        }
        candidates.sort(Comparator.comparingLong(CatalogPointer::generation).reversed());
        for (CatalogPointer p : candidates) {
            try {
                int imported = merge(p);
                synchronized (this) {
                    pending.remove(p.mac());
                    pendingSince.remove(p.mac());
                    known.add(p.mac());
                    generation = Math.max(generation, p.generation());
                    coordinator.putSetting(SETTING_GENERATION, Long.toString(generation));
                    mergedAny = true;
                    recovering = false;
                    if (imported > 0) {
                        dirty = true; // back up the merged union under a new, higher generation
                    }
                }
                coordinator.reloadCatalog();
                System.out.println("Catalog: merged backup generation " + p.generation() + " (" + imported
                        + " file(s) added)");
            } catch (IOException | RuntimeException e) {
                synchronized (this) {
                    Long since = pendingSince.get(p.mac());
                    if (since != null && now - since > giveUpMs) {
                        pending.remove(p.mac());
                        pendingSince.remove(p.mac());
                        System.out.println("WARNING: giving up on catalog backup generation " + p.generation()
                                + " (" + e.getMessage() + "); its chunks may be on lost nodes");
                    }
                }
            }
        }
    }

    /** Fetches, decrypts and imports one backup. @return files added */
    private int merge(CatalogPointer p) throws IOException {
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        for (String hash : p.chunkHashes()) {
            blob.writeBytes(fetch(hash));
        }
        byte[] json = gunzip(open(blob.toByteArray(), p.encrypted()));
        CatalogSnapshot snapshot = GSON.fromJson(new String(json, StandardCharsets.UTF_8), CatalogSnapshot.class);
        if (snapshot == null || snapshot.generation() != p.generation() || snapshot.files() == null) {
            throw new IOException("catalog contents don't match their pointer");
        }
        int imported = coordinator.importCatalog(snapshot.files(), System.currentTimeMillis());
        if (snapshot.forgottenSnapshots() != null && !snapshot.forgottenSnapshots().isEmpty()) {
            coordinator.importForgotten(snapshot.forgottenSnapshots()); // before snapshots: forgotten ones stay gone
        }
        imported += coordinator.importSnapshots(snapshot.allSnapshots()); // none in backups made before snapshots existed
        return imported;
    }

    /** Takes a backup if the catalog changed and every reported backup has been merged. */
    void maybeBackUp() {
        long gen;
        synchronized (this) {
            if (!dirty || recovering || !pending.isEmpty()) {
                return; // never write a backup that could hide unmerged data
            }
            gen = Math.max(generation, maxSeenGeneration) + 1;
            dirty = false;
        }
        List<NodeInfo> targets = coordinator.selectPlacement(COPIES);
        if (targets.isEmpty()) {
            dirty = true;
            return;
        }
        lastBackupEpochMs = System.currentTimeMillis();
        try {
            CatalogSnapshot snapshot = CatalogSnapshot.packed(gen, System.currentTimeMillis(), store.exportCatalog(),
                    store.loadSnapshots(), store.forgottenSnapshots());
            byte[] blob = seal(gzip(GSON.toJson(snapshot).getBytes(StandardCharsets.UTF_8)));
            if ((blob.length + PIECE_BYTES - 1) / PIECE_BYTES > CatalogPointer.MAX_CHUNKS) {
                throw new IOException("catalog too large to back up (" + blob.length + " bytes)");
            }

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

            CatalogPointer pointer = CatalogPointer.sign(token, gen, snapshot.createdEpochMs(), encryptionKey != null, hashes);
            List<String> previous = currentChunks();
            synchronized (this) {
                generation = Math.max(generation, gen);
                known.add(pointer.mac());
                current = pointer;
                protectedChunks.addAll(hashes);
            }
            coordinator.putSetting(SETTING_GENERATION, Long.toString(gen));
            coordinator.putSetting(SETTING_POINTER, pointer.toJson());
            coordinator.catalogChunksChanged(previous, hashes);

            String json = pointer.toJson();
            for (NodeInfo n : coordinator.getNodes().values()) {
                if (n.getStatus() == NodeInfo.Status.UP) {
                    coordinator.enqueueTask(n.getNodeId(), NodeTask.storeCatalogPointer(json, coordinator.getConfig().taskTtlMs()));
                }
            }
            lastFailure = null;
            System.out.println("Catalog backup generation " + gen + ": " + snapshot.files().size() + " file(s), "
                    + blob.length + " bytes in " + hashes.size() + " chunk(s)");
        } catch (IOException | RuntimeException e) {
            dirty = true; // try again next interval
            System.out.println("WARNING: catalog backup failed: " + e.getMessage());
            lastFailure = "catalog backup failed at " + java.time.Instant.now() + ": " + e.getMessage();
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
            gcm.updateAAD("dfs-catalog-v1".getBytes(StandardCharsets.UTF_8));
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
            gcm.updateAAD("dfs-catalog-v1".getBytes(StandardCharsets.UTF_8));
            return gcm.doFinal(sealed, 12, sealed.length - 12);
        } catch (GeneralSecurityException e) {
            throw new IOException("catalog backup couldn't be decrypted (different cluster token, or tampered)", e);
        }
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    /** Decompresses with a size limit, so a malicious backup can't exhaust memory. */
    private static byte[] gunzip(byte[] data) throws IOException {
        try (InputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] out = gz.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, MAX_CATALOG_BYTES + 1));
            if (out.length > MAX_CATALOG_BYTES) {
                throw new IOException("catalog backup is larger than " + MAX_CATALOG_BYTES + " bytes");
            }
            return out;
        }
    }
}
