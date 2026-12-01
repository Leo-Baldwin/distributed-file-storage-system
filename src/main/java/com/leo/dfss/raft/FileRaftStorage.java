package com.leo.dfss.raft;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * {@link RaftStorage} on disk. Raft's guarantees depend on these writes surviving a crash, so
 * every write is forced to the device before the method returns.
 *
 * Files in the directory:
 * <pre>
 *   state     current term and vote                     (replaced atomically)
 *   log       header (the snapshot index it was written against), then
 *             append-only entry records (each: length, payload, CRC-32)
 *   snapshot  last included index/term, whether it replaced the log, data, CRC-32
 *             (replaced atomically)
 * </pre>
 * A record torn by a crash mid-append fails its checksum; on opening, the log is cut back to the
 * last whole record. That's safe: an entry is only acknowledged after its append completed.
 *
 * Saving a snapshot writes the snapshot file and then rewrites the log, so a crash can fall in
 * between. The log header says which snapshot the log was written against: if a newer snapshot
 * replaced the log entirely (its tail belonged to a different history), an older log is ignored.
 */
public final class FileRaftStorage implements RaftStorage {

    private final Path dir;
    private final Path stateFile;
    private final Path logFile;
    private final Path snapshotFile;
    private final Path catchingUpFile;
    private final boolean forceWrites;

    private long currentTerm;
    private String votedFor;
    private final List<LogEntry> entries = new ArrayList<>();
    private long snapshotIndex;
    private long snapshotTerm;
    private byte[] snapshotData;
    private boolean snapshotReplacedLog;
    private FileChannel log;

    private static final int LOG_MAGIC = 0x52414654; // "RAFT"
    private static final int LOG_HEADER = 4 + 8;

    public FileRaftStorage(Path dir) {
        this(dir, true);
    }

    /**
     * @param forceWrites false only for tests that exercise the file formats and restart paths at
     *                    volume; an in-process "crash" can't lose the OS's cache anyway, so forcing
     *                    every write to the device proves nothing there and just loads the disk
     */
    FileRaftStorage(Path dir, boolean forceWrites) {
        this.forceWrites = forceWrites;
        this.dir = dir;
        this.stateFile = dir.resolve("state");
        this.logFile = dir.resolve("log");
        this.snapshotFile = dir.resolve("snapshot");
        this.catchingUpFile = dir.resolve("catching-up");
        try {
            Files.createDirectories(dir);
            loadState();
            loadSnapshot();
            loadLog();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open Raft storage in " + dir, e);
        }
    }

    // ------------------------------------------------------------------ RaftStorage

    @Override public synchronized long currentTerm() { return currentTerm; }
    @Override public synchronized String votedFor() { return votedFor; }

    @Override
    public synchronized void saveTermAndVote(long term, String vote) {
        String content = term + "\n" + (vote == null ? "" : vote) + "\n";
        replaceAtomically(stateFile, content.getBytes(StandardCharsets.UTF_8));
        this.currentTerm = term;
        this.votedFor = vote;
    }

    @Override public synchronized List<LogEntry> entries() { return new ArrayList<>(entries); }

