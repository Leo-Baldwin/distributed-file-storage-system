package com.leo.dfss.backup;

import com.leo.dfss.common.ChunkHashes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotManifestTest {

    private static final String H = ChunkHashes.sha256Hex(new byte[]{1});

    @Test
    void entriesSurviveEncoding() {
        SnapshotManifest m = new SnapshotManifest(List.of(
                new SnapshotManifest.Entry(SnapshotManifest.Type.DIRECTORY, "docs", 0755, 1000, 0, List.of(), null),
                new SnapshotManifest.Entry(SnapshotManifest.Type.FILE, "docs/a b.txt", 0600, 2000, 5, List.of(H, H), null),
                new SnapshotManifest.Entry(SnapshotManifest.Type.SYMLINK, "link", 0777, 3000, 0, List.of(), "docs/a b.txt")));
        assertEquals(m, SnapshotManifest.decode(m.encode()));
    }

    @Test
    void pathsThatCouldEscapeTheRestoreFolder_areRefused() {
        for (String bad : List.of("../etc/passwd", "/abs", "a/../../b", "a//b", ".", "a/./b", "", "trailing/", "nul\0x")) {
            assertThrows(IllegalArgumentException.class, () -> SnapshotManifest.checkPath(bad), bad);
        }
        assertEquals("a/b c/d", SnapshotManifest.checkPath("a/b c/d"));
    }

    @Test
    void garbage_isRejected_notMisread() {
        assertThrows(IllegalArgumentException.class, () -> SnapshotManifest.decode(new byte[]{1, 2, 3}));
        byte[] good = new SnapshotManifest(List.of(
                new SnapshotManifest.Entry(SnapshotManifest.Type.FILE, "f", 0644, 1, 1, List.of(H), null))).encode();
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotManifest.decode(java.util.Arrays.copyOf(good, good.length - 4)));
    }
}
