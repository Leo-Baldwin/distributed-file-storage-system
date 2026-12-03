package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * A compact binary form of every snapshot record, for the catalog backup. Consecutive snapshots of
 * a folder share almost all their chunks, so each distinct hash is stored once (32 bytes) and
 * snapshots refer to hashes by index (usually 1 to 3 bytes), instead of 64 hex characters per
 * reference per snapshot.
 */
public final class SnapshotTable {

    private static final byte[] MAGIC = "DFSSNT2".getBytes(StandardCharsets.US_ASCII);
    /** Tables written before snapshots had forget locks. */
    private static final byte[] MAGIC_V1 = "DFSSNT1".getBytes(StandardCharsets.US_ASCII);
    private static final HexFormat HEX = HexFormat.of();

    private SnapshotTable() {
    }

    public static byte[] encode(List<CatalogSnapshot.SnapshotEntry> snapshots) {
        try {
            Map<String, Integer> index = new HashMap<>();
            List<String> table = new ArrayList<>();
            for (CatalogSnapshot.SnapshotEntry s : snapshots) {
                for (List<String> list : List.of(s.manifestHashes(), s.dataHashes())) {
                    for (String h : list) {
                        if (index.putIfAbsent(h, table.size()) == null) table.add(h);
                    }
                }
            }
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(buf);
            out.write(MAGIC);
            out.writeInt(table.size());
            for (String h : table) out.write(HEX.parseHex(ChunkHashes.requireValid(h)));
            out.writeInt(snapshots.size());
            for (CatalogSnapshot.SnapshotEntry s : snapshots) {
                str(out, s.snapshotId());
                out.writeLong(s.createdEpochMs());
                str(out, s.label());
                str(out, s.manifestMac());
                out.writeInt(s.copies());
                for (List<String> list : List.of(s.manifestHashes(), s.dataHashes())) {
                    varint(out, list.size());
                    for (String h : list) varint(out, index.get(h));
                }
                str(out, s.forgetVerifier() == null ? "" : s.forgetVerifier());
            }
            return buf.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e); // writing to memory can't fail
        }
    }

    /** @throws IllegalArgumentException if the data isn't a well-formed table */
    public static List<CatalogSnapshot.SnapshotEntry> decode(byte[] data) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            byte[] magic = in.readNBytes(MAGIC.length);
            boolean v1 = java.util.Arrays.equals(magic, MAGIC_V1);
            if (!v1 && !java.util.Arrays.equals(magic, MAGIC)) {
                throw new IllegalArgumentException("not a snapshot table");
            }
            int n = in.readInt();
            if (n < 0 || n > data.length / 32) throw new IllegalArgumentException("bad hash count");
            List<String> table = new ArrayList<>(n);
            byte[] h = new byte[32];
            for (int i = 0; i < n; i++) {
                in.readFully(h);
                table.add(HEX.formatHex(h));
            }
            int count = in.readInt();
            if (count < 0 || count > data.length) throw new IllegalArgumentException("bad snapshot count");
            List<CatalogSnapshot.SnapshotEntry> out = new ArrayList<>(Math.min(count, 1 << 16));
            for (int i = 0; i < count; i++) {
                String id = str(in);
                long created = in.readLong();
                String label = str(in);
                String mac = str(in);
                int copies = in.readInt();
                List<List<String>> lists = new ArrayList<>(2);
                for (int l = 0; l < 2; l++) {
                    int size = varint(in);
                    if (size > data.length) throw new IllegalArgumentException("bad list size");
                    List<String> list = new ArrayList<>(Math.min(size, 1 << 16));
                    for (int k = 0; k < size; k++) {
                        int idx = varint(in);
                        if (idx >= table.size()) throw new IllegalArgumentException("bad hash index");
                        list.add(table.get(idx));
                    }
                    lists.add(list);
                }
                String verifier = v1 ? "" : str(in);
                out.add(new CatalogSnapshot.SnapshotEntry(id, created, label, mac, copies, lists.get(0), lists.get(1),
                        verifier.isEmpty() ? null : verifier));
            }
            if (in.read() != -1) throw new IllegalArgumentException("trailing data");
            return out;
        } catch (EOFException e) {
            throw new IllegalArgumentException("truncated snapshot table");
        } catch (IOException e) {
            throw new IllegalArgumentException("unreadable snapshot table");
        }
    }

    private static void str(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        varint(out, b.length);
        out.write(b);
    }

    private static String str(DataInputStream in) throws IOException {
        int len = varint(in);
        if (len > 65_536) throw new IllegalArgumentException("bad string length");
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** 7 bits per byte, low first; the high bit says "more follows". */
    private static void varint(DataOutputStream out, int v) throws IOException {
        while ((v & ~0x7F) != 0) {
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.writeByte(v);
    }

    private static int varint(DataInputStream in) throws IOException {
        int v = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = in.readUnsignedByte();
            v |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                if (v < 0) throw new IllegalArgumentException("bad number");
                return v;
            }
        }
        throw new IllegalArgumentException("bad number");
    }
}
