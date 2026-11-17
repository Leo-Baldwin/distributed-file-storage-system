package com.leo.dfss.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;

/**
 * HKDF with HMAC-SHA256 (RFC 5869): derives independent keys from one master key, so the key
 * that encrypts chunks is never the key that derives nonces or encrypts names.
 */
public final class Hkdf {

    private Hkdf() {
    }

    /**
     * @param ikm    input keying material (the master key)
     * @param salt   optional salt (null = 32 zero bytes)
     * @param info   context label that makes each derived key distinct
     * @param length bytes of output keying material (at most 255 * 32)
     */
    public static byte[] derive(byte[] ikm, byte[] salt, byte[] info, int length) {
        if (length <= 0 || length > 255 * 32) {
            throw new IllegalArgumentException("HKDF output length must be 1..8160 bytes");
        }
        try {
            byte[] prk = hmac(salt == null ? new byte[32] : salt, ikm);           // extract
            ByteArrayOutputStream okm = new ByteArrayOutputStream();              // expand
            byte[] t = new byte[0];
            for (int i = 1; okm.size() < length; i++) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(prk, "HmacSHA256"));
                mac.update(t);
                mac.update(info);
                mac.update((byte) i);
                t = mac.doFinal();
                okm.write(t, 0, t.length);
            }
            byte[] out = new byte[length];
            System.arraycopy(okm.toByteArray(), 0, out, 0, length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is required by every Java platform", e);
        }
    }

    static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
