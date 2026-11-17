package com.leo.dfss.common;

/**
 * Reed–Solomon erasure coding over GF(2^8), implemented from scratch.
 *
 * Data is split into {@code k} equal-sized data shards, and {@code m} parity shards are computed
 * from them. Any {@code k} of the {@code k + m} shards are enough to rebuild all of them, so up
 * to {@code m} shards (and the hosts holding them) can be lost.
 *
 * Construction (the standard "systematic Vandermonde" approach):
 * - V is the (k+m) x k Vandermonde matrix V[r][c] = r^c over GF(2^8). Any k of its rows are
 *   linearly independent because the r values are distinct.
 * - E = V x inverse(top k rows of V). Its top k rows are the identity, so data shards are stored
 *   as-is (reads that find all data shards need no decoding); its bottom m rows produce parity.
 *   Multiplying by an invertible matrix preserves "any k rows are independent", so any k shards
 *   still determine the rest.
 * - Decoding inverts the k rows of E belonging to the shards that are present.
 *
 * Field arithmetic uses the primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D) with
 * generator 2, via log/exp tables and a full 256 x 256 multiplication table for speed.
 */
public final class ReedSolomon {

    // Vandermonde rows need distinct field elements, of which GF(2^8) has 256
    public static final int MAX_TOTAL_SHARDS = 256;

