package com.leo.dfss.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class CryptoTest {

    /** Cheap Argon2 settings so tests are fast; real key files use the much costlier defaults. */
    static final KeyFile.Argon2Settings FAST = new KeyFile.Argon2Settings(1024, 1, 1);

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------ HKDF

    @Test
    void hkdf_matchesRfc5869TestCase1() {
        HexFormat hex = HexFormat.of();
        byte[] okm = Hkdf.derive(
                hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
                hex.parseHex("000102030405060708090a0b0c"),
                hex.parseHex("f0f1f2f3f4f5f6f7f8f9"),
                42);
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                hex.formatHex(okm));
    }

    // ------------------------------------------------------------------ chunks

    @Test
    void chunks_roundTrip_andAddFixedOverhead() throws Exception {
        ChunkCipher cipher = new ChunkCipher(DataKeys.generate());
        for (int len : new int[]{0, 1, 1000, 1 << 20}) {
            byte[] plain = new byte[len];
            new java.util.Random(len).nextBytes(plain);
            byte[] sealed = cipher.encryptChunk(plain);
            assertEquals(len + ChunkCipher.OVERHEAD, sealed.length);
            assertArrayEquals(plain, cipher.decryptChunk(sealed));
        }
    }

    @Test
    void chunkEncryption_isDeterministic_soDeduplicationStillWorks() {
        ChunkCipher cipher = new ChunkCipher(DataKeys.generate());
        byte[] a = "the same content".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(cipher.encryptChunk(a), cipher.encryptChunk(a.clone()));
        byte[] b = "other content!!!".getBytes(StandardCharsets.UTF_8);
        byte[] sa = cipher.encryptChunk(a), sb = cipher.encryptChunk(b);
        assertFalse(java.util.Arrays.equals(java.util.Arrays.copyOf(sa, 12), java.util.Arrays.copyOf(sb, 12)),
                "different plaintexts must never share a nonce");
    }

    @Test
    void tamperedChunks_andWrongKeys_areRejected() {
        ChunkCipher cipher = new ChunkCipher(DataKeys.generate());
        byte[] sealed = cipher.encryptChunk("secret".getBytes(StandardCharsets.UTF_8));

        for (int i = 0; i < sealed.length; i++) {
            byte[] tampered = sealed.clone();
            tampered[i] ^= 1;
            assertThrows(ChunkCipher.DecryptionException.class, () -> cipher.decryptChunk(tampered), "byte " + i);
        }
        ChunkCipher other = new ChunkCipher(DataKeys.generate());
        assertThrows(ChunkCipher.DecryptionException.class, () -> other.decryptChunk(sealed));
        assertThrows(ChunkCipher.DecryptionException.class, () -> cipher.decryptChunk(new byte[5]));
    }

    @Test
    void ciphertext_doesNotContainThePlaintext() {
        ChunkCipher cipher = new ChunkCipher(DataKeys.generate());
        String marker = "TOP-SECRET-MARKER-".repeat(100);
        String sealed = new String(cipher.encryptChunk(marker.getBytes(StandardCharsets.UTF_8)), StandardCharsets.ISO_8859_1);
        assertFalse(sealed.contains("TOP-SECRET"));
    }

    // ------------------------------------------------------------------ names

    @Test
    void names_roundTrip_areRandomised_andSafeAsPlainNames() throws Exception {
        ChunkCipher cipher = new ChunkCipher(DataKeys.generate());
        String name = "tax return 2026.pdf";
        String e1 = cipher.encryptName(name), e2 = cipher.encryptName(name);
        assertNotEquals(e1, e2, "names use random nonces");
        assertEquals(name, cipher.decryptName(e1));
        assertFalse(e1.contains("/") || e1.contains("\\") || e1.contains("+") || e1.contains("="));
        assertFalse(e1.contains("tax"));
        assertThrows(ChunkCipher.DecryptionException.class, () -> new ChunkCipher(DataKeys.generate()).decryptName(e1));
    }

    // ------------------------------------------------------------------ key file

    @Test
    void keyFile_unlocksWithTheRightPassphraseOnly() throws Exception {
        DataKeys keys = DataKeys.generate();
        Path file = tempDir.resolve("key");
        KeyFile.create(file, keys, "correct horse battery".toCharArray(), FAST);

        assertTrue(KeyFile.unlock(file, "correct horse battery".toCharArray()).sameAs(keys));
        assertThrows(KeyFile.WrongPassphraseException.class, () -> KeyFile.unlock(file, "wrong horse battery".toCharArray()));
    }

    @Test
    void keyFile_neverContainsTheMasterKey_andIsPrivate() throws Exception {
        DataKeys keys = DataKeys.generate();
        Path file = tempDir.resolve("key");
        KeyFile.create(file, keys, "a long passphrase".toCharArray(), FAST);

        String content = Files.readString(file);
        assertFalse(content.contains(Base64.getEncoder().encodeToString(keys.masterKey())));
        assertFalse(content.contains(HexFormat.of().formatHex(keys.masterKey())));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void keyFile_isNeverOverwritten_andWeakPassphrasesAreRefused() throws Exception {
        Path file = tempDir.resolve("key");
        KeyFile.create(file, DataKeys.generate(), "first passphrase".toCharArray(), FAST);
        String before = Files.readString(file);
        assertThrows(java.io.IOException.class,
                () -> KeyFile.create(file, DataKeys.generate(), "second passphrase".toCharArray(), FAST));
        assertEquals(before, Files.readString(file));
        assertThrows(IllegalArgumentException.class,
                () -> KeyFile.create(tempDir.resolve("k2"), DataKeys.generate(), "short".toCharArray(), FAST));
    }

    @Test
    void recoveryKey_restoresTheSameKey_andCatchesTypos() {
        DataKeys keys = DataKeys.generate();
        String recovery = KeyFile.recoveryKey(keys);
        assertTrue(recovery.matches("([A-Z2-7]{5}-)+[A-Z2-7]{1,5}"), recovery);

        assertTrue(KeyFile.fromRecoveryKey(recovery).sameAs(keys));
        assertTrue(KeyFile.fromRecoveryKey(recovery.toLowerCase().replace("-", " ")).sameAs(keys), "forgiving about case and separators");

        char[] typo = recovery.toCharArray();
        typo[3] = typo[3] == 'A' ? 'B' : 'A';
        assertThrows(IllegalArgumentException.class, () -> KeyFile.fromRecoveryKey(new String(typo)));
    }

    @Test
    void argon2_dependsOnPassphraseAndSalt() {
        byte[] salt = new byte[16];
        byte[] a = KeyFile.argon2("passphrase one".toCharArray(), salt, FAST);
        assertArrayEquals(a, KeyFile.argon2("passphrase one".toCharArray(), salt, FAST));
        assertFalse(java.util.Arrays.equals(a, KeyFile.argon2("passphrase two".toCharArray(), salt, FAST)));
        salt[0] = 1;
        assertFalse(java.util.Arrays.equals(a, KeyFile.argon2("passphrase one".toCharArray(), salt, FAST)));
    }

    @Test
    void aKeyFileWithAbsurdArgon2Settings_isRefused_notObeyed() throws Exception {
        Path file = tempDir.resolve("key");
        KeyFile.create(file, DataKeys.generate(), "a long passphrase".toCharArray(), FAST);
        Files.writeString(file, Files.readString(file).replaceFirst("\"memoryKib\":\\d+", "\"memoryKib\":999999999"));
        assertThrows(java.io.IOException.class, () -> KeyFile.unlock(file, "a long passphrase".toCharArray()));
    }

    @Test
    void secretFiles_areNeverReplaced_evenByConcurrentWriters() throws Exception {
        Path file = tempDir.resolve("token");
        int created = 0;
        java.util.List<java.util.concurrent.Future<Boolean>> attempts = new java.util.ArrayList<>();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        for (int i = 0; i < 8; i++) {
            attempts.add(pool.submit(() -> {
                try {
                    ClusterToken.generate().save(file);
                    return true;
                } catch (java.io.IOException e) {
                    return false;
                }
            }));
        }
        for (var a : attempts) if (a.get()) created++;
        pool.shutdown();
        assertEquals(1, created, "exactly one writer wins; the rest are refused");
    }
}
