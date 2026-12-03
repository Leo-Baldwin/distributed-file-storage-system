package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.coordinator.FileMetadata;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A change to the catalog, as written in the replicated log. Every coordinator applies the same
 * commands in the same order, so each must be deterministic: anything that varies (IDs, clock
 * readings) is decided by the leader and carried inside the command.
 *
 * Encoded in a compact binary form; chunk hashes travel as raw 32-byte values, since one large
 * file's commit can carry hundreds of thousands of them.
 */
public sealed interface CatalogCommand {

    /** A new upload begins (the file is UPLOADING). */
    record InsertFile(FileMetadata file) implements CatalogCommand {
    }

    /** An upload completes. @param shardHashes per chunk, its k + m shard hashes; null for full copies */
    record CommitFile(String fileId, List<String> chunkHashes, List<List<String>> shardHashes, String manifestMac,
                      long committedEpochMs) implements CatalogCommand {
    }

    /** A node's identity and address (on registration, if anything changed). */
    record UpsertNode(MetadataStore.StoredNode node) implements CatalogCommand {
    }

    /** When nodes were last heard from, so a new leader knows how long a silent node has been gone. */
    record NodesSeen(Map<String, Long> lastSeenEpochMs) implements CatalogCommand {
    }

    record PutSetting(String key, String value) implements CatalogCommand {
    }

    /** A backup snapshot is recorded (also used to merge snapshots from a catalog backup). */
    record CommitSnapshot(CatalogSnapshot.SnapshotEntry snapshot) implements CatalogCommand {
    }

    /** Snapshots are forgotten (their chunks are no longer needed by them; garbage collection frees them). */
    record ForgetSnapshots(List<String> snapshotIds) implements CatalogCommand {
    }

    /** Files merged in from a catalog backup. */
    record ImportCatalog(List<CatalogSnapshot.FileEntry> files, long importedEpochMs) implements CatalogCommand {
    }

    // ------------------------------------------------------------------ encoding

    byte INSERT_FILE = 1, COMMIT_FILE = 2, UPSERT_NODE = 3, NODES_SEEN = 4, PUT_SETTING = 5, IMPORT_CATALOG = 6,
            COMMIT_SNAPSHOT = 7, FORGET_SNAPSHOTS = 8;