    private static final int POLY = 0x11D;
    static final int[] EXP = new int[512];
    static final int[] LOG = new int[256];
    private static final byte[][] MUL = new byte[256][256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= POLY;
            }
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255]; // so mul can index log[a] + log[b] without a modulo
        }
        for (int a = 0; a < 256; a++) {
            for (int b = 0; b < 256; b++) {
                MUL[a][b] = (byte) mulSlow(a, b);
            }
        }
    }

    private final int dataShards;
    private final int parityShards;
    private final byte[][] encodeMatrix; // (k+m) x k, top k rows = identity

    public ReedSolomon(int dataShards, int parityShards) {
        if (dataShards < 1 || parityShards < 1 || dataShards + parityShards > MAX_TOTAL_SHARDS) {
            throw new IllegalArgumentException("need k >= 1, m >= 1 and k + m <= " + MAX_TOTAL_SHARDS
                    + " (got " + dataShards + "+" + parityShards + ")");
        }
        this.dataShards = dataShards;
        this.parityShards = parityShards;
        byte[][] vandermonde = vandermonde(dataShards + parityShards, dataShards);
        byte[][] top = subMatrix(vandermonde, 0, dataShards);
        this.encodeMatrix = multiply(vandermonde, invert(top));
    }

    public int dataShards() {
        return dataShards;
    }

    public int parityShards() {
        return parityShards;
    }

    public int totalShards() {
        return dataShards + parityShards;
    }

    // ------------------------------------------------------------------ splitting

    /** Size of each shard for {@code length} bytes of data: ceil(length / k), at least 1. */
    public int shardSize(int length) {
        return Math.max(1, (length + dataShards - 1) / dataShards);
    }

    /**
     * Splits {@code data} into k data shards (zero-padded to equal size) and computes m parity
     * shards.
     *
     * @return k + m shards, data first
     */
    public byte[][] encode(byte[] data) {
        int size = shardSize(data.length);
        byte[][] shards = new byte[totalShards()][size];
        for (int i = 0; i < dataShards; i++) {
            int from = i * size;
            if (from < data.length) {
                System.arraycopy(data, from, shards[i], 0, Math.min(size, data.length - from));
            }
        }
        computeParity(shards);
        return shards;
    }

    /**
     * Joins the data shards back into the original bytes.
     *
     * @param shards all k + m shards (as returned by {@link #reconstruct}); only the data ones are read
     * @param length the original data length (to drop the padding)
     */
    public byte[] join(byte[][] shards, int length) {
        byte[] out = new byte[length];
        int size = shards[0].length;
        for (int i = 0; i < dataShards && i * size < length; i++) {
            System.arraycopy(shards[i], 0, out, i * size, Math.min(size, length - i * size));
        }
        return out;
    }

    // ------------------------------------------------------------------ coding

    /** Fills shards[k..k+m-1] with parity computed from shards[0..k-1]. */
    public void computeParity(byte[][] shards) {
        int size = shards[0].length;
        for (int p = 0; p < parityShards; p++) {
            byte[] out = shards[dataShards + p];
            java.util.Arrays.fill(out, (byte) 0);
            byte[] row = encodeMatrix[dataShards + p];
            for (int c = 0; c < dataShards; c++) {
                byte[] mulRow = MUL[row[c] & 0xFF];
                byte[] in = shards[c];
                for (int b = 0; b < size; b++) {
                    out[b] ^= mulRow[in[b] & 0xFF];
                }
            }
        }
    }

    /**
     * Rebuilds missing shards in place.
     *
     * @param shards  k + m slots; present shards non-null and all the same length, missing ones null
     * @throws IllegalArgumentException if fewer than k shards are present
     */
    public void reconstruct(byte[][] shards) {
        if (shards.length != totalShards()) {
            throw new IllegalArgumentException("expected " + totalShards() + " shard slots, got " + shards.length);
        }
        int[] present = new int[dataShards];
        int found = 0;
        int size = -1;
        for (int i = 0; i < shards.length && found < dataShards; i++) {
            if (shards[i] != null) {
                if (size >= 0 && shards[i].length != size) {
                    throw new IllegalArgumentException("shards differ in length");
                }
                size = shards[i].length;
                present[found++] = i;
            }
        }
        if (found < dataShards) {
            throw new IllegalArgumentException("need " + dataShards + " shards to reconstruct, only " + found + " present");
        }

        boolean dataMissing = false;
        for (int i = 0; i < dataShards; i++) {
            dataMissing |= shards[i] == null;
        }
        if (dataMissing) {
            // Rows of E for the shards we have; inverting gives data = inverse x present
            byte[][] sub = new byte[dataShards][];
            for (int r = 0; r < dataShards; r++) {
                sub[r] = encodeMatrix[present[r]];
            }
            byte[][] decode = invert(sub);
            for (int d = 0; d < dataShards; d++) {
                if (shards[d] != null) {
                    continue;
                }
                byte[] out = new byte[size];
                for (int r = 0; r < dataShards; r++) {
                    byte[] mulRow = MUL[decode[d][r] & 0xFF];
                    byte[] in = shards[present[r]];
                    for (int b = 0; b < size; b++) {
                        out[b] ^= mulRow[in[b] & 0xFF];
                    }
                }
                shards[d] = out;
            }
        }
        // With all data shards known, any missing parity is just re-encoded
        boolean parityMissing = false;
        for (int p = dataShards; p < totalShards(); p++) {
            parityMissing |= shards[p] == null;
        }
        if (parityMissing) {
            byte[][] parity = new byte[totalShards()][];
            System.arraycopy(shards, 0, parity, 0, dataShards);
            for (int p = dataShards; p < totalShards(); p++) {
                parity[p] = new byte[size];
            }
            computeParity(parity);
            for (int p = dataShards; p < totalShards(); p++) {
                if (shards[p] == null) {
                    shards[p] = parity[p];
                }
            }
        }
    }

    // ------------------------------------------------------------------ GF(2^8)

    static int mul(int a, int b) {
        return MUL[a][b] & 0xFF;
    }

    private static int mulSlow(int a, int b) {
        return (a == 0 || b == 0) ? 0 : EXP[LOG[a] + LOG[b]];
    }

    static int inverse(int a) {
        if (a == 0) {
            throw new ArithmeticException("0 has no inverse in GF(2^8)");
        }
        return EXP[255 - LOG[a]];
    }

    /** a^n in GF(2^8), with 0^0 = 1. */
    static int pow(int a, int n) {
        if (n == 0) return 1;
        if (a == 0) return 0;
        return EXP[(LOG[a] * n) % 255];
    }

    // ------------------------------------------------------------------ matrices

    private static byte[][] vandermonde(int rows, int cols) {
        byte[][] m = new byte[rows][cols];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                m[r][c] = (byte) pow(r, c);
            }
        }
        return m;
    }

    private static byte[][] subMatrix(byte[][] m, int fromRow, int toRow) {
        byte[][] out = new byte[toRow - fromRow][];
        for (int r = fromRow; r < toRow; r++) {
            out[r - fromRow] = m[r].clone();
        }
        return out;
    }

    static byte[][] multiply(byte[][] a, byte[][] b) {
        int rows = a.length, inner = b.length, cols = b[0].length;
        byte[][] out = new byte[rows][cols];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                int v = 0;
                for (int i = 0; i < inner; i++) {
                    v ^= mul(a[r][i] & 0xFF, b[i][c] & 0xFF);
                }
                out[r][c] = (byte) v;
            }
        }
        return out;
    }

    /** Gauss–Jordan elimination over GF(2^8). */
    static byte[][] invert(byte[][] matrix) {
        int n = matrix.length;
        int[][] work = new int[n][2 * n];
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                work[r][c] = matrix[r][c] & 0xFF;
            }
            work[r][n + r] = 1;
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            while (pivot < n && work[pivot][col] == 0) {
                pivot++;
            }
            if (pivot == n) {
                throw new IllegalArgumentException("matrix is singular");
            }
            int[] tmp = work[col];
            work[col] = work[pivot];
            work[pivot] = tmp;

            int scale = inverse(work[col][col]);
            for (int c = 0; c < 2 * n; c++) {
                work[col][c] = mul(work[col][c], scale);
            }
            for (int r = 0; r < n; r++) {
                if (r != col && work[r][col] != 0) {
                    int factor = work[r][col];
                    for (int c = 0; c < 2 * n; c++) {
                        work[r][c] ^= mul(factor, work[col][c]);
                    }
                }
            }
        }
        byte[][] out = new byte[n][n];
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                out[r][c] = (byte) work[r][n + c];
            }
        }
        return out;
    }
}
