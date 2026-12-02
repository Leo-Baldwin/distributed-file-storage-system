package com.leo.dfss.common;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Content-defined chunking: cuts a stream where its content says to, not at fixed offsets, so
 * inserting or deleting bytes only changes the chunks around the edit and everything else still
 * de-duplicates. Used for backups, where files change a little between snapshots.
 *
 * The method follows FastCDC (Xia et al., USENIX ATC 2016):
 * <ul>
 *   <li>A gear hash rolls over the bytes: {@code fp = (fp << 1) + gear[byte]}. Each bit of fp
 *       depends on the last 64 bytes at most, so it acts as a sliding-window fingerprint.</li>
 *   <li>A cut is made where the fingerprint's top bits are all zero. The top bits are used
 *       because they depend on the most recent 64 bytes; the low bits depend on only a few.</li>
 *   <li>Nothing is cut before {@code min}, and a cut is forced at {@code max}.</li>
 *   <li>"Normalised chunking": before the average size a stricter test (2 more bits) is used,
 *       after it a looser one (2 fewer bits), which keeps sizes clustered around the average.</li>
 * </ul>
 *
 * The 256-entry gear table is derived from a seed (secret, from the data key) so that chunk
 * boundaries can't be predicted by someone without the key. <b>The algorithm and its derivation
 * must never change</b>: existing backups de-duplicate only against chunks cut the same way
 * ({@code ContentChunkerTest} pins a known answer).
 */
public final class ContentChunker {

    /** Chunk size limits; {@code avg} must be a power of two. */
    public record Sizes(int min, int avg, int max) {
        /** For backups: 256 KiB to 4 MiB, about 1 MiB on average. */
        public static final Sizes BACKUP = new Sizes(256 * 1024, 1024 * 1024, 4 * 1024 * 1024);

        public Sizes {
            if (min < 64 || Integer.bitCount(avg) != 1 || !(min < avg && avg < max)) {
                throw new IllegalArgumentException("need 64 <= min < avg < max, avg a power of two");
            }
        }
    }

    /** The seed used when there is no data key (unencrypted backups). */
    public static byte[] publicSeed() {
        try {
            return MessageDigest.getInstance("SHA-256").digest("dfs public content chunking v1".getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private final InputStream in;
    private final Sizes sizes;
    private final long[] gear;
    private final long maskStrict;
    private final long maskLoose;
    private final byte[] buf;
    private int filled;
    private boolean eof;

    public ContentChunker(InputStream in, byte[] seed, Sizes sizes) {
        this.in = in;
        this.sizes = sizes;
        this.gear = gearTable(seed);
        int bits = Integer.numberOfTrailingZeros(sizes.avg());
        this.maskStrict = topBits(bits + 2);
        this.maskLoose = topBits(Math.max(1, bits - 2));
        this.buf = new byte[sizes.max()];
    }

    /** @return the next chunk, or null at the end of the stream */
    public byte[] next() throws IOException {
        fill();
        if (filled == 0) {
            return null;
        }
        int cut = cutPoint(buf, filled);
        byte[] chunk = Arrays.copyOf(buf, cut);
        System.arraycopy(buf, cut, buf, 0, filled - cut);
        filled -= cut;
        return chunk;
    }

    private void fill() throws IOException {
        while (!eof && filled < buf.length) {
            int n = in.read(buf, filled, buf.length - filled);
            if (n < 0) {
                eof = true;
            } else {
                filled += n;
            }
        }
    }

    /** @return where the chunk starting at 0 ends, given {@code n} bytes available */
    int cutPoint(byte[] data, int n) {
        if (n <= sizes.min()) {
            return n; // too little left to cut: it's the final chunk
        }
        int end = Math.min(n, sizes.max());
        int normal = Math.min(end, sizes.avg());
        long fp = 0;
        int i = sizes.min();
        for (; i < normal; i++) {
            fp = (fp << 1) + gear[data[i] & 0xFF];
            if ((fp & maskStrict) == 0) return i + 1;
        }
        for (; i < end; i++) {
            fp = (fp << 1) + gear[data[i] & 0xFF];
            if ((fp & maskLoose) == 0) return i + 1;
        }
        return end;
    }

    private static long topBits(int count) {
        return count >= 64 ? -1L : -(1L << (64 - count));
    }

    /** gear[i] = the first 8 bytes of HMAC-SHA256(seed, "gear" || i), big-endian. */
    static long[] gearTable(byte[] seed) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(seed, "HmacSHA256"));
            long[] table = new long[256];
            for (int i = 0; i < 256; i++) {
                mac.update("gear".getBytes(StandardCharsets.US_ASCII));
                mac.update((byte) i);
                byte[] h = mac.doFinal();
                long v = 0;
                for (int b = 0; b < 8; b++) v = (v << 8) | (h[b] & 0xFF);
                table[i] = v;
            }
            return table;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
