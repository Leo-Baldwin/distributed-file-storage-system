package com.leo.dfss.crypto;

import com.google.gson.Gson;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * An invitation to join the cluster, to carry to a new machine (e.g. on a USB stick): the cluster
 * token and the coordinators' addresses, sealed with a passphrase (Argon2id, then AES-256-GCM, as
 * for the key file). It never contains the data key: machines that only store data must not be
 * able to read it. It expires, so a forgotten copy stops being useful.
 */
public final class InviteFile {

    /** What an invite carries. */
    public record Invite(ClusterToken token, List<String> coordinators, long expiresEpochMs) {
    }

    private record Stored(int version, String kdf, int memoryKib, int iterations, int parallelism, String salt,
                          String nonce, String sealed) {
    }

    private record Contents(String token, List<String> coordinators, long expiresEpochMs) {
    }

    /** A lost invite can be attacked offline, so its passphrase must be reasonably long. */
    public static final int MIN_PASSPHRASE_CHARS = 12;

    private static final Gson GSON = new Gson();
    private static final byte[] AAD = "dfs-invite-v1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    private InviteFile() {
    }

    /** Writes a new invite (never overwriting a file), readable only by its owner. */
    public static void create(Path file, Invite invite, char[] passphrase, KeyFile.Argon2Settings settings) throws IOException {
        if (passphrase.length < MIN_PASSPHRASE_CHARS) {
            throw new IllegalArgumentException("an invite's passphrase must be at least " + MIN_PASSPHRASE_CHARS + " characters");
        }
        byte[] salt = new byte[16], nonce = new byte[12];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(nonce);
        byte[] kek = KeyFile.argon2(passphrase, salt, settings);
        String plain = GSON.toJson(new Contents(Base64.getEncoder().encodeToString(invite.token().secret()),
                invite.coordinators(), invite.expiresEpochMs()));
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, nonce));
            gcm.updateAAD(AAD);
            byte[] sealed = gcm.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder b64 = Base64.getEncoder();
            SecretFiles.createNew(file, GSON.toJson(new Stored(1, "argon2id", settings.memoryKib(), settings.iterations(),
                    settings.parallelism(), b64.encodeToString(salt), b64.encodeToString(nonce), b64.encodeToString(sealed))) + "\n");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is required by every Java platform", e);
        } finally {
            java.util.Arrays.fill(kek, (byte) 0);
        }
    }

    /**
     * @throws KeyFile.WrongPassphraseException if the passphrase is wrong (or the file was altered)
     * @throws IOException                      if the file isn't an invite, or it has expired
     */
    public static Invite open(Path file, char[] passphrase) throws IOException, KeyFile.WrongPassphraseException {
        Stored s;
        try {
            s = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
        } catch (RuntimeException e) {
            s = null;
        }
        if (s == null || s.version() != 1 || !"argon2id".equals(s.kdf()) || s.salt() == null || s.nonce() == null
                || s.sealed() == null) {
            throw new IOException("Not a dfs invite file: " + file);
        }
        if (s.memoryKib() < 8 * 1024 || s.memoryKib() > 4 * 1024 * 1024 || s.iterations() < 1 || s.iterations() > 20
                || s.parallelism() < 1 || s.parallelism() > 16) {
            throw new IOException("Invite has out-of-range Argon2 settings: " + file);
        }
        byte[] kek = null;
        try {
            Base64.Decoder b64 = Base64.getDecoder();
            kek = KeyFile.argon2(passphrase, b64.decode(s.salt()),
                    new KeyFile.Argon2Settings(s.memoryKib(), s.iterations(), s.parallelism()));
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, b64.decode(s.nonce())));
            gcm.updateAAD(AAD);
            Contents c = GSON.fromJson(new String(gcm.doFinal(b64.decode(s.sealed())), StandardCharsets.UTF_8), Contents.class);
            if (c == null || c.token() == null || c.coordinators() == null || c.coordinators().isEmpty()) {
                throw new IOException("Invite is incomplete: " + file);
            }
            if (System.currentTimeMillis() > c.expiresEpochMs()) {
                throw new IOException("This invite expired on " + java.time.Instant.ofEpochMilli(c.expiresEpochMs())
                        + "; make a new one with 'dfs invite'");
            }
            return new Invite(new ClusterToken(b64.decode(c.token())), List.copyOf(c.coordinators()), c.expiresEpochMs());
        } catch (AEADBadTagException e) {
            throw new KeyFile.WrongPassphraseException();
        } catch (IllegalArgumentException e) {
            throw new IOException("Not a dfs invite file: " + file);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is required by every Java platform", e);
        } finally {
            if (kek != null) java.util.Arrays.fill(kek, (byte) 0);
        }
    }
}
