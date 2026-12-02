package com.leo.dfss.common;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ContentChunkerTest {

    private static final ContentChunker.Sizes SMALL = new ContentChunker.Sizes(2048, 8192, 32768);

    private static List<byte[]> chunk(byte[] data, byte[] seed, ContentChunker.Sizes sizes) throws IOException {
        return chunk(new ByteArrayInputStream(data), seed, sizes);
    }

    private static List<byte[]> chunk(InputStream in, byte[] seed, ContentChunker.Sizes sizes) throws IOException {
        ContentChunker c = new ContentChunker(in, seed, sizes);
        List<byte[]> out = new ArrayList<>();
        for (byte[] x; (x = c.next()) != null; ) out.add(x);
        return out;
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static Set<String> hashes(List<byte[]> chunks) {
        Set<String> s = new HashSet<>();
        for (byte[] c : chunks) s.add(ChunkHashes.sha256Hex(c));
        return s;
    }

    @Test
    void theCuttingRuleNeverChanges() throws IOException {
        // Backups de-duplicate only against chunks cut the same way: if this fails, the rule
        // changed and every existing backup would have to be uploaded again
        byte[] data = new byte[1 << 20];
        new Random(20261202L).nextBytes(data);
        List<Integer> lens = chunk(data, ContentChunker.publicSeed(), SMALL).stream().map(c -> c.length).toList();
        assertEquals(110, lens.size());
        assertEquals(List.of(11563, 9001, 8558, 11072, 8213, 9046, 11440, 10489, 10747, 5651, 3734, 11201),
                lens.subList(0, 12));
    }

    @Test
    void chunks_putBackTogether_areExactlyTheInput_withSizesInBounds() throws IOException {
        byte[] data = random(3_000_000, 1);
        List<byte[]> chunks = chunk(data, ContentChunker.publicSeed(), SMALL);
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (int i = 0; i < chunks.size(); i++) {
            joined.writeBytes(chunks.get(i));
            assertTrue(chunks.get(i).length <= SMALL.max());
            if (i < chunks.size() - 1) assertTrue(chunks.get(i).length >= SMALL.min(), "only the last may be short");
        }
        assertArrayEquals(data, joined.toByteArray());
        double average = (double) data.length / chunks.size();
        assertTrue(average > SMALL.avg() * 0.75 && average < SMALL.avg() * 1.5, "average " + average);
    }

    @Test
    void anInsertion_onlyChangesTheChunksAroundIt() throws IOException {
        byte[] original = random(4_000_000, 2);
        byte[] edited = new byte[original.length + 100];
        int at = 1_234_567;
        System.arraycopy(original, 0, edited, 0, at);
        System.arraycopy(random(100, 3), 0, edited, at, 100);
        System.arraycopy(original, at, edited, at + 100, original.length - at);

        Set<String> before = hashes(chunk(original, ContentChunker.publicSeed(), SMALL));
        List<byte[]> after = chunk(edited, ContentChunker.publicSeed(), SMALL);
        long changed = after.stream().filter(c -> !before.contains(ChunkHashes.sha256Hex(c))).count();
        assertTrue(changed <= 2, "an insertion should only change the chunk(s) around it, but " + changed
                + " of " + after.size() + " changed");
    }

    @Test
    void aDifferentSeed_cutsElsewhere() throws IOException {
        byte[] data = random(1_000_000, 4);
        byte[] otherSeed = random(32, 5);
        assertNotEquals(chunk(data, ContentChunker.publicSeed(), SMALL).stream().map(c -> c.length).toList(),
                chunk(data, otherSeed, SMALL).stream().map(c -> c.length).toList());
    }

    @Test
    void smallAndEmptyInputs() throws IOException {
        assertEquals(0, chunk(new byte[0], ContentChunker.publicSeed(), SMALL).size());
        List<byte[]> one = chunk(random(1000, 6), ContentChunker.publicSeed(), SMALL);
        assertEquals(1, one.size());
        assertEquals(1000, one.get(0).length);
        // a run of identical bytes never satisfies the cut test: cut at the maximum
        List<byte[]> zeros = chunk(new byte[100_000], ContentChunker.publicSeed(), SMALL);
        assertEquals(SMALL.max(), zeros.get(0).length);
    }

    @Test
    void aStreamThatTricklesInBytes_isCutTheSameWay() throws IOException {
        byte[] data = random(500_000, 7);
        InputStream trickle = new ByteArrayInputStream(data) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 37)); // short reads, as from a network or pipe
            }
        };
        assertEquals(chunk(data, ContentChunker.publicSeed(), SMALL).stream().map(ChunkHashes::sha256Hex).toList(),
                chunk(trickle, ContentChunker.publicSeed(), SMALL).stream().map(ChunkHashes::sha256Hex).toList());
    }
}
