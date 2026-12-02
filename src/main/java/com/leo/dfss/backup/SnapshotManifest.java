package com.leo.dfss.backup;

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
import java.util.HexFormat;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What a backup snapshot contains: every file, directory and symbolic link under the backed-up
 * folder, with permissions and modification time, and each file's chunks in order. Stored
 * compressed and then encrypted by the client; the coordinator never sees it.
 *
 * Paths are relative, '/'-separated and checked on decoding (no "..", no absolute paths), so a
 * restore can't be made to write outside its target directory.
 */
public record SnapshotManifest(List<Entry> entries) {

    public enum Type { FILE, DIRECTORY, SYMLINK }

    /**
     * @param mode       POSIX permission bits (e.g. 0644)
     * @param chunks     a file's chunk hashes in order (empty otherwise)
     * @param linkTarget a symbolic link's target, as stored (null otherwise)
     */
    public record Entry(Type type, String path, int mode, long modifiedEpochMs, long size, List<String> chunks,
                        String linkTarget) {
    }

    private static final byte[] MAGIC = "DFSMANI1".getBytes(StandardCharsets.US_ASCII);
    /** Decoding refuses to allocate for absurd counts (each entry takes at least this many bytes). */
    private static final int MIN_ENTRY_BYTES = 1 + 4 + 4 + 8 + 8;
    private static final HexFormat HEX = HexFormat.of();

    /** @return the compressed binary form */
    public byte[] encode() {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(buf))) {
                out.write(MAGIC);
                out.writeInt(entries.size());
                for (Entry e : entries) {
                    out.writeByte(e.type().ordinal());
                    str(out, checkPath(e.path()));
                    out.writeInt(e.mode());
                    out.writeLong(e.modifiedEpochMs());
                    out.writeLong(e.size());
                    switch (e.type()) {
                        case FILE -> {
                            out.writeInt(e.chunks().size());
                            for (String h : e.chunks()) out.write(HEX.parseHex(ChunkHashes.requireValid(h)));
                        }
                        case SYMLINK -> str(out, e.linkTarget());
                        case DIRECTORY -> { }
                    }
                }
            }
            return buf.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e); // writing to memory can't fail
        }
    }

    /** @throws IllegalArgumentException if the data isn't a well-formed manifest */
    public static SnapshotManifest decode(byte[] compressed) {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(compressed)))) {
            byte[] magic = in.readNBytes(MAGIC.length);
            if (!java.util.Arrays.equals(magic, MAGIC)) throw new IllegalArgumentException("not a snapshot manifest");
            int count = in.readInt();
            if (count < 0 || count > 50_000_000) throw new IllegalArgumentException("bad entry count");
            List<Entry> entries = new ArrayList<>(Math.min(count, 1 << 16));
            for (int i = 0; i < count; i++) {
                int t = in.readUnsignedByte();
                if (t >= Type.values().length) throw new IllegalArgumentException("bad entry type");
                Type type = Type.values()[t];
                String path = checkPath(str(in));
                int mode = in.readInt();
                long mtime = in.readLong();
                long size = in.readLong();
                List<String> chunks = List.of();
                String target = null;
                if (type == Type.FILE) {
                    int n = in.readInt();
                    if (n < 0 || n > 10_000_000) throw new IllegalArgumentException("bad chunk count");
                    List<String> list = new ArrayList<>(Math.min(n, 1 << 16));
                    byte[] h = new byte[32];
                    for (int c = 0; c < n; c++) {
                        in.readFully(h);
                        list.add(HEX.formatHex(h));
                    }
                    chunks = list;
                } else if (type == Type.SYMLINK) {
                    target = str(in);
                    if (target == null || target.isEmpty() || target.indexOf('\0') >= 0) {
                        throw new IllegalArgumentException("bad link target");
                    }
                }
                if (size < 0) throw new IllegalArgumentException("bad size");
                entries.add(new Entry(type, path, mode, mtime, size, chunks, target));
            }
            if (in.read() != -1) throw new IllegalArgumentException("trailing data in manifest");
            return new SnapshotManifest(entries);
        } catch (EOFException e) {
            throw new IllegalArgumentException("truncated manifest");
        } catch (IOException e) {
            throw new IllegalArgumentException("unreadable manifest: " + e.getMessage());
        }
    }

    /**
     * @return {@code path} if it is a safe relative path: '/'-separated, no empty, "." or ".."
     * parts, not absolute, no NUL
     * @throws IllegalArgumentException otherwise
     */
    public static String checkPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("unsafe path in snapshot: " + path);
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw new IllegalArgumentException("unsafe path in snapshot: " + path);
            }
        }
        return path;
    }

    private static void str(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String str(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 65_536) throw new IllegalArgumentException("bad string length");
        return new String(in.readNBytes(len), StandardCharsets.UTF_8);
    }
}
