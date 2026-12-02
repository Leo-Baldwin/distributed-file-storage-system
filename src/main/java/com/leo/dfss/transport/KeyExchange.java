package com.leo.dfss.transport;

import javax.crypto.KeyAgreement;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * One-time X25519 key exchange (built into Java): each side makes a fresh key pair per connection,
 * sends the public half, and combines its private half with the other's public half into a shared
 * secret that is never sent and is forgotten with the connection.
 */
final class KeyExchange {

    private KeyExchange() {
    }

    static KeyPair generate() {
        try {
            return KeyPairGenerator.getInstance("X25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("X25519 is required by every Java 11+ platform", e);
        }
    }

    static String encode(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /** @throws IOException if the text isn't an X25519 public key */
    static PublicKey decode(String text) throws IOException {
        try {
            byte[] bytes = Base64.getDecoder().decode(text);
            if (bytes.length != 44) throw new IOException("Malformed key exchange value");
            return KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(bytes));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new IOException("Malformed key exchange value");
        }
    }

    /**
     * @throws IOException if the peer's key yields an all-zero secret (a known way to force a
     *                     predictable result with "low-order" public keys)
     */
    static byte[] sharedSecret(PrivateKey mine, PublicKey theirs) throws IOException {
        try {
            KeyAgreement ka = KeyAgreement.getInstance("X25519");
            ka.init(mine);
            ka.doPhase(theirs, true);
            byte[] secret = ka.generateSecret();
            boolean allZero = true;
            for (byte b : secret) allZero &= b == 0;
            if (allZero) throw new IOException("Unsafe key exchange value");
            return secret;
        } catch (GeneralSecurityException e) {
            throw new IOException("Key exchange failed", e);
        }
    }
}
