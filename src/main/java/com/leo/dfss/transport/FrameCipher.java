package com.leo.dfss.transport;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

/**
 * Seals each message on an established connection with AES-256-GCM: everything (header and body)
 * is encrypted and authenticated. Each direction of each connection has its own key, and the
 * nonce is the message's sequence number, so nonces never repeat under a key, and a message that
 * is replayed, reordered, dropped, altered or injected fails to open.
 */
final class FrameCipher {

    static final int TAG_BYTES = 16;
    private static final byte[] AAD = "dfs-frame-v1".getBytes(StandardCharsets.US_ASCII);

    private final SecretKeySpec key;
    private long sequence;

    FrameCipher(byte[] key) {
        if (key.length != 32) throw new IllegalArgumentException("need a 256-bit key");
        this.key = new SecretKeySpec(key, "AES");
    }

    byte[] seal(byte[] plaintext) {
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce(sequence++)));
            gcm.updateAAD(AAD);
            return gcm.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is required by every Java platform", e);
        }
    }

    byte[] open(byte[] sealed) throws IOException {
        try {
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce(sequence)));
            gcm.updateAAD(AAD);
            byte[] plain = gcm.doFinal(sealed);
            sequence++;
            return plain;
        } catch (AEADBadTagException e) {
            throw new IOException("Message authentication failed (tampered, injected, replayed or reordered)");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is required by every Java platform", e);
        }
    }

    private static byte[] nonce(long sequence) {
        return ByteBuffer.allocate(12).putInt(0).putLong(sequence).array();
    }
}