    @Override
    public synchronized void append(List<LogEntry> newEntries) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            for (LogEntry e : newEntries) {
                buf.writeBytes(record(e));
            }
            ByteBuffer bytes = ByteBuffer.wrap(buf.toByteArray());
            while (bytes.hasRemaining()) {
                log.write(bytes);
            }
            if (forceWrites) log.force(true);
            entries.addAll(newEntries);
        } catch (IOException e) {
            throw new UncheckedIOException("Raft log append failed", e);
        }
    }

    @Override
    public synchronized void truncateFrom(long index) {
        List<LogEntry> kept = new ArrayList<>(entries);
        kept.removeIf(e -> e.index() >= index);
        rewriteLog(kept, snapshotIndex); // memory changes only once the disk has
        entries.clear();
        entries.addAll(kept);
    }

    @Override public synchronized long snapshotIndex() { return snapshotIndex; }
    @Override public synchronized long snapshotTerm() { return snapshotTerm; }
    @Override public synchronized byte[] snapshotData() { return snapshotData; }

    @Override
    public synchronized void saveSnapshot(long index, long term, byte[] data, boolean keepFollowingEntries) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(buf);
            out.writeLong(index);
            out.writeLong(term);
            out.writeBoolean(!keepFollowingEntries);
            out.writeInt(data.length);
            out.write(data);
            byte[] body = buf.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(body);
            out.writeInt((int) crc.getValue());
            replaceAtomically(snapshotFile, buf.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException("Raft snapshot write failed", e);
        }
        snapshotIndex = index;
        snapshotTerm = term;
        snapshotData = data;
        snapshotReplacedLog = !keepFollowingEntries;
        List<LogEntry> kept = new ArrayList<>(entries);
        if (keepFollowingEntries) {
            kept.removeIf(e -> e.index() <= index);
        } else {
            kept.clear();
        }
        rewriteLog(kept, index);
        entries.clear();
        entries.addAll(kept);
    }

    @Override
    public synchronized boolean catchingUp() {
        return Files.exists(catchingUpFile);
    }

    @Override
    public synchronized void setCatchingUp(boolean c) {
        if (c) {
            replaceAtomically(catchingUpFile, new byte[0]);
        } else {
            try {
                Files.deleteIfExists(catchingUpFile);
                if (forceWrites) try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
                    d.force(true);
                } catch (IOException | UnsupportedOperationException ignored) {
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Raft storage write failed: " + catchingUpFile, e);
            }
        }
    }

    /** Closes the log file. */
    public synchronized void close() {
        try {
            if (log != null) log.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ loading

    private void loadState() throws IOException {
        if (!Files.exists(stateFile)) return;
        String[] lines = Files.readString(stateFile, StandardCharsets.UTF_8).split("\n", -1);
        currentTerm = Long.parseLong(lines[0].trim());
        votedFor = lines.length > 1 && !lines[1].isEmpty() ? lines[1] : null;
    }

    private void loadSnapshot() throws IOException {
        if (!Files.exists(snapshotFile)) return;
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(snapshotFile));
        long index = b.getLong();
        long term = b.getLong();
        boolean replacedLog = b.get() != 0;
        int len = b.getInt();
        byte[] data = new byte[len];
        b.get(data);
        int stored = b.getInt();
        CRC32 crc = new CRC32();
        crc.update(b.array(), 0, 8 + 8 + 1 + 4 + len);
        if ((int) crc.getValue() != stored) {
            // Written atomically, so this means the disk itself corrupted it: refuse to guess
            throw new IOException("Raft snapshot failed its checksum: " + snapshotFile);
        }
        snapshotIndex = index;
        snapshotTerm = term;
        snapshotData = data;
        snapshotReplacedLog = replacedLog;
    }

    private void loadLog() throws IOException {
        if (!Files.exists(logFile)) {
            rewriteLog(List.of(), snapshotIndex); // a fresh log, created atomically with its header
            return;
        }
        log = FileChannel.open(logFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
        ByteBuffer all = ByteBuffer.allocate((int) log.size());
        while (all.hasRemaining() && log.read(all) >= 0) {
        }
        all.flip();
        if (all.remaining() < LOG_HEADER || all.getInt() != LOG_MAGIC) {
            // The header is only ever written atomically, so this isn't a torn write
            throw new IOException("Raft log has no valid header: " + logFile);
        }
        long base = all.getLong();
        // A crash after saving a snapshot that replaced the log, but before the log was rewritten:
        // this log belongs to the history the snapshot replaced
        boolean stale = snapshotReplacedLog && base < snapshotIndex;
        long goodUpTo = LOG_HEADER;
        while (all.remaining() >= 4) {
            int start = all.position();
            int len = all.getInt();
            if (len < 20 || all.remaining() < len + 4) break; // torn record at the end
            byte[] payload = new byte[len];
            all.get(payload);
            int stored = all.getInt();
            CRC32 crc = new CRC32();
            crc.update(payload);
            if ((int) crc.getValue() != stored) break;
            LogEntry e = parse(payload);
            if (!stale && e.index() > snapshotIndex) entries.add(e);
            goodUpTo = all.position();
            if (start == goodUpTo) break;
        }
        if (goodUpTo < log.size()) {
            // A crash mid-append left a partial record: cut it off
            log.truncate(goodUpTo);
            log.force(true);
        }
        log.position(goodUpTo);
        if (stale) {
            rewriteLog(List.of(), snapshotIndex);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] record(LogEntry e) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(buf);
        payload.writeLong(e.term());
        payload.writeLong(e.index());
        payload.writeInt(e.command() == null ? -1 : e.command().length);
        if (e.command() != null) payload.write(e.command());
        byte[] p = buf.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(p);
        ByteBuffer out = ByteBuffer.allocate(4 + p.length + 4);
        out.putInt(p.length).put(p).putInt((int) crc.getValue());
        return out.array();
    }

    private static LogEntry parse(byte[] payload) {
        ByteBuffer b = ByteBuffer.wrap(payload);
        long term = b.getLong();
        long index = b.getLong();
        int len = b.getInt();
        byte[] command = null;
        if (len >= 0) {
            command = new byte[len];
            b.get(command);
        }
        return new LogEntry(term, index, command);
    }

    /**
     * Replaces the whole log (truncation, compaction), atomically. If it fails, the old file and
     * the open channel to it are untouched, so storage stays usable.
     */
    private void rewriteLog(List<LogEntry> newEntries, long base) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            buf.writeBytes(ByteBuffer.allocate(LOG_HEADER).putInt(LOG_MAGIC).putLong(base).array());
            for (LogEntry e : newEntries) buf.writeBytes(record(e));
            replaceAtomically(logFile, buf.toByteArray());
            FileChannel old = log;
            log = FileChannel.open(logFile, StandardOpenOption.READ, StandardOpenOption.WRITE);
            log.position(log.size());
            if (old != null) old.close();
        } catch (IOException e) {
            throw new UncheckedIOException("Raft log rewrite failed", e);
        }
    }

    /** Writes a file via a temporary file, forced to disk, then renamed into place. */
    private void replaceAtomically(Path target, byte[] content) {
        try {
            Path temp = Files.createTempFile(dir, ".raft-", ".tmp");
            try {
                try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                    ByteBuffer b = ByteBuffer.wrap(content);
                    while (b.hasRemaining()) ch.write(b);
                    if (forceWrites) ch.force(true);
                }
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                if (forceWrites) try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
                    d.force(true); // make the rename itself durable
                } catch (IOException | UnsupportedOperationException ignored) {
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Raft storage write failed: " + target, e);
        }
    }
}