    static byte[] encode(CatalogCommand c) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(buf);
            switch (c) {
                case InsertFile i -> {
                    out.writeByte(INSERT_FILE);
                    FileMetadata f = i.file();
                    Codec.str(out, f.fileId());
                    Codec.str(out, f.fileName());
                    out.writeLong(f.totalSizeBytes());
                    out.writeInt(f.chunkSizeBytes());
                    Codec.str(out, f.status().name());
                    out.writeLong(f.createdEpochMs());
                    out.writeInt(f.copies());
                    out.writeInt(f.dataShards());
                    out.writeInt(f.parityShards());
                    out.writeBoolean(f.encrypted());
                }
                case CommitFile cf -> {
                    out.writeByte(COMMIT_FILE);
                    Codec.str(out, cf.fileId());
                    Codec.hashes(out, cf.chunkHashes());
                    out.writeBoolean(cf.shardHashes() != null);
                    if (cf.shardHashes() != null) Codec.stripes(out, cf.shardHashes());
                    Codec.str(out, cf.manifestMac());
                    out.writeLong(cf.committedEpochMs());
                }
                case UpsertNode u -> {
                    out.writeByte(UPSERT_NODE);
                    MetadataStore.StoredNode n = u.node();
                    Codec.str(out, n.nodeId());
                    Codec.str(out, n.host());
                    out.writeInt(n.port());
                    Codec.str(out, n.failureDomain());
                    out.writeLong(n.capacityBytes());
                    out.writeLong(n.freeBytes());
                    out.writeLong(n.lastSeenEpochMs());
                }
                case NodesSeen s -> {
                    out.writeByte(NODES_SEEN);
                    out.writeInt(s.lastSeenEpochMs().size());
                    for (Map.Entry<String, Long> e : s.lastSeenEpochMs().entrySet()) {
                        Codec.str(out, e.getKey());
                        out.writeLong(e.getValue());
                    }
                }
                case PutSetting p -> {
                    out.writeByte(PUT_SETTING);
                    Codec.str(out, p.key());
                    Codec.str(out, p.value());
                }
                case CommitSnapshot cs -> {
                    out.writeByte(COMMIT_SNAPSHOT);
                    CatalogSnapshot.SnapshotEntry s = cs.snapshot();
                    Codec.str(out, s.snapshotId());
                    out.writeLong(s.createdEpochMs());
                    Codec.str(out, s.label());
                    Codec.str(out, s.manifestMac());
                    out.writeInt(s.copies());
                    Codec.hashes(out, s.manifestHashes());
                    Codec.hashes(out, s.dataHashes());
                    Codec.str(out, s.forgetVerifier());
                }
                case ForgetSnapshots f -> {
                    out.writeByte(FORGET_SNAPSHOTS);
                    out.writeInt(f.snapshotIds().size());
                    for (String id : f.snapshotIds()) Codec.str(out, id);
                }
                case ImportCatalog ic -> {
                    out.writeByte(IMPORT_CATALOG);
                    out.writeLong(ic.importedEpochMs());
                    out.writeInt(ic.files().size());
                    for (CatalogSnapshot.FileEntry f : ic.files()) {
                        Codec.str(out, f.fileId());
                        Codec.str(out, f.name());
                        out.writeLong(f.sizeBytes());
                        out.writeInt(f.chunkSizeBytes());
                        out.writeInt(f.copies());
                        out.writeInt(f.dataShards());
                        out.writeInt(f.parityShards());
                        out.writeBoolean(f.encrypted());
                        Codec.str(out, f.manifestMac());
                        out.writeLong(f.createdEpochMs());
                        Codec.hashes(out, f.chunkHashes());
                        Codec.stripes(out, f.shardHashes());
                    }
                }
            }
            return buf.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e); // writing to memory can't fail
        }
    }

    /** @throws IllegalArgumentException if the bytes aren't a well-formed command */
    static CatalogCommand decode(byte[] bytes) {
        try {
            ByteBuffer in = ByteBuffer.wrap(bytes);
            CatalogCommand c = switch (in.get()) {
                case INSERT_FILE -> new InsertFile(new FileMetadata(Codec.str(in), Codec.str(in), in.getLong(),
                        in.getInt(), FileMetadata.Status.valueOf(Codec.str(in)), in.getLong(), in.getInt(), in.getInt(),
                        in.getInt(), Codec.bool(in)));
                case COMMIT_FILE -> {
                    String id = Codec.str(in);
                    List<String> chunks = Codec.hashes(in);
                    List<List<String>> shards = Codec.bool(in) ? Codec.stripes(in) : null;
                    yield new CommitFile(id, chunks, shards, Codec.str(in), in.getLong());
                }
                case UPSERT_NODE -> new UpsertNode(new MetadataStore.StoredNode(Codec.str(in), Codec.str(in), in.getInt(),
                        Codec.str(in), in.getLong(), in.getLong(), in.getLong()));
                case NODES_SEEN -> {
                    int n = Codec.count(in, 12);
                    Map<String, Long> seen = new LinkedHashMap<>();
                    for (int i = 0; i < n; i++) seen.put(Codec.str(in), in.getLong());
                    yield new NodesSeen(seen);
                }
                case PUT_SETTING -> new PutSetting(Codec.str(in), Codec.str(in));
                case FORGET_SNAPSHOTS -> {
                    int n = Codec.count(in, 4);
                    List<String> ids = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) ids.add(Codec.str(in));
                    yield new ForgetSnapshots(ids);
                }
                case COMMIT_SNAPSHOT -> new CommitSnapshot(new CatalogSnapshot.SnapshotEntry(Codec.str(in), in.getLong(),
                        Codec.str(in), Codec.str(in), in.getInt(), Codec.hashes(in), Codec.hashes(in), Codec.str(in)));
                case IMPORT_CATALOG -> {
                    long when = in.getLong();
                    int n = Codec.count(in, 40);
                    List<CatalogSnapshot.FileEntry> files = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) {
                        files.add(new CatalogSnapshot.FileEntry(Codec.str(in), Codec.str(in), in.getLong(), in.getInt(),
                                in.getInt(), in.getInt(), in.getInt(), Codec.bool(in), Codec.str(in), in.getLong(),
                                Codec.hashes(in), Codec.stripes(in)));
                    }
                    yield new ImportCatalog(files, when);
                }
                default -> throw new IllegalArgumentException("unknown catalog command");
            };
            if (in.hasRemaining()) throw new IllegalArgumentException("trailing bytes");
            return c;
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("truncated catalog command");
        }
    }

    /** Field encodings (an interface can't have private nested classes, hence a holder). */
    final class Codec {
        private static final HexFormat HEX = HexFormat.of();

        private Codec() {
        }

        static void str(DataOutputStream out, String s) throws IOException {
            if (s == null) {
                out.writeInt(-1);
                return;
            }
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            out.writeInt(b.length);
            out.write(b);
        }

        static String str(ByteBuffer in) {
            int len = in.getInt();
            if (len == -1) return null;
            if (len < 0 || len > in.remaining()) throw new IllegalArgumentException("bad string length");
            byte[] b = new byte[len];
            in.get(b);
            return new String(b, StandardCharsets.UTF_8);
        }

        static void hashes(DataOutputStream out, List<String> hashes) throws IOException {
            out.writeInt(hashes.size());
            for (String h : hashes) out.write(HEX.parseHex(ChunkHashes.requireValid(h)));
        }

        static List<String> hashes(ByteBuffer in) {
            int n = count(in, 32);
            List<String> list = new ArrayList<>(n);
            byte[] b = new byte[32];
            for (int i = 0; i < n; i++) {
                in.get(b);
                list.add(HEX.formatHex(b));
            }
            return list;
        }

        static void stripes(DataOutputStream out, List<List<String>> stripes) throws IOException {
            out.writeInt(stripes.size());
            for (List<String> s : stripes) hashes(out, s);
        }

        static List<List<String>> stripes(ByteBuffer in) {
            int n = count(in, 4);
            List<List<String>> list = new ArrayList<>(n);
            for (int i = 0; i < n; i++) list.add(hashes(in));
            return list;
        }

        /** Reads a count, rejecting one that couldn't fit in the remaining bytes. */
        static int count(ByteBuffer in, int minBytesEach) {
            int n = in.getInt();
            if (n < 0 || n > in.remaining() / minBytesEach) throw new IllegalArgumentException("bad count");
            return n;
        }

        static boolean bool(ByteBuffer in) {
            byte b = in.get();
            if (b != 0 && b != 1) throw new IllegalArgumentException("bad boolean");
            return b == 1;
        }
    }
}
