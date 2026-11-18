package com.leo.dfss.integration;

import com.leo.dfss.cli.Dfs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class DfsCliTest {

    @TempDir
    Path tempDir;

    @Test
    void putThenGet_throughTheCli() throws Exception {
        try (TestCluster cluster = TestCluster.start(tempDir.resolve("cluster"), 2)) {
            String coordinator = "localhost:" + cluster.coordinator.getPort();

            byte[] bytes = new byte[300_000];
            new Random(1).nextBytes(bytes);
            Path input = Files.write(tempDir.resolve("notes.bin"), bytes);

            String out = captureStdout(() -> assertEquals(0,
                    Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "--chunk-size-kib", "64", input.toString())));
            // The in-process servers also log to stdout here, so find the "FILE_ID  NAME" result line
            var m = java.util.regex.Pattern.compile("(?m)^([0-9a-f-]{36})  notes\\.bin$").matcher(out);
            assertTrue(m.find(), "expected a 'FILE_ID  notes.bin' line, stdout was: " + out);
            String fileId = m.group(1);

            Path outDir = tempDir.resolve("restored");
            assertEquals(0, Dfs.run("get", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "-o", outDir.toString(), fileId));
            assertArrayEquals(bytes, Files.readAllBytes(outDir.resolve("notes.bin")));
        }
    }

    @Test
    void status_reportsNodesAndHealth() throws Exception {
        try (TestCluster cluster = TestCluster.start(tempDir.resolve("cluster"), 2)) {
            String coordinator = "localhost:" + cluster.coordinator.getPort();
            Path input = Files.write(tempDir.resolve("s.bin"), new byte[]{1, 2, 3});
            assertEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--no-encryption", "--copies", "2", input.toString()));
            cluster.coordinator.runRepairCycle();

            String out = captureStdout(() -> assertEquals(0, Dfs.run("status", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString())));
            assertTrue(out.contains("test-domain-1") && out.contains("test-domain-2"), out);
            assertTrue(out.contains("1 total, 1 healthy, 0 under-replicated, 0 unavailable"), out);
        }
    }

    @Test
    void encryptedPutAndGet_withAKeyFile() throws Exception {
        try (TestCluster cluster = TestCluster.start(tempDir.resolve("cluster"), 2)) {
            String coordinator = "localhost:" + cluster.coordinator.getPort();
            Path keyFile = tempDir.resolve("keys/key");
            Path passFile = Files.writeString(tempDir.resolve("pass"), "a good long passphrase\n");

            String recovery = captureStdout(() -> assertEquals(0,
                    Dfs.run("init", "--key-file", keyFile.toString(), "--passphrase-file", passFile.toString())));
            assertTrue(recovery.strip().matches("([A-Z2-7]{5}-)+[A-Z2-7]{1,5}"), "recovery key printed: " + recovery);

            byte[] bytes = new byte[200_000];
            new Random(2).nextBytes(bytes);
            Path input = Files.write(tempDir.resolve("private.bin"), bytes);
            String out = captureStdout(() -> assertEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(),
                    "--key-file", keyFile.toString(), "--passphrase-file", passFile.toString(), input.toString())));
            var m = java.util.regex.Pattern.compile("(?m)^([0-9a-f-]{36})  private\\.bin$").matcher(out);
            assertTrue(m.find(), out);

            Path outDir = tempDir.resolve("restored");
            assertEquals(0, Dfs.run("get", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--key-file", keyFile.toString(),
                    "--passphrase-file", passFile.toString(), "-o", outDir.toString(), m.group(1)));
            assertArrayEquals(bytes, Files.readAllBytes(outDir.resolve("private.bin")));

            Path wrongPass = Files.writeString(tempDir.resolve("wrong"), "not the passphrase\n");
            assertNotEquals(0, Dfs.run("get", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--key-file", keyFile.toString(),
                    "--passphrase-file", wrongPass.toString(), "-o", tempDir.resolve("x").toString(), m.group(1)));
            assertNotEquals(0, Dfs.run("put", "--coordinator", coordinator, "--cluster-token-file", cluster.tokenFile.toString(), "--key-file",
                    tempDir.resolve("missing").toString(), input.toString()), "no key file and no --no-encryption");
            assertNotEquals(0, Dfs.run("init", "--key-file", keyFile.toString(), "--passphrase-file", passFile.toString()),
                    "init never overwrites an existing key file");
        }
    }

    @Test
    void badInput_givesNonZeroExitCode() {
        assertNotEquals(0, Dfs.run("put", "--coordinator", "no-port-here", "x"));
        assertNotEquals(0, Dfs.run("get"));          // missing FILE_ID
        assertNotEquals(0, Dfs.run("no-such-command"));
    }

    /**
     * Captures what this thread prints. The in-process cluster's nodes print log lines from their
     * own threads at any moment; those pass through to the real stdout instead of polluting the
     * command's output.
     */
    private static String captureStdout(Runnable r) {
        PrintStream original = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread capturing = Thread.currentThread();
        java.io.OutputStream byThread = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                if (Thread.currentThread() == capturing) buf.write(b); else original.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                if (Thread.currentThread() == capturing) buf.write(b, off, len); else original.write(b, off, len);
            }
        };
        System.setOut(new PrintStream(byThread, true, StandardCharsets.UTF_8));
        try {
            r.run();
        } finally {
            System.setOut(original);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }
}
