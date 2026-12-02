package com.leo.dfss.integration;

import com.leo.dfss.client.DownloadOrchestratorClient;
import com.leo.dfss.client.UploadOrchestratorClient;
import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.DataKeys;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4: storage hosts and the Coordinator only ever see ciphertext.
 */
class EncryptionTest {

    static final String SECRET_NAME = "my-private-diary-2026.txt";
    static final String SECRET_TEXT = "Dear diary, today I DID SOMETHING SECRET. ";

    @TempDir
    Path tempDir;

    private TestCluster cluster;
    private final DataKeys keys = DataKeys.generate();

    @AfterEach
    void stop() {
        if (cluster != null) cluster.close();
    }

    private ClientConfig client(DataKeys k) {
        return cluster.client().withChunkSize(64 * 1024).withKeys(k);
    }

    private Path secretFile() throws IOException {
        Path dir = Files.createDirectories(tempDir.resolve("source"));
        return Files.writeString(dir.resolve(SECRET_NAME), SECRET_TEXT.repeat(5_000)); // ~210 KB, several chunks
    }

    @Test
    void neitherContentsNorNames_appearAnywhereTheClusterStoresData() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 6);
        Path input = secretFile();
        String copied = new UploadOrchestratorClient(client(keys)).uploadFile(input);
        String coded = new UploadOrchestratorClient(client(keys)).uploadErasureCoded(input, 4, 2);

        // Scan every byte the cluster wrote: node chunk stores and the Coordinator's metadata (incl. WAL)
        List<String> leaks = scanForPlaintext(tempDir.resolve("cluster"),
                "SOMETHING SECRET", "Dear diary", "my-private-diary");
        assertEquals(List.of(), leaks, "plaintext found in the cluster's storage");

        for (String id : List.of(copied, coded)) {
            Path out = new DownloadOrchestratorClient(client(keys)).downloadFile(id, tempDir.resolve("out-" + id));
            assertEquals(SECRET_NAME, out.getFileName().toString(), "the real name comes back on download");
            assertArrayEquals(Files.readAllBytes(input), Files.readAllBytes(out));
        }
    }

    @Test
    void encryptedData_stillDeduplicates() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        Path input = secretFile();
        new UploadOrchestratorClient(client(keys)).uploadFile(input);
        var before = chunkFileIdentities(cluster.nodes.get(0));

        new UploadOrchestratorClient(client(keys)).uploadFile(input);

        assertEquals(before, chunkFileIdentities(cluster.nodes.get(0)), "same content + same key = same stored chunks");
    }

    @Test
    void theWrongKey_orNoKey_cannotReadAFile_andLeavesNothingBehind() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        String fileId = new UploadOrchestratorClient(client(keys)).uploadFile(secretFile());
        Path outDir = Files.createDirectories(tempDir.resolve("out"));

        IOException wrongKey = assertThrows(IOException.class,
                () -> new DownloadOrchestratorClient(client(DataKeys.generate())).downloadFile(fileId, outDir));
        assertTrue(wrongKey.getMessage().contains("decrypt"), wrongKey.getMessage());

        IOException noKey = assertThrows(IOException.class,
                () -> new DownloadOrchestratorClient(client(null)).downloadFile(fileId, outDir));
        assertTrue(noKey.getMessage().contains("encrypted"), noKey.getMessage());

        try (Stream<Path> left = Files.list(outDir)) {
            assertEquals(0, left.count(), "no partial or garbage output");
        }
    }

    @Test
    void unencryptedFiles_areRefusedByAKeyHolder_unlessExplicitlyAllowed() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        Path plain = Files.writeString(tempDir.resolve("public.txt"), "nothing secret here");
        String id = new UploadOrchestratorClient(client(null)).uploadFile(plain);

        // Otherwise anyone able to alter metadata could swap in a planted plaintext file
        IOException e = assertThrows(IOException.class,
                () -> new DownloadOrchestratorClient(client(keys)).downloadFile(id, tempDir.resolve("refused")));
        assertTrue(e.getMessage().contains("without encryption"), e.getMessage());

        Path out = new DownloadOrchestratorClient(client(keys), true).downloadFile(id, tempDir.resolve("out"));
        assertEquals("nothing secret here", Files.readString(out));
        assertEquals("nothing secret here", Files.readString(
                new DownloadOrchestratorClient(client(null)).downloadFile(id, tempDir.resolve("nokey"))));
    }

    // A malicious Coordinator can rewrite anything it stores. Each chunk would still decrypt, so
    // only the client's own tag over the file's metadata can catch these.

    @Test
    void aCoordinatorReorderingChunks_isCaught() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        String id = new UploadOrchestratorClient(client(keys)).uploadFile(secretFile(), 1);
        sql("UPDATE file_chunks SET chunk_index = -1 WHERE file_id = ? AND chunk_index = 0", id);
        sql("UPDATE file_chunks SET chunk_index = 0 WHERE file_id = ? AND chunk_index = 1", id);
        sql("UPDATE file_chunks SET chunk_index = 1 WHERE file_id = ? AND chunk_index = -1", id);
        assertTampered(id);
    }

    @Test
    void aCoordinatorSwappingNamesBetweenFiles_isCaught() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        String a = new UploadOrchestratorClient(client(keys)).uploadFile(secretFile(), 1);
        Path other = Files.writeString(tempDir.resolve("other.txt"), "other");
        String b = new UploadOrchestratorClient(client(keys)).uploadFile(other, 1);
        String nameA = sqlString("SELECT name FROM files WHERE file_id = ?", a);
        String nameB = sqlString("SELECT name FROM files WHERE file_id = ?", b);
        sql("UPDATE files SET name = ? WHERE file_id = ?", nameB, a);
        sql("UPDATE files SET name = ? WHERE file_id = ?", nameA, b);
        assertTampered(a);
        assertTampered(b);
    }

    @Test
    void aCoordinatorDowngradingAFileToUnencrypted_isCaught() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 1);
        String id = new UploadOrchestratorClient(client(keys)).uploadFile(secretFile(), 1);
        sql("UPDATE files SET encrypted = 0 WHERE file_id = ?", id);
        IOException e = assertThrows(IOException.class,
                () -> new DownloadOrchestratorClient(client(keys)).downloadFile(id, tempDir.resolve("out")));
        assertTrue(e.getMessage().contains("without encryption"), e.getMessage());
    }

    private void assertTampered(String fileId) throws IOException {
        Path outDir = Files.createDirectories(tempDir.resolve("tampered-" + fileId));
        IOException e = assertThrows(IOException.class,
                () -> new DownloadOrchestratorClient(client(keys)).downloadFile(fileId, outDir));
        assertTrue(e.getMessage().contains("failed verification"), e.getMessage());
        try (Stream<Path> left = Files.list(outDir)) {
            assertEquals(0, left.count(), "nothing is written for a tampered file");
        }
    }

    private Path metadataDb() {
        return tempDir.resolve("cluster").resolve("coordinator").resolve("metadata.db");
    }

    private void sql(String statement, String... args) throws Exception {
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + metadataDb());
             var ps = db.prepareStatement(statement)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        }
    }

    private String sqlString(String query, String arg) throws Exception {
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + metadataDb());
             var ps = db.prepareStatement(query)) {
            ps.setString(1, arg);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    // ----------------------------------------------------------------- helpers

    /** Every file under {@code root} containing any of the markers (as raw bytes). */
    private static List<String> scanForPlaintext(Path root, String... markers) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).filter(p -> {
                try {
                    String content = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                    for (String m : markers) {
                        if (content.contains(m)) return true;
                    }
                    return false;
                } catch (IOException e) {
                    return false;
                }
            }).map(p -> root.relativize(p).toString()).toList();
        }
    }

    /**
     * Each stored chunk file's identity (inode). A rewrite always writes a new file and renames it
     * into place (a new identity); a repeat upload only touches the existing file (same identity).
     */
    private static Map<Path, Object> chunkFileIdentities(NodeServer node) throws IOException {
        Map<Path, Object> ids = new HashMap<>();
        for (Path p : chunkFiles(node)) {
            ids.put(p, Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class).fileKey());
        }
        return ids;
    }

    private static List<Path> chunkFiles(NodeServer node) throws IOException {
        try (Stream<Path> files = Files.walk(node.getDataDir().resolve("chunks"))) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> com.leo.dfss.common.ChunkHashes.isValid(p.getFileName().toString()))
                    .sorted().toList();
        }
    }
}
