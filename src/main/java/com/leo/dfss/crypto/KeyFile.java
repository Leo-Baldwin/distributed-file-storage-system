package com.leo.dfss.crypto;

import com.google.gson.Gson;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/**
 * The key file: the master key, encrypted ("wrapped") with a key derived from the user's
 * passphrase by Argon2id. Changing the passphrase only re-wraps the master key; the data stays
 * as it is.
 *
 * The file is JSON. It contains no secret in the clear: without the passphrase (or the recovery
 * key) it is useless, and Argon2id makes each passphrase guess deliberately slow and memory-hungry.
 *
 * The <b>recovery key</b> is the master key itself, written as Base32 groups with a checksum, for
 * printing and keeping somewhere safe. With it, a lost key file or forgotten passphrase is
 * recoverable; without both, the data is not, by anyone.
 */
public final class KeyFile {

    /** Argon2id cost settings. The defaults follow current guidance for interactive use. */
    public record Argon2Settings(int memoryKib, int iterations, int parallelism) {
        public static final Argon2Settings DEFAULT = new Argon2Settings(64 * 1024, 3, 1);
    }

    /** The on-disk JSON. */
    private record Stored(int version, String kdf, int memoryKib, int iterations, int parallelism,
                          String salt, String nonce, String wrappedKey) {
    }

    private static final Gson GSON = new Gson();
    private static final byte[] AAD = "dfs-keyfile-v1".getBytes(StandardCharsets.US_ASCII);

    private KeyFile() {
    }

    /**
     * Writes a new key file protecting {@code keys} with {@code passphrase}.
     *
     * @throws IOException if the file already exists (a key file is never silently replaced)
     */
    public static void create(Path file, DataKeys keys, char[] passphrase, Argon2Settings settings) throws IOException {
        if (passphrase.length < 8) {
            throw new IllegalArgumentException("passphrase must be at least 8 characters");
        }
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] nonce = new byte[12];
        random.nextBytes(salt);
        random.nextBytes(nonce);
        byte[] kek = argon2(passphrase, salt, settings);
        byte[] wrapped;
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, nonce));
            gcm.updateAAD(AAD);
            wrapped = gcm.doFinal(keys.masterKey());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM failed", e);
        } finally {
            Arrays.fill(kek, (byte) 0);
        }

        Base64.Encoder b64 = Base64.getEncoder();
        String json = GSON.toJson(new Stored(1, "argon2id", settings.memoryKib(), settings.iterations(),
                settings.parallelism(), b64.encodeToString(salt), b64.encodeToString(nonce), b64.encodeToString(wrapped)));

        SecretFiles.createNew(file, json + "\n");
    }

    /**
     * Unlocks the key file.
     *
     * @throws WrongPassphraseException if the passphrase is wrong (or the file was tampered with)
     */
    public static DataKeys unlock(Path file, char[] passphrase) throws IOException, WrongPassphraseException {
        Stored s;
        try {
            s = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
        } catch (RuntimeException e) {
            throw new IOException("Key file is not valid: " + file, e);
        }
        if (s == null || s.version() != 1 || !"argon2id".equals(s.kdf())) {
            throw new IOException("Unsupported key file format: " + file);
        }
        // A tampered file must not be able to hang us or exhaust memory
        if (s.memoryKib() < 1024 || s.memoryKib() > 4 * 1024 * 1024 || s.iterations() < 1 || s.iterations() > 64
                || s.parallelism() < 1 || s.parallelism() > 16) {
            throw new IOException("Key file has out-of-range Argon2 settings: " + file);
        }
        Base64.Decoder b64 = Base64.getDecoder();
        byte[] kek = argon2(passphrase, b64.decode(s.salt()),
                new Argon2Settings(s.memoryKib(), s.iterations(), s.parallelism()));
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, b64.decode(s.nonce())));
            gcm.updateAAD(AAD);
            byte[] master = gcm.doFinal(b64.decode(s.wrappedKey()));
            try {
                return new DataKeys(master);
            } finally {
                Arrays.fill(master, (byte) 0);
            }
        } catch (AEADBadTagException e) {
            throw new WrongPassphraseException();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM failed", e);
        } finally {
            Arrays.fill(kek, (byte) 0);
        }
    }

    static byte[] argon2(char[] passphrase, byte[] salt, Argon2Settings settings) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt)
                .withMemoryAsKB(settings.memoryKib())
                .withIterations(settings.iterations())
                .withParallelism(settings.parallelism())
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] out = new byte[32];
        // Encode via a buffer (not a String, which can't be wiped) and wipe every copy afterwards
        java.nio.ByteBuffer encoded = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(passphrase));
        byte[] pass = new byte[encoded.remaining()];
        encoded.get(pass);
        try {
            generator.generateBytes(pass, out);
        } finally {
            Arrays.fill(pass, (byte) 0);
            if (encoded.hasArray()) {
                Arrays.fill(encoded.array(), (byte) 0);
            }
        }
        return out;
    }


    // ------------------------------------------------------------------ recovery key

    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int CHECK_BYTES = 4; // a typo slips through about once in 4 billion

    /**
     * The recovery key: the master key plus a 4-byte checksum, in Base32, grouped in fives,
     * e.g. {@code ABCDE-FGHIJ-...}. The checksum catches typos when it is typed back in.
     */
    public static String recoveryKey(DataKeys keys) {
        byte[] master = keys.masterKey();
        byte[] withCheck = Arrays.copyOf(master, master.length + CHECK_BYTES);
        System.arraycopy(sha256(master), 0, withCheck, master.length, CHECK_BYTES);
        Arrays.fill(master, (byte) 0);
        String encoded = base32(withCheck);
        Arrays.fill(withCheck, (byte) 0);
        StringBuilder grouped = new StringBuilder();
        for (int i = 0; i < encoded.length(); i += 5) {
            if (i > 0) grouped.append('-');
            grouped.append(encoded, i, Math.min(encoded.length(), i + 5));
        }
        return grouped.toString();
    }

    /**
     * @throws IllegalArgumentException if the recovery key is malformed or fails its checksum
     */
    public static DataKeys fromRecoveryKey(String recoveryKey) {
        String cleaned = recoveryKey.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        byte[] bytes = unbase32(cleaned);
        if (bytes.length != DataKeys.MASTER_KEY_BYTES + CHECK_BYTES) {
            throw new IllegalArgumentException("recovery key has the wrong length");
        }
        byte[] master = Arrays.copyOf(bytes, DataKeys.MASTER_KEY_BYTES);
        byte[] check = Arrays.copyOf(sha256(master), CHECK_BYTES);
        if (!MessageDigest.isEqual(check, Arrays.copyOfRange(bytes, DataKeys.MASTER_KEY_BYTES, bytes.length))) {
            throw new IllegalArgumentException("recovery key checksum doesn't match (check for a typo)");
        }
        try {
            return new DataKeys(master);
        } finally {
            Arrays.fill(master, (byte) 0);
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static String base32(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int buffer = 0, bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                sb.append(BASE32.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) {
            sb.append(BASE32.charAt((buffer << (5 - bits)) & 31));
        }
        return sb.toString();
    }

    private static byte[] unbase32(String s) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (char c : s.toCharArray()) {
            int v = BASE32.indexOf(c);
            if (v < 0) {
                throw new IllegalArgumentException("recovery key contains an invalid character: " + c);
            }
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xFF);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The passphrase didn't unlock the key file. */
    public static final class WrongPassphraseException extends Exception {
        public WrongPassphraseException() {
            super("Wrong passphrase");
        }
    }
}
