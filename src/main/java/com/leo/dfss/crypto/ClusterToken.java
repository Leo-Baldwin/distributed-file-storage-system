package com.leo.dfss.crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * The cluster token: a random 256-bit secret shared by every machine in the cluster, proving
 * membership during the connection handshake ({@link com.leo.dfss.transport.Handshake}).
 *
 * It is deliberately separate from the data key: storage hosts need the token to take part, but
 * never get the key that decrypts the data they store.
 */
public final class ClusterToken {

    public static final int BYTES = 32;

    private final byte[] secret;

    public ClusterToken(byte[] secret) {
        if (secret == null || secret.length != BYTES) {
            throw new IllegalArgumentException("cluster token must be " + BYTES + " bytes");
        }
        this.secret = secret.clone();
    }

    public static ClusterToken generate() {
        byte[] b = new byte[BYTES];
        new SecureRandom().nextBytes(b);
        return new ClusterToken(b);
    }

    byte[] secret() {
        return secret;
    }

    /** HMAC-SHA256 under the token. */
    public byte[] mac(byte[] message) {
        try {
            return Hkdf.hmac(secret, message);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes the token as hex, readable only by its owner. Never overwrites an existing file. */
    public void save(Path file) throws IOException {
        if (Files.exists(file)) {
            throw new IOException("Token file already exists: " + file + " (refusing to overwrite it)");
        }
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, ".dfs-token-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
            }
            Files.writeString(temp, HexFormat.of().formatHex(secret) + "\n", StandardCharsets.US_ASCII);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static ClusterToken load(Path file) throws IOException {
        String hex = Files.readString(file, StandardCharsets.US_ASCII).strip();
        try {
            return new ClusterToken(HexFormat.of().parseHex(hex));
        } catch (IllegalArgumentException e) {
            throw new IOException("Not a valid cluster token file: " + file, e);
        }
    }

    @Override
    public String toString() {
        return "ClusterToken[redacted]";
    }
}
