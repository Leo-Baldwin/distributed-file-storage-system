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
        Map<Path, FileTime> before = modifiedTimes(cluster.nodes.get(0));

        new UploadOrchestratorClient(client(keys)).uploadFile(input);

        assertEquals(before, modifiedTimes(cluster.nodes.get(0)), "same content + same key = same stored chunks");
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
    void unencryptedFiles_stillWork_alongsideEncryptedOnes() throws Exception {
        cluster = TestCluster.start(tempDir.resolve("cluster"), 2);
        Path plain = Files.writeString(tempDir.resolve("public.txt"), "nothing secret here");
        String id = new UploadOrchestratorClient(client(null)).uploadFile(plain);
        Path out = new DownloadOrchestratorClient(client(keys)).downloadFile(id, tempDir.resolve("out"));
        assertEquals("nothing secret here", Files.readString(out));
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

    private static Map<Path, FileTime> modifiedTimes(NodeServer node) throws IOException {
        Map<Path, FileTime> times = new HashMap<>();
        for (Path p : chunkFiles(node)) times.put(p, Files.getLastModifiedTime(p));
        return times;
    }

    private static List<Path> chunkFiles(NodeServer node) throws IOException {
        try (Stream<Path> files = Files.walk(node.getDataDir().resolve("chunks"))) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> com.leo.dfss.common.ChunkHashes.isValid(p.getFileName().toString()))
                    .sorted().toList();
        }
    }
}
