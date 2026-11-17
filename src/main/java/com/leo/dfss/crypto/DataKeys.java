package com.leo.dfss.crypto;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * The keys that protect stored data, all derived from one random 256-bit master key.
 *
 * The master key only ever exists on client machines (unlocked from the key file with the
 * passphrase, or restored from the recovery key). Storage nodes and the Coordinator never see it:
 * they hold only ciphertext and the separate cluster token.
 */
public final class DataKeys {

    public static final int MASTER_KEY_BYTES = 32;

    private final byte[] masterKey;
    private final byte[] chunkKey;
    private final byte[] nonceKey;
    private final byte[] nameKey;
    private final byte[] manifestKey;

    public DataKeys(byte[] masterKey) {
        if (masterKey == null || masterKey.length != MASTER_KEY_BYTES) {
            throw new IllegalArgumentException("master key must be " + MASTER_KEY_BYTES + " bytes");
        }
        this.masterKey = masterKey.clone();
        this.chunkKey = derive("dfs chunk encryption v1");
        this.nonceKey = derive("dfs chunk nonce v1");
        this.nameKey = derive("dfs name encryption v1");
        this.manifestKey = derive("dfs manifest authentication v1");
    }

    /** @return a fresh random master key */
    public static DataKeys generate() {
        byte[] key = new byte[MASTER_KEY_BYTES];
        new SecureRandom().nextBytes(key);
        return new DataKeys(key);
    }

    private byte[] derive(String label) {
        return Hkdf.derive(masterKey, null, label.getBytes(StandardCharsets.US_ASCII), 32);
    }

    /** @return a copy of the master key (for writing the key file or the recovery key) */
    public byte[] masterKey() {
        return masterKey.clone();
    }

    byte[] chunkKey() {
        return chunkKey;
    }

    byte[] nonceKey() {
        return nonceKey;
    }

    byte[] nameKey() {
        return nameKey;
    }

    byte[] manifestKey() {
        return manifestKey;
    }

    /** @return true if both hold the same master key (constant-time comparison) */
    public boolean sameAs(DataKeys other) {
        return java.security.MessageDigest.isEqual(masterKey, other.masterKey);
    }

    @Override
    public String toString() {
        return "DataKeys[redacted]";
    }

    /** Overwrites the key material in memory (best effort; the JVM may have copies). */
    public void destroy() {
        Arrays.fill(masterKey, (byte) 0);
        Arrays.fill(chunkKey, (byte) 0);
        Arrays.fill(nonceKey, (byte) 0);
        Arrays.fill(nameKey, (byte) 0);
        Arrays.fill(manifestKey, (byte) 0);
    }
}
