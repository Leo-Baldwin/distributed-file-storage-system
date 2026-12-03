package com.leo.dfss.crypto;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * Encrypts chunks and file names with AES-256-GCM before they leave the client.
 *
 * <b>Chunks</b> use deterministic encryption: the 96-bit nonce is HMAC-SHA256(nonceKey, plaintext)
 * truncated to 12 bytes. The same plaintext under the same key therefore always encrypts to the
 * same bytes, so content-addressed deduplication still works. A nonce only repeats for identical
 * plaintext (or a 2^-96 HMAC collision), which is safe: GCM is only broken by reusing a nonce for
 * <i>different</i> messages. The trade-off is that whoever holds the stored data can see that two
 * chunks are identical, never what they contain.
 *
 * Layout of an encrypted chunk: {@code nonce (12) || ciphertext || GCM tag (16)}.
 *
 * <b>File names</b> use a random nonce (no deduplication needed) and are returned as URL-safe
 * Base64, which never contains a path separator.
 */
public final class ChunkCipher {

    public static final int NONCE_BYTES = 12;
    public static final int TAG_BYTES = 16;
    /** Bytes an encrypted chunk adds to its plaintext. */
    public static final int OVERHEAD = NONCE_BYTES + TAG_BYTES;

    private static final byte[] CHUNK_AAD = "dfs-chunk-v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NAME_AAD = "dfs-name-v1".getBytes(StandardCharsets.US_ASCII);

    private final DataKeys keys;
    private final SecureRandom random = new SecureRandom();

    public ChunkCipher(DataKeys keys) {
        this.keys = keys;
    }

    /** Encrypts a chunk deterministically. */
    public byte[] encryptChunk(byte[] plaintext) {
        try {
            byte[] nonce = Arrays.copyOf(Hkdf.hmac(keys.nonceKey(), plaintext), NONCE_BYTES);
            return seal(keys.chunkKey(), nonce, plaintext, CHUNK_AAD);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM failed", e);
        }
    }

    /**
     * Decrypts a chunk.
     *
     * @throws DecryptionException if the data was tampered with or was encrypted with another key
     */
    public byte[] decryptChunk(byte[] encrypted) throws DecryptionException {
        return open(keys.chunkKey(), encrypted, CHUNK_AAD);
    }

    /** Encrypts a file name (randomised), as URL-safe Base64 without padding. */
    public String encryptName(String name) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            byte[] sealed = seal(keys.nameKey(), nonce, name.getBytes(StandardCharsets.UTF_8), NAME_AAD);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(sealed);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM failed", e);
        }
    }

    /** @throws DecryptionException if the name wasn't encrypted with this key */
    public String decryptName(String encrypted) throws DecryptionException {
        byte[] sealed;
        try {
            sealed = Base64.getUrlDecoder().decode(encrypted);
        } catch (IllegalArgumentException e) {
            throw new DecryptionException("file name is not encrypted data", e);
        }
        return new String(open(keys.nameKey(), sealed, NAME_AAD), StandardCharsets.UTF_8);
    }

    /**
     * Authenticates everything about a file that the Coordinator stores and a malicious one could
     * change: its ID, (encrypted) name, size, layout and the exact ordered list of chunk (and shard)
     * hashes. Computed by the uploading client and checked by the downloading client before any
     * data is written, so chunks can't be reordered, spliced in from another file, or have their
     * names swapped, even though each chunk on its own would still decrypt.
     *
     * @return the tag as hex
     */
    public String manifestMac(String fileId, String storedName, long sizeBytes, int chunkSizeBytes,
                              int dataShards, int parityShards, java.util.List<String> hashes) {
        StringBuilder m = new StringBuilder("dfs-manifest-v1\n")
                .append(fileId).append('\n').append(storedName).append('\n')
                .append(sizeBytes).append('\n').append(chunkSizeBytes).append('\n')
                .append(dataShards).append('\n').append(parityShards).append('\n');
        for (String h : hashes) {
            m.append(h).append(',');
        }
        try {
            return java.util.HexFormat.of().formatHex(Hkdf.hmac(keys.manifestKey(), m.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Authenticates a backup snapshot's record: its ID, time, (encrypted) label, copy count and
     * the exact ordered chunks of its encrypted manifest. Checked before the manifest is used, so
     * the coordinator can't attach another snapshot's manifest or swap labels. (The manifest
     * itself then lists every file's chunks, and each chunk is verified by its hash.)
     *
     * @return the tag as hex
     */
    public String snapshotMac(String snapshotId, long createdEpochMs, String label, int copies,
                              java.util.List<String> manifestHashes) {
        StringBuilder m = new StringBuilder("dfs-snapshot-v1\n")
                .append(snapshotId).append('\n').append(createdEpochMs).append('\n')
                .append(label).append('\n').append(copies).append('\n');
        for (String h : manifestHashes) {
            m.append(h).append(',');
        }
        try {
            return java.util.HexFormat.of().formatHex(Hkdf.hmac(keys.manifestKey(), m.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The secret that proves a request to forget this snapshot comes from a data key holder. Only
     * its hash ({@link #verifierOf}) is stored with the snapshot, so the coordinator can check a
     * proof without being able to make one.
     */
    public String forgetProof(String snapshotId) {
        try {
            return java.util.HexFormat.of().formatHex(Hkdf.hmac(keys.forgetKey(),
                    ("dfs-forget-v1|" + snapshotId).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the lock stored with a snapshot: the SHA-256 of its forget proof, as hex */
    public static String verifierOf(String proofHex) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.util.HexFormat.of().parseHex(proofHex)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time check of a snapshot tag. */
    public boolean verifySnapshot(String expectedHex, String snapshotId, long createdEpochMs, String label, int copies,
                                  java.util.List<String> manifestHashes) {
        if (expectedHex == null) {
            return false;
        }
        String actual = snapshotMac(snapshotId, createdEpochMs, label, copies, manifestHashes);
        return java.security.MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                expectedHex.getBytes(StandardCharsets.US_ASCII));
    }

    /** Constant-time check of a manifest tag. */
    public boolean verifyManifest(String expectedHex, String fileId, String storedName, long sizeBytes, int chunkSizeBytes,
                                  int dataShards, int parityShards, java.util.List<String> hashes) {
        if (expectedHex == null) {
            return false;
        }
        String actual = manifestMac(fileId, storedName, sizeBytes, chunkSizeBytes, dataShards, parityShards, hashes);
        return java.security.MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                expectedHex.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] seal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) throws GeneralSecurityException {
        Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
        gcm.updateAAD(aad);
        byte[] ct = gcm.doFinal(plaintext);
        byte[] out = new byte[NONCE_BYTES + ct.length];
        System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
        System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
        return out;
    }

    private static byte[] open(byte[] key, byte[] sealed, byte[] aad) throws DecryptionException {
        if (sealed.length < OVERHEAD) {
            throw new DecryptionException("too short to be encrypted data", null);
        }
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BYTES * 8, sealed, 0, NONCE_BYTES));
            gcm.updateAAD(aad);
            return gcm.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
        } catch (AEADBadTagException e) {
            throw new DecryptionException("wrong key, or the data was tampered with", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM failed", e);
        }
    }

    /** Data couldn't be decrypted: wrong key, or modified. */
    public static final class DecryptionException extends Exception {
        public DecryptionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
