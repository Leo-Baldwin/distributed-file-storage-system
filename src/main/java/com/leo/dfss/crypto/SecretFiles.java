package com.leo.dfss.crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Writing and reading files that hold secrets (key file, cluster token, passphrase files). */
public final class SecretFiles {

    private SecretFiles() {
    }

    /**
     * Writes {@code content} to {@code file}, readable only by its owner, failing if the file
     * already exists. The existence check and the creation are one atomic step (a hard link), so
     * two concurrent writers can never replace each other's secret.
     */
    public static void createNew(Path file, String content) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, ".dfs-secret-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Not a POSIX file system: rely on the user profile's permissions
            }
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.createLink(file, temp); // atomic: fails if the target exists
            } catch (UnsupportedOperationException e) {
                Files.move(temp, file); // no REPLACE_EXISTING: still refuses to overwrite
            }
        } catch (FileAlreadyExistsException e) {
            throw new IOException("Already exists: " + file + " (refusing to overwrite it)", e);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Prints a warning if a secret file can be read by other users. */
    public static void warnIfExposed(Path file) {
        try {
            Set<PosixFilePermission> p = Files.getPosixFilePermissions(file);
            if (p.contains(PosixFilePermission.GROUP_READ) || p.contains(PosixFilePermission.OTHERS_READ)) {
                System.err.println("WARNING: " + file + " is readable by other users; run: chmod 600 " + file);
            }
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }
}
