package com.leo.dfss.common;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ReedSolomonTest {

    // ------------------------------------------------------------------ field arithmetic

    @Test
    void field_reducesByThePolynomial0x11D() {
        // x^8 mod (x^8 + x^4 + x^3 + x^2 + 1) = x^4 + x^3 + x^2 + 1 = 0x1D
        assertEquals(0x1D, ReedSolomon.EXP[8]);
        assertEquals(0x3A, ReedSolomon.EXP[9]); // 0x1D * 2, no reduction needed
    }

    @Test
    void two_generatesEveryNonZeroElement() {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 255; i++) {
            seen.add(ReedSolomon.EXP[i]);
        }
        assertEquals(255, seen.size());
        assertFalse(seen.contains(0));
    }

    @Test
    void everyNonZeroElement_hasAnInverse_andMultiplicationDistributes() {
        for (int a = 1; a < 256; a++) {
            assertEquals(1, ReedSolomon.mul(a, ReedSolomon.inverse(a)), "a=" + a);
        }
        Random rnd = new Random(1);
        for (int i = 0; i < 10_000; i++) {
            int a = rnd.nextInt(256), b = rnd.nextInt(256), c = rnd.nextInt(256);
            assertEquals(ReedSolomon.mul(a, b ^ c), ReedSolomon.mul(a, b) ^ ReedSolomon.mul(a, c));
            assertEquals(ReedSolomon.mul(a, b), ReedSolomon.mul(b, a));
        }
    }

    @Test
    void matrixInverse_timesMatrix_isIdentity() {
        byte[][] m = {{1, 2, 3}, {4, 5, 6}, {7, 8, 10}};
        byte[][] product = ReedSolomon.multiply(ReedSolomon.invert(m), m);
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                assertEquals(r == c ? 1 : 0, product[r][c] & 0xFF);
            }
        }
    }

    // ------------------------------------------------------------------ coding

    @Test
    void handComputedVector_k2m1() {
        // V rows for r = 0,1,2: [1,0], [1,1], [1,2]. inverse(top) = [[1,0],[1,1]] (it is its own
        // inverse in characteristic 2). Parity row = [1,2] x inverse = [1^2, 2] = [3, 2].
        // So parity = 3*d0 XOR 2*d1.
        ReedSolomon rs = new ReedSolomon(2, 1);
        assertEquals(1, rs.encode(new byte[]{1, 1})[2][0] & 0xFF);       // 3 ^ 2
        assertEquals(0x30, rs.encode(new byte[]{0x10, 0})[2][0] & 0xFF); // 3 * 0x10
        assertEquals(0x20, rs.encode(new byte[]{0, 0x10})[2][0] & 0xFF); // 2 * 0x10
    }

    @Test
    void encoding_isSystematic_dataShardsAreThePlainData() {
        ReedSolomon rs = new ReedSolomon(4, 2);
        byte[] data = random(1000, 2);
        byte[][] shards = rs.encode(data);
        assertEquals(250, shards[0].length);
        for (int i = 0; i < 4; i++) {
            assertArrayEquals(Arrays.copyOfRange(data, i * 250, (i + 1) * 250), shards[i]);
        }
    }

    @Test
    void k4m2_survivesEveryPossibleLossOfUpToTwoShards() {
        assertEveryErasurePatternRecovers(4, 2, 1003);
    }

    @Test
    void k6m3_survivesEveryPossibleLossOfUpToThreeShards() {
        assertEveryErasurePatternRecovers(6, 3, 4_000);
    }

    @Test
    void wideCodes_recoverFromRandomLosses() {
        ReedSolomon rs = new ReedSolomon(10, 4);
        Random rnd = new Random(3);
        byte[] data = random(10_007, 4);
        byte[][] original = rs.encode(data);
        for (int trial = 0; trial < 200; trial++) {
            byte[][] shards = copy(original);
            int lost = 0;
            while (lost < 4) { // exactly 4 distinct shards lost every trial
                int i = rnd.nextInt(14);
                if (shards[i] != null) {
                    shards[i] = null;
                    lost++;
                }
            }
            rs.reconstruct(shards);
            assertTrue(Arrays.deepEquals(original, shards));
            assertArrayEquals(data, rs.join(shards, data.length));
        }
    }

    @Test
    void edgeCases_k1_widestCode_andAllZeroData() {
        // k = 1 is plain replication: every shard is a copy of the data
        ReedSolomon one = new ReedSolomon(1, 3);
        byte[] d = random(50, 9);
        for (byte[] shard : one.encode(d)) assertArrayEquals(d, shard);

        // The widest code the field allows: 256 shards, lose all 64 parity-sized slots at random
        ReedSolomon wide = new ReedSolomon(192, 64);
        byte[] data = random(192 * 7 + 3, 10);
        byte[][] original = wide.encode(data);
        byte[][] shards = copy(original);
        Random rnd = new Random(11);
        int lost = 0;
        while (lost < 64) {
            int i = rnd.nextInt(256);
            if (shards[i] != null) { shards[i] = null; lost++; }
        }
        wide.reconstruct(shards);
        assertArrayEquals(data, wide.join(shards, data.length));

        // All-zero data gives all-zero shards (identical content, hence identical hashes)
        for (byte[] shard : new ReedSolomon(4, 2).encode(new byte[1000])) {
            assertArrayEquals(new byte[250], shard);
        }
    }

    @Test
    void tooManyLosses_isAnError_notWrongData() {
        ReedSolomon rs = new ReedSolomon(4, 2);
        byte[][] shards = rs.encode(random(100, 5));
        shards[0] = shards[2] = shards[5] = null;
        assertThrows(IllegalArgumentException.class, () -> rs.reconstruct(shards));
    }

    @Test
    void join_dropsPadding_forAwkwardLengths() {
        ReedSolomon rs = new ReedSolomon(3, 2);
        for (int len : new int[]{0, 1, 2, 3, 4, 100, 101}) {
            byte[] data = random(len, len);
            assertArrayEquals(data, rs.join(rs.encode(data), len), "length " + len);
        }
    }

    @Test
    void invalidParameters_areRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ReedSolomon(0, 2));
        assertThrows(IllegalArgumentException.class, () -> new ReedSolomon(4, 0));
        assertThrows(IllegalArgumentException.class, () -> new ReedSolomon(200, 100));
    }

    // ------------------------------------------------------------------ helpers

    private static void assertEveryErasurePatternRecovers(int k, int m, int length) {
        ReedSolomon rs = new ReedSolomon(k, m);
        byte[] data = random(length, k * 31L + m);
        byte[][] original = rs.encode(data);
        int n = k + m;
        int patterns = 0;
        for (int mask = 0; mask < (1 << n); mask++) {
            if (Integer.bitCount(mask) > m) continue;
            byte[][] shards = copy(original);
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) shards[i] = null;
            }
            rs.reconstruct(shards);
            assertTrue(Arrays.deepEquals(original, shards), "pattern " + Integer.toBinaryString(mask));
            assertArrayEquals(data, rs.join(shards, length));
            patterns++;
        }
        assertTrue(patterns > n); // sanity: we really tried many patterns
    }

    private static byte[][] copy(byte[][] shards) {
        byte[][] out = new byte[shards.length][];
        for (int i = 0; i < shards.length; i++) out[i] = shards[i].clone();
        return out;
    }

    private static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }
}
