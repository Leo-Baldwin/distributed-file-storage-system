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

    // Never pick up a settings file from this machine (e.g. ~/.config/dfs/dfs.env)
    @org.junit.jupiter.api.BeforeAll
    static void noSettingsFile() {
        System.setProperty("dfs.config.file", "none");
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreSettingsFile() {
        System.clearProperty("dfs.config.file");
    }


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
    @Test
    void backupSnapshotsLsAndRestore_fromTheCommandLine() throws Exception {
        try (TestCluster cluster = TestCluster.start(tempDir.resolve("cluster"), 2)) {
            Path keyFile = tempDir.resolve("keys/key");
            Path passFile = Files.writeString(tempDir.resolve("pass"), "a good long passphrase\n");
            captureStdout(() -> assertEquals(0,
                    Dfs.run("init", "--key-file", keyFile.toString(), "--passphrase-file", passFile.toString())));
            String[] common = {"--coordinator", "localhost:" + cluster.coordinator.getPort(), "--cluster-token-file",
                    cluster.tokenFile.toString(), "--key-file", keyFile.toString(), "--passphrase-file", passFile.toString()};
            java.util.function.Function<String[], String[]> with = extra -> {
                String[] all = new String[extra.length + common.length];
                System.arraycopy(extra, 0, all, 0, 1); // the command first
                System.arraycopy(common, 0, all, 1, common.length);
                System.arraycopy(extra, 1, all, 1 + common.length, extra.length - 1);
                return all;
            };

            Path folder = tempDir.resolve("project");
            Files.createDirectories(folder.resolve("src"));
            byte[] code = new byte[50_000];
            new Random(3).nextBytes(code);
            Files.write(folder.resolve("src/main.bin"), code);
            Files.writeString(folder.resolve("README.md"), "# my project\n");

            String id = captureStdout(() -> assertEquals(0, Dfs.run(with.apply(new String[]{"backup", "--host", "laptop",
                    folder.toString()})))).strip();
            assertTrue(id.matches("[0-9a-f-]{36}"), "prints only the snapshot ID: " + id);

            String list = captureStdout(() -> assertEquals(0, Dfs.run(with.apply(new String[]{"snapshots"}))));
            assertTrue(list.contains(id.substring(0, 8)) && list.contains("laptop") && list.contains(folder.toRealPath().toString()), list);

            String ls = captureStdout(() -> assertEquals(0, Dfs.run(with.apply(new String[]{"ls", "latest"}))));
            assertTrue(ls.contains("src/main.bin") && ls.contains("README.md") && ls.contains("50000"), ls);

            Path target = tempDir.resolve("back");
            assertEquals(0, Dfs.run(with.apply(new String[]{"restore", id.substring(0, 6), "--target", target.toString()})));
            assertArrayEquals(code, Files.readAllBytes(target.resolve("src/main.bin")));

            assertNotEquals(0, Dfs.run(with.apply(new String[]{"restore", "latest", "--target", target.toString()})),
                    "a non-empty target is refused");
            assertNotEquals(0, Dfs.run(with.apply(new String[]{"backup", "--no-encryption", folder.toString()})),
                    "backups are always encrypted");

            String check = captureStdout(() -> assertEquals(0, Dfs.run(with.apply(new String[]{"check", "--read-data", "latest"}))));
            assertTrue(check.contains("0 damaged file(s), 0 damaged snapshot(s)") && check.contains("0 problem(s)"), check);
            int gc = Dfs.run(with.apply(new String[]{"gc", "--dry-run"}));
            assertTrue(gc == 0 || gc == 3, "ran, or declined for now: " + gc);
        }
    }

    @Test
    void inviteThenJoin_andCommandsReadTheWrittenSettings() throws Exception {
        try (TestCluster cluster = TestCluster.start(tempDir.resolve("cluster"), 1)) {
            Path pass = Files.writeString(tempDir.resolve("invite-pass"), "usb stick passphrase\n");
            Path invite = tempDir.resolve("usb/invite.dfs");
            Files.createDirectories(invite.getParent());
            assertEquals(0, Dfs.run("invite", "--coordinator", "127.0.0.1:" + cluster.coordinator.getPort(),
                    "--cluster-token-file", cluster.tokenFile.toString(), "--out", invite.toString(),
                    "--invite-passphrase-file", pass.toString()));
            Path etc = tempDir.resolve("new-machine-config");
            assertEquals(0, Dfs.run("join", invite.toString(), "--role", "client", "--config-dir", etc.toString(),
                    "--invite-passphrase-file", pass.toString()));
            assertNotEquals(0, Dfs.run("join", invite.toString(), "--role", "coordinator", "--config-dir",
                    tempDir.resolve("other").toString(), "--invite-passphrase-file", pass.toString()));

            // No --coordinator or --cluster-token-file: both come from the settings join wrote
            System.setProperty("dfs.config.file", etc.resolve("dfs.env").toString());
            try {
                String out = captureStdout(() -> assertEquals(0, Dfs.run("status")));
                assertTrue(out.contains("UP"), out);
            } finally {
                System.setProperty("dfs.config.file", "none");
            }
        }
    }

    @Test
    void aSettingsFileNamedExplicitlyButMissing_isAnError_notIgnored() {
        System.setProperty("dfs.config.file", tempDir.resolve("no-such.env").toString());
        try {
            assertEquals(1, Dfs.run("status"));
        } finally {
            System.setProperty("dfs.config.file", "none");
        }
    }

    @Test
    void lostAfterMinutes_takesFractions_butNotLessThanAHeartbeatOrAbsurdlyLong() {
        for (String bad : new String[]{"0.1", "0", "-1", "Infinity", "NaN", "1e300"}) {
            assertNotEquals(0, Dfs.run("coordinator", "--port", "0", "--data-dir", tempDir.resolve("c").toString(),
                    "--insecure-no-auth", "--lost-after-minutes", bad), bad);
        }
    }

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
