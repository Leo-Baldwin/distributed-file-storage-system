package com.leo.dfss.node;

import com.leo.dfss.common.ChunkHashes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Content-addressed chunk storage on a Node's disk.
 *
 * Each chunk is stored under the SHA-256 of its bytes:
 * <pre>
 *   &lt;baseDir&gt;/chunks/ab/cd/abcd...(64 hex chars)
 * </pre>
 * The two directory levels keep any one directory from holding millions of files.
 *
 * Properties that follow from addressing by hash:
 * - Integrity: {@link #put} rejects bytes that don't match the hash they're stored under.
 * - Deduplication: the same bytes are only ever stored once. A damaged existing copy is
 *   detected and rewritten rather than silently kept.
 * - Durability: a chunk is forced to disk before {@link #put} returns, so an acknowledged chunk
 *   survives a power cut.
 * - Safety: a valid hash is 64 hex characters, so it can't be used to escape the chunks directory.
 */
public class ChunkStore {

    private final Path baseDir;
    private final Path chunksDir;

    // Striped locks so a write and a scrub check of the same chunk can't interleave
    private final Object[] locks = new Object[64];

    // Total bytes of chunk data on disk, kept current on every write and delete
    private final java.util.concurrent.atomic.AtomicLong usedBytes = new java.util.concurrent.atomic.AtomicLong();

    public ChunkStore(Path baseDir) {
        this.baseDir = baseDir;
        this.chunksDir = baseDir.resolve("chunks");
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        try {
            for (String hash : listHashes()) {
                usedBytes.addAndGet(sizeOf(hash));
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Cannot scan " + chunksDir, e);
        }
    }

    private long reservedBytes; // guarded by "this": space promised to uploads in progress

    /**
     * Atomically reserves space for an incoming chunk under a quota, so concurrent uploads can't
     * together exceed it. Pair every successful call with {@link #release}.
     *
     * @return false if the chunk wouldn't fit
     */
    public synchronized boolean tryReserve(long bytes, long quotaBytes) {
        if (usedBytes.get() + reservedBytes + bytes > quotaBytes) {
            return false;
        }
        reservedBytes += bytes;
        return true;
    }

    public synchronized void release(long bytes) {
        reservedBytes -= bytes;
    }

    /** @return total bytes of chunk data stored */
    public long usedBytes() {
        return usedBytes.get();
    }

    private Object lockFor(String hash) {
        return locks[Integer.parseInt(hash.substring(0, 2), 16) % locks.length];
    }

    /**
     * Stores a chunk under its hash.
     *
     * @return true if the chunk was newly written, false if it was already present
     * @throws IllegalArgumentException if the hash is invalid or doesn't match the data
     */
    public boolean put(String hash, byte[] data) throws IOException {
        ChunkHashes.requireValid(hash);
        if (data == null) {
            throw new IllegalArgumentException("data cannot be null");
        }
        String actual = ChunkHashes.sha256Hex(data);
        if (!actual.equals(hash)) {
            throw new IllegalArgumentException("Chunk data does not match its hash (expected " + hash
                    + ", got " + actual + ")");
        }

        synchronized (lockFor(hash)) {
            return putLocked(hash, data);
        }
    }

    private boolean putLocked(String hash, byte[] data) throws IOException {
        Path target = pathFor(hash);
        if (Files.exists(target) && isIntact(target, hash)) {
            // Identical content already stored, and the stored copy is good. Mark it as just
            // used: garbage collection never deletes a chunk that was written or touched recently,
            // so a chunk someone is uploading again can't vanish before their commit
            Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
            return false;
        }
        // Either new, or the existing copy is damaged (e.g. truncated by a power cut): (re)write it
        long previousSize = sizeOf(hash);

        // Write to a temporary file, force it to disk, rename it into place, then force the
        // directory entry to disk. Only then is it safe to acknowledge the chunk as stored:
        // a crash at any point leaves either no file or a complete one under the hash name.
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".incoming-", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            forceDirectory(target.getParent());
            usedBytes.addAndGet(data.length - previousSize);
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }

    /**
     * Deletes a chunk (it has more copies in the cluster than it needs).
     *
     * @return true if it was present
     */
    public boolean delete(String hash) throws IOException {
        ChunkHashes.requireValid(hash);
        synchronized (lockFor(hash)) {
            long size = sizeOf(hash);
            boolean deleted = Files.deleteIfExists(pathFor(hash));
            if (deleted) {
                usedBytes.addAndGet(-size);
            }
            return deleted;
        }
    }

    /**
     * Garbage collection's delete: only if the chunk was neither written nor touched (re-uploaded)
     * within the last {@code minAgeMs}. Something touched recently may be about to be committed.
     *
     * @return true if it was deleted
     */
    public boolean deleteIfUntouchedFor(String hash, long minAgeMs) throws IOException {
        ChunkHashes.requireValid(hash);
        synchronized (lockFor(hash)) {
            Path p = pathFor(hash);
            if (!Files.exists(p)) {
                return false;
            }
            if (System.currentTimeMillis() - Files.getLastModifiedTime(p).toMillis() < minAgeMs) {
                return false; // recently written or used: keep it
            }
            long size = sizeOf(hash);
            boolean deleted = Files.deleteIfExists(p);
            if (deleted) {
                usedBytes.addAndGet(-size);
            }
            return deleted;
        }
    }

    /**
     * Checks a stored chunk against its hash and deletes it if it is damaged.
     *
     * A chunk is only deleted when its bytes were read successfully and don't match the hash.
     * A read error (out of file handles, a permissions problem, a passing disk error) says
     * nothing about the data and is thrown instead: deleting on it could wipe good copies on
     * every host that hits the same problem.
     *
     * @return true if the chunk was present but corrupt (and has now been deleted)
     * @throws IOException if the chunk couldn't be read; it is left untouched
     */
    public boolean deleteIfCorrupt(String hash) throws IOException {
        ChunkHashes.requireValid(hash);
        synchronized (lockFor(hash)) {
            Path path = pathFor(hash);
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(path);
            } catch (NoSuchFileException e) {
                return false;
            }
            if (ChunkHashes.sha256Hex(bytes).equals(hash)) {
                return false;
            }
            long size = sizeOf(hash);
            if (Files.deleteIfExists(path)) {
                usedBytes.addAndGet(-size);
            }
            return true;
        }
    }

    /** @return true if the file at {@code path} hashes to {@code hash} */
    private static boolean isIntact(Path path, String hash) {
        try {
            return ChunkHashes.sha256Hex(Files.readAllBytes(path)).equals(hash);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Flushes a directory's entries to disk so a just-renamed file survives a power cut.
     * Supported on Linux (where real nodes run); some platforms refuse to open a directory,
     * which is ignored.
     */
    private static void forceDirectory(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    /**
     * Reads a chunk.
     *
     * @return the chunk bytes, or null if this node doesn't hold the chunk
     */
    public byte[] get(String hash) throws IOException {
        ChunkHashes.requireValid(hash);
        try {
            return Files.readAllBytes(pathFor(hash));
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** @return the stored size of a chunk in bytes, or 0 if it isn't held */
    public long sizeOf(String hash) {
        try {
            return ChunkHashes.isValid(hash) ? Files.size(pathFor(hash)) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    /** @return true if this node holds the chunk (false for invalid hashes) */
    public boolean has(String hash) {
        return ChunkHashes.isValid(hash) && Files.exists(pathFor(hash));
    }

    /**
     * Lists every chunk hash stored on disk. Used to report this node's inventory to the
     * Coordinator, which rebuilds chunk locations from the nodes themselves.
     */
    public List<String> listHashes() throws IOException {
        List<String> hashes = new ArrayList<>();
        if (!Files.isDirectory(chunksDir)) {
            return hashes;
        }
        try (Stream<Path> files = Files.walk(chunksDir, 3)) {
            files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(ChunkHashes::isValid) // skips leftover temp files
                    .forEach(hashes::add);
        }
        return hashes;
    }

    private Path pathFor(String hash) {
        return chunksDir.resolve(hash.substring(0, 2)).resolve(hash.substring(2, 4)).resolve(hash);
    }

    /** @return base directory used by this ChunkStore */
    public Path getBaseDir() {
        return baseDir;
    }

    /** @return root directory that holds the chunk files */
    public Path getChunksDir() {
        return chunksDir;
    }
}
