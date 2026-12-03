package com.leo.dfss.meta;

import com.leo.dfss.common.ChunkHashes;
import com.leo.dfss.coordinator.FileMetadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;

/**
 * The Coordinator's durable metadata, in a single SQLite file.
 *
 * Stores what only the Coordinator knows: the files, the ordered chunk hashes that make up each
 * committed file, and every node it has seen. It deliberately does NOT store which node holds
 * which chunk: nodes report that themselves on (re)registration, so it is rebuilt in memory and
 * can never go stale on disk.
 *
 * It is also the state machine the coordinators' replicated log drives ({@link #apply}): each
 * applied command and the log position it came from are written in one transaction, so a crash
 * can neither lose an applied change nor apply one twice. {@link #snapshot} and {@link #restore}
 * copy or replace the whole database for log compaction and for catching up a coordinator.
 *
 * Thread-safety: one JDBC connection, every method synchronised.
 */
public final class MetadataStore implements AutoCloseable {

    /** A node as last seen, used to restore the registry after a Coordinator restart. */
    public record StoredNode(String nodeId, String host, int port, String failureDomain,
                             long capacityBytes, long freeBytes, long lastSeenEpochMs) {
    }

    private Connection db;
    private final Path dbFile;
    private long appliedIndex;

    private MetadataStore(Connection db, Path dbFile) throws SQLException {
        this.db = db;
        this.dbFile = dbFile;
        this.appliedIndex = readAppliedIndex();
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    /** Runs {@code work} as one transaction: all of it is kept, or none. */
    private <T> T transaction(String operation, SqlWork<T> work) {
        try {
            db.setAutoCommit(false);
            try {
                T result = work.run();
                db.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                db.rollback();
                throw e;
            } finally {
                db.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new MetadataException(operation, e);
        }
    }

    /** Opens (creating if needed) the metadata database at {@code dbFile}. */
    public static MetadataStore open(Path dbFile) {
        try {
            Path parent = dbFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            return new MetadataStore(connect(dbFile), dbFile.toAbsolutePath());
        } catch (Exception e) {
            throw new IllegalStateException("Cannot open metadata database " + dbFile, e);
        }
    }

    private static Connection connect(Path dbFile) throws SQLException {
        Connection db = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        try (Statement st = db.createStatement()) {
            createSchema(st);
        } catch (SQLException | RuntimeException e) {
            db.close(); // don't leak the connection if setup fails
            throw e;
        }
        return db;
    }

    private static void addColumnIfMissing(Statement st, String table, String column, String type) throws SQLException {
        try (ResultSet rs = st.executeQuery(
                "SELECT 1 FROM pragma_table_info('" + table + "') WHERE name = '" + column + "'")) {
            if (rs.next()) {
                return;
            }
        }
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    private static void createSchema(Statement st) throws SQLException {
        st.execute("PRAGMA journal_mode=WAL");     // crash-safe, readers don't block the writer
        st.execute("PRAGMA synchronous=FULL");      // a committed file survives power loss
        st.execute("PRAGMA foreign_keys=ON");
        st.execute("""
                CREATE TABLE IF NOT EXISTS nodes (
                    node_id        TEXT PRIMARY KEY,
                    host           TEXT NOT NULL,
                    port           INTEGER NOT NULL,
                    failure_domain TEXT NOT NULL,
                    capacity_bytes INTEGER NOT NULL,
                    free_bytes     INTEGER NOT NULL,
                    last_seen_ms   INTEGER NOT NULL
                )""");
        st.execute("""
                CREATE TABLE IF NOT EXISTS files (
                    file_id      TEXT PRIMARY KEY,
                    name         TEXT NOT NULL,
                    size_bytes   INTEGER NOT NULL,
                    chunk_size   INTEGER NOT NULL,
                    status       TEXT NOT NULL,
                    created_ms   INTEGER NOT NULL,
                    committed_ms INTEGER,
                    copies       INTEGER NOT NULL DEFAULT 3
                )""");
        // Databases created by earlier versions lack these columns
        addColumnIfMissing(st, "files", "copies", "INTEGER NOT NULL DEFAULT 3");
        addColumnIfMissing(st, "files", "data_shards", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(st, "files", "parity_shards", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(st, "files", "encrypted", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(st, "files", "manifest_mac", "TEXT");
        st.execute("""
                CREATE TABLE IF NOT EXISTS file_shards (
                    file_id     TEXT NOT NULL REFERENCES files(file_id) ON DELETE CASCADE,
                    chunk_index INTEGER NOT NULL,
                    shard_index INTEGER NOT NULL,
                    hash        TEXT NOT NULL,
                    PRIMARY KEY (file_id, chunk_index, shard_index)
                )""");
        st.execute("CREATE INDEX IF NOT EXISTS file_shards_by_hash ON file_shards(hash)");
        st.execute("CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        // Backup snapshots: client-encrypted label and manifest; the chunks each one needs
        st.execute("""
                CREATE TABLE IF NOT EXISTS snapshots (
                    snapshot_id  TEXT PRIMARY KEY,
                    created_ms   INTEGER NOT NULL,
                    label        TEXT NOT NULL,
                    manifest_mac TEXT NOT NULL,
                    copies       INTEGER NOT NULL
                )""");
        st.execute("""
                CREATE TABLE IF NOT EXISTS snapshot_chunks (
                    snapshot_id TEXT NOT NULL REFERENCES snapshots(snapshot_id) ON DELETE CASCADE,
                    role        INTEGER NOT NULL,
                    idx         INTEGER NOT NULL,
                    hash        TEXT NOT NULL,
                    PRIMARY KEY (snapshot_id, role, idx)
                )""");
        st.execute("CREATE INDEX IF NOT EXISTS snapshot_chunks_by_hash ON snapshot_chunks(hash)");
        addColumnIfMissing(st, "snapshots", "forget_verifier", "TEXT");
        // Snapshots that were forgotten: never re-added (e.g. by merging an older catalog backup)
        st.execute("CREATE TABLE IF NOT EXISTS forgotten_snapshots (snapshot_id TEXT PRIMARY KEY)");
        // How far through the replicated log this catalog is (one row)
        st.execute("CREATE TABLE IF NOT EXISTS raft_state (id INTEGER PRIMARY KEY CHECK (id = 1), applied_index INTEGER NOT NULL)");
        st.execute("""
                CREATE TABLE IF NOT EXISTS file_chunks (
                    file_id     TEXT NOT NULL REFERENCES files(file_id) ON DELETE CASCADE,
                    chunk_index INTEGER NOT NULL,
                    hash        TEXT NOT NULL,
                    PRIMARY KEY (file_id, chunk_index)
                )""");
        // Lets later phases (repair, garbage collection) find every file using a chunk
        st.execute("CREATE INDEX IF NOT EXISTS file_chunks_by_hash ON file_chunks(hash)");
    }

    // ---------------------------------------------------------------- nodes

    public synchronized void upsertNode(StoredNode n) {
        try {
            upsertNodeTx(n);
        } catch (SQLException e) {
            throw new MetadataException("upsertNode", e);
        }
    }

    private void upsertNodeTx(StoredNode n) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement("""
                INSERT INTO nodes (node_id, host, port, failure_domain, capacity_bytes, free_bytes, last_seen_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(node_id) DO UPDATE SET host=excluded.host, port=excluded.port,
                    failure_domain=excluded.failure_domain, capacity_bytes=excluded.capacity_bytes,
                    free_bytes=excluded.free_bytes, last_seen_ms=excluded.last_seen_ms""")) {
            ps.setString(1, n.nodeId());
            ps.setString(2, n.host());
            ps.setInt(3, n.port());
            ps.setString(4, n.failureDomain());
            ps.setLong(5, n.capacityBytes());
            ps.setLong(6, n.freeBytes());
            ps.setLong(7, n.lastSeenEpochMs());
            ps.executeUpdate();
        }
    }

    /** Moves nodes' last-seen times forward (never back); unknown nodes are ignored. */
    private void nodesSeenTx(Map<String, Long> lastSeen) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE nodes SET last_seen_ms = MAX(last_seen_ms, ?) WHERE node_id = ?")) {
            for (Map.Entry<String, Long> e : lastSeen.entrySet()) {
                ps.setLong(1, e.getValue());
                ps.setString(2, e.getKey());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    public synchronized List<StoredNode> loadNodes() {
        List<StoredNode> nodes = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("SELECT node_id, host, port, failure_domain, capacity_bytes, "
                     + "free_bytes, last_seen_ms FROM nodes")) {
            while (rs.next()) {
                nodes.add(new StoredNode(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                        rs.getLong(5), rs.getLong(6), rs.getLong(7)));
            }
        } catch (SQLException e) {
            throw new MetadataException("loadNodes", e);
        }
        return nodes;
    }

    // ---------------------------------------------------------------- files

    /** Records a new file in the UPLOADING state. */
    public synchronized void insertFile(FileMetadata f) {
        try {
            insertFileTx(f);
        } catch (SQLException e) {
            throw new MetadataException("insertFile", e);
        }
    }

    /** @return false if a file with that ID already exists */
    private boolean insertFileTx(FileMetadata f) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO files (file_id, name, size_bytes, chunk_size, status, created_ms, copies, data_shards, "
                        + "parity_shards, encrypted) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, f.fileId());
            ps.setString(2, f.fileName());
            ps.setLong(3, f.totalSizeBytes());
            ps.setInt(4, f.chunkSizeBytes());
            ps.setString(5, f.status().name());
            ps.setLong(6, f.createdEpochMs());
            ps.setInt(7, f.copies());
            ps.setInt(8, f.dataShards());
            ps.setInt(9, f.parityShards());
            ps.setInt(10, f.encrypted() ? 1 : 0);
            try {
                ps.executeUpdate();
                return true;
            } catch (SQLException e) {
                if (getFileTx(f.fileId()).isPresent()) {
                    return false; // duplicate ID: leave the existing file alone
                }
                throw e;
            }
        }
    }

    public synchronized Optional<FileMetadata> getFile(String fileId) {
        try {
            return getFileTx(fileId);
        } catch (SQLException e) {
            throw new MetadataException("getFile", e);
        }
    }

    private Optional<FileMetadata> getFileTx(String fileId) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT file_id, name, size_bytes, chunk_size, status, created_ms, copies, data_shards, parity_shards, "
                        + "encrypted FROM files WHERE file_id = ?")) {
            ps.setString(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new FileMetadata(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
                        FileMetadata.Status.valueOf(rs.getString(5)), rs.getLong(6), rs.getInt(7),
                        rs.getInt(8), rs.getInt(9), rs.getInt(10) != 0));
            }
        }
    }

    /**
     * Atomically stores the file's chunk list and marks it COMPLETE.
     *
     * @return false if the file doesn't exist or isn't UPLOADING (so a file can only be committed once)
     */
    public synchronized boolean commitFile(String fileId, List<String> chunkHashes, long committedEpochMs) {
        return commitFile(fileId, chunkHashes, null, null, committedEpochMs);
    }

    public synchronized boolean commitFile(String fileId, List<String> chunkHashes, List<List<String>> shardHashes,
                                           long committedEpochMs) {
        return commitFile(fileId, chunkHashes, shardHashes, null, committedEpochMs);
    }

    /**
     * Atomically stores the file's chunk list (and, for an erasure-coded file, each chunk's shard
     * hashes) and marks it COMPLETE.
     *
     * @param shardHashes per chunk, its k + m shard hashes in order; null for a file with full copies
     * @return false if the file doesn't exist or isn't UPLOADING (so a file can only be committed once)
     */
    public synchronized boolean commitFile(String fileId, List<String> chunkHashes, List<List<String>> shardHashes,
                                           String manifestMac, long committedEpochMs) {
        return transaction("commitFile", () -> commitFileTx(fileId, chunkHashes, shardHashes, manifestMac, committedEpochMs));
    }

    private boolean commitFileTx(String fileId, List<String> chunkHashes, List<List<String>> shardHashes,
                                 String manifestMac, long committedEpochMs) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE files SET status = 'COMPLETE', committed_ms = ?, manifest_mac = ? "
                        + "WHERE file_id = ? AND status = 'UPLOADING'")) {
            ps.setLong(1, committedEpochMs);
            ps.setString(2, manifestMac);
            ps.setString(3, fileId);
            if (ps.executeUpdate() != 1) {
                return false; // nothing written
            }
        }
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO file_chunks (file_id, chunk_index, hash) VALUES (?, ?, ?)")) {
            for (int i = 0; i < chunkHashes.size(); i++) {
                ps.setString(1, fileId);
                ps.setInt(2, i);
                ps.setString(3, chunkHashes.get(i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        if (shardHashes != null) {
            try (PreparedStatement ps = db.prepareStatement(
                    "INSERT INTO file_shards (file_id, chunk_index, shard_index, hash) VALUES (?, ?, ?, ?)")) {
                for (int c = 0; c < shardHashes.size(); c++) {
                    List<String> shards = shardHashes.get(c);
                    for (int sh = 0; sh < shards.size(); sh++) {
                        ps.setString(1, fileId);
                        ps.setInt(2, c);
                        ps.setInt(3, sh);
                        ps.setString(4, shards.get(sh));
                        ps.addBatch();
                    }
                }
                ps.executeBatch();
            }
        }
        return true;
    }

    /** @return the committed file's chunk hashes in order (empty if none) */
    public synchronized List<String> getFileChunks(String fileId) {
        List<String> hashes = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT hash FROM file_chunks WHERE file_id = ? ORDER BY chunk_index")) {
            ps.setString(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    hashes.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new MetadataException("getFileChunks", e);
        }
        return hashes;
    }

    /**
     * For every chunk used by a committed file, how many copies it needs: the highest copy count
     * of any file using it (a chunk shared by a 2-copy and a 4-copy file needs 4).
     */
    public synchronized Map<String, Integer> loadRequiredCopies() {
        Map<String, Integer> required = new HashMap<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT fc.hash, MAX(f.copies) FROM file_chunks fc
                     JOIN files f ON f.file_id = fc.file_id
                     WHERE f.status = 'COMPLETE' AND f.data_shards = 0
                     GROUP BY fc.hash""")) {
            while (rs.next()) {
                required.put(rs.getString(1), rs.getInt(2));
            }
        } catch (SQLException e) {
            throw new MetadataException("loadRequiredCopies", e);
        }
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT sc.hash, MAX(s.copies) FROM snapshot_chunks sc
                     JOIN snapshots s ON s.snapshot_id = sc.snapshot_id
                     GROUP BY sc.hash""")) {
            while (rs.next()) {
                required.merge(rs.getString(1), rs.getInt(2), Math::max);
            }
        } catch (SQLException e) {
            throw new MetadataException("loadRequiredCopies", e);
        }
        return required;
    }

    /** @return the client's manifest tag for a committed encrypted file, or null */
    public synchronized String getManifestMac(String fileId) {
        try (PreparedStatement ps = db.prepareStatement("SELECT manifest_mac FROM files WHERE file_id = ?")) {
            ps.setString(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new MetadataException("getManifestMac", e);
        }
    }

    /** @return the committed file's shard hashes, per chunk in order (empty for a file with full copies) */
    public synchronized List<List<String>> getFileShards(String fileId) {
        List<List<String>> chunks = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT chunk_index, hash FROM file_shards WHERE file_id = ? ORDER BY chunk_index, shard_index")) {
            ps.setString(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int chunk = rs.getInt(1);
                    while (chunks.size() <= chunk) {
                        chunks.add(new ArrayList<>());
                    }
                    chunks.get(chunk).add(rs.getString(2));
                }
            }
        } catch (SQLException e) {
            throw new MetadataException("getFileShards", e);
        }
        return chunks;
    }

    /** One erasure-coded chunk: its k + m shard hashes, in order. */
    public record Stripe(String fileId, int chunkIndex, int dataShards, int parityShards, List<String> shardHashes) {
    }

    /** @return every stripe of every committed erasure-coded file, for the repair loop */
    public synchronized List<Stripe> loadStripes() {
        List<Stripe> stripes = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT s.file_id, s.chunk_index, f.data_shards, f.parity_shards, s.hash
                     FROM file_shards s JOIN files f ON f.file_id = s.file_id
                     WHERE f.status = 'COMPLETE'
                     ORDER BY s.file_id, s.chunk_index, s.shard_index""")) {
            String file = null;
            int chunk = -1, k = 0, m = 0;
            List<String> hashes = null;
            while (rs.next()) {
                if (!rs.getString(1).equals(file) || rs.getInt(2) != chunk) {
                    if (hashes != null) stripes.add(new Stripe(file, chunk, k, m, hashes));
                    file = rs.getString(1);
                    chunk = rs.getInt(2);
                    k = rs.getInt(3);
                    m = rs.getInt(4);
                    hashes = new ArrayList<>();
                }
                hashes.add(rs.getString(5));
            }
            if (hashes != null) stripes.add(new Stripe(file, chunk, k, m, hashes));
        } catch (SQLException e) {
            throw new MetadataException("loadStripes", e);
        }
        return stripes;
    }

    // ---------------------------------------------------------------- settings

    public synchronized String getSetting(String key) {
        try (PreparedStatement ps = db.prepareStatement("SELECT value FROM settings WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new MetadataException("getSetting", e);
        }
    }

    public synchronized void putSetting(String key, String value) {
        try {
            putSettingTx(key, value);
        } catch (SQLException e) {
            throw new MetadataException("putSetting", e);
        }
    }

    private void putSettingTx(String key, String value) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    // ---------------------------------------------------------------- catalog backup

    /** @return when the most recent file was committed (0 if none) */
    public synchronized long maxCommittedEpochMs() {
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(committed_ms), 0) FROM files WHERE status = 'COMPLETE'")) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            throw new MetadataException("maxCommittedEpochMs", e);
        }
    }

    /** @return every committed file, with its chunk and shard lists (three queries in total) */
    public synchronized List<CatalogSnapshot.FileEntry> exportCatalog() {
        Map<String, List<String>> chunks = new HashMap<>();
        Map<String, List<List<String>>> shards = new HashMap<>();
        try (Statement st = db.createStatement()) {
            try (ResultSet rs = st.executeQuery("""
                    SELECT fc.file_id, fc.hash FROM file_chunks fc JOIN files f ON f.file_id = fc.file_id
                    WHERE f.status = 'COMPLETE' ORDER BY fc.file_id, fc.chunk_index""")) {
                while (rs.next()) {
                    chunks.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
                }
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT s.file_id, s.chunk_index, s.hash FROM file_shards s JOIN files f ON f.file_id = s.file_id
                    WHERE f.status = 'COMPLETE' ORDER BY s.file_id, s.chunk_index, s.shard_index""")) {
                while (rs.next()) {
                    List<List<String>> perChunk = shards.computeIfAbsent(rs.getString(1), k -> new ArrayList<>());
                    int chunk = rs.getInt(2);
                    while (perChunk.size() <= chunk) perChunk.add(new ArrayList<>());
                    perChunk.get(chunk).add(rs.getString(3));
                }
            }
            List<CatalogSnapshot.FileEntry> files = new ArrayList<>();
            try (ResultSet rs = st.executeQuery("""
                    SELECT file_id, name, size_bytes, chunk_size, copies, data_shards, parity_shards, encrypted,
                           manifest_mac, created_ms
                    FROM files WHERE status = 'COMPLETE' ORDER BY file_id""")) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    files.add(new CatalogSnapshot.FileEntry(id, rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5),
                            rs.getInt(6), rs.getInt(7), rs.getInt(8) != 0, rs.getString(9), rs.getLong(10),
                            chunks.getOrDefault(id, List.of()), shards.getOrDefault(id, List.of())));
                }
            }
            return files;
        } catch (SQLException e) {
            throw new MetadataException("exportCatalog", e);
        }
    }

    /**
     * Restores files from a catalog backup, as COMPLETE. Files already present are left alone, so
     * importing several backups merges them. The whole import is one transaction: if any entry
     * is malformed, nothing is imported.
     *
     * @return number of files imported
     * @throws IllegalArgumentException if an entry is malformed (nothing is imported)
     */
    public synchronized int importCatalog(List<CatalogSnapshot.FileEntry> files, long importedEpochMs) {
        validateCatalog(files);
        return transaction("importCatalog", () -> importCatalogTx(files, importedEpochMs));
    }

    /**
     * @throws IllegalArgumentException if any entry is malformed (check before proposing an import,
     *                                  so the whole backup is accepted or rejected as one)
     */
    public static void validateCatalog(List<CatalogSnapshot.FileEntry> files) {
        for (CatalogSnapshot.FileEntry f : files) {
            validate(f);
        }
    }

    private int importCatalogTx(List<CatalogSnapshot.FileEntry> files, long importedEpochMs) throws SQLException {
        int imported = 0;
        for (CatalogSnapshot.FileEntry f : files) {
            try (PreparedStatement ps = db.prepareStatement("""
                    INSERT OR IGNORE INTO files (file_id, name, size_bytes, chunk_size, status, created_ms,
                        committed_ms, copies, data_shards, parity_shards, encrypted, manifest_mac)
                    VALUES (?, ?, ?, ?, 'COMPLETE', ?, ?, ?, ?, ?, ?, ?)""")) {
                ps.setString(1, f.fileId());
                ps.setString(2, f.name());
                ps.setLong(3, f.sizeBytes());
                ps.setInt(4, f.chunkSizeBytes());
                ps.setLong(5, f.createdEpochMs());
                ps.setLong(6, importedEpochMs);
                ps.setInt(7, f.copies());
                ps.setInt(8, f.dataShards());
                ps.setInt(9, f.parityShards());
                ps.setInt(10, f.encrypted() ? 1 : 0);
                ps.setString(11, f.manifestMac());
                if (ps.executeUpdate() == 0) {
                    continue; // already known
                }
            }
            try (PreparedStatement ps = db.prepareStatement(
                    "INSERT INTO file_chunks (file_id, chunk_index, hash) VALUES (?, ?, ?)")) {
                for (int i = 0; i < f.chunkHashes().size(); i++) {
                    ps.setString(1, f.fileId());
                    ps.setInt(2, i);
                    ps.setString(3, f.chunkHashes().get(i));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = db.prepareStatement(
                    "INSERT INTO file_shards (file_id, chunk_index, shard_index, hash) VALUES (?, ?, ?, ?)")) {
                for (int c = 0; c < f.shardHashes().size(); c++) {
                    for (int sh = 0; sh < f.shardHashes().get(c).size(); sh++) {
                        ps.setString(1, f.fileId());
                        ps.setInt(2, c);
                        ps.setInt(3, sh);
                        ps.setString(4, f.shardHashes().get(c).get(sh));
                        ps.addBatch();
                    }
                }
                ps.executeBatch();
            }
            imported++;
        }
        return imported;
    }

    /** Rejects malformed entries before anything is written: a backup is untrusted input. */
    private static void validate(CatalogSnapshot.FileEntry f) {
        if (f == null || f.fileId() == null || f.fileId().isBlank() || f.name() == null || f.name().isBlank()
                || f.name().contains("/") || f.name().contains("\\") || f.sizeBytes() < 0 || f.chunkSizeBytes() <= 0
                || f.copies() < 1 || f.dataShards() < 0 || f.parityShards() < 0 || f.chunkHashes() == null
                || f.shardHashes() == null) {
            throw new IllegalArgumentException("malformed catalog entry");
        }
        long chunks = FileMetadata.totalChunks(f.sizeBytes(), f.chunkSizeBytes());
        if (f.chunkHashes().size() != chunks || !f.chunkHashes().stream().allMatch(ChunkHashes::isValid)) {
            throw new IllegalArgumentException("catalog entry " + f.fileId() + " has a bad chunk list");
        }
        if (f.dataShards() > 0) {
            int n = f.dataShards() + f.parityShards();
            if (f.shardHashes().size() != chunks || f.shardHashes().stream()
                    .anyMatch(s -> s == null || s.size() != n || !s.stream().allMatch(ChunkHashes::isValid))) {
                throw new IllegalArgumentException("catalog entry " + f.fileId() + " has a bad shard list");
            }
        } else if (!f.shardHashes().isEmpty()) {
            throw new IllegalArgumentException("catalog entry " + f.fileId() + " has unexpected shards");
        }
    }

    // ---------------------------------------------------------------- backup snapshots

    /** Longest (encrypted) snapshot label: room for a folder path of about 700 characters. */
    public static final int MAX_LABEL_CHARS = 1024;

    /** Most chunks one snapshot may reference (its list must fit one message and one log entry). */
    public static final int MAX_SNAPSHOT_CHUNKS = 300_000;

    /** @return true if a snapshot record is well formed (checked identically everywhere it's applied) */
    public static boolean isValidSnapshot(CatalogSnapshot.SnapshotEntry s) {
        return s != null && s.snapshotId() != null && s.snapshotId().matches("[0-9a-f-]{36}")
                && s.label() != null && !s.label().isBlank() && s.label().length() <= MAX_LABEL_CHARS
                && s.manifestMac() != null && s.manifestMac().matches("[0-9a-f]{64}")
                && s.copies() >= 1 && s.copies() <= 16
                && s.manifestHashes() != null && !s.manifestHashes().isEmpty() && s.dataHashes() != null
                && s.manifestHashes().size() + s.dataHashes().size() <= MAX_SNAPSHOT_CHUNKS
                && s.manifestHashes().stream().allMatch(ChunkHashes::isValid)
                && s.dataHashes().stream().allMatch(ChunkHashes::isValid)
                && (s.forgetVerifier() == null || s.forgetVerifier().matches("[0-9a-f]{64}"));
    }

    /** @return false if a snapshot with that ID already exists, or was forgotten (it stays gone) */
    private boolean commitSnapshotTx(CatalogSnapshot.SnapshotEntry s) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement("SELECT 1 FROM forgotten_snapshots WHERE snapshot_id = ?")) {
            ps.setString(1, s.snapshotId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return false;
            }
        }
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT OR IGNORE INTO snapshots (snapshot_id, created_ms, label, manifest_mac, copies, forget_verifier) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, s.snapshotId());
            ps.setLong(2, s.createdEpochMs());
            ps.setString(3, s.label());
            ps.setString(4, s.manifestMac());
            ps.setInt(5, s.copies());
            ps.setString(6, s.forgetVerifier());
            if (ps.executeUpdate() == 0) {
                return false;
            }
        }
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO snapshot_chunks (snapshot_id, role, idx, hash) VALUES (?, ?, ?, ?)")) {
            int role = 0;
            for (List<String> list : List.of(s.manifestHashes(), s.dataHashes())) {
                for (int i = 0; i < list.size(); i++) {
                    ps.setString(1, s.snapshotId());
                    ps.setInt(2, role);
                    ps.setInt(3, i);
                    ps.setString(4, list.get(i));
                    ps.addBatch();
                }
                role++;
            }
            ps.executeBatch();
        }
        return true;
    }

    /** @return every chunk a committed file (its chunks or erasure-coded shards) or a snapshot needs */
    public synchronized java.util.Set<String> referencedChunks() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT fc.hash FROM file_chunks fc JOIN files f ON f.file_id = fc.file_id WHERE f.status = 'COMPLETE'
                     UNION SELECT fs.hash FROM file_shards fs JOIN files f ON f.file_id = fs.file_id WHERE f.status = 'COMPLETE'
                     UNION SELECT hash FROM snapshot_chunks""")) {
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (SQLException e) {
            throw new MetadataException("referencedChunks", e);
        }
    }

    /** @return how many of the snapshots existed and were removed (their chunk lists go with them) */
    private int forgetSnapshotsTx(List<String> ids) throws SQLException {
        int removed = 0;
        try (PreparedStatement del = db.prepareStatement("DELETE FROM snapshots WHERE snapshot_id = ?");
             PreparedStatement tomb = db.prepareStatement("INSERT OR IGNORE INTO forgotten_snapshots (snapshot_id) VALUES (?)")) {
            for (String id : ids) {
                del.setString(1, id);
                removed += del.executeUpdate();
                tomb.setString(1, id); // recorded even if absent here: it may arrive later from a backup
                tomb.executeUpdate();
            }
        }
        return removed;
    }

    /** @return every forgotten snapshot's ID (they must never come back) */
    public synchronized List<String> forgottenSnapshots() {
        List<String> out = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("SELECT snapshot_id FROM forgotten_snapshots ORDER BY snapshot_id")) {
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (SQLException e) {
            throw new MetadataException("forgottenSnapshots", e);
        }
    }

    /** @return true if this snapshot was forgotten */
    public synchronized boolean isForgotten(String snapshotId) {
        try (PreparedStatement ps = db.prepareStatement("SELECT 1 FROM forgotten_snapshots WHERE snapshot_id = ?")) {
            ps.setString(1, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new MetadataException("isForgotten", e);
        }
    }

    /** @return every snapshot, oldest first, with its chunk lists */
    public synchronized List<CatalogSnapshot.SnapshotEntry> loadSnapshots() {
        Map<String, List<String>> manifest = new HashMap<>();
        Map<String, List<String>> data = new HashMap<>();
        List<CatalogSnapshot.SnapshotEntry> out = new ArrayList<>();
        try (Statement st = db.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT snapshot_id, role, hash FROM snapshot_chunks ORDER BY snapshot_id, role, idx")) {
                while (rs.next()) {
                    (rs.getInt(2) == 0 ? manifest : data).computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(3));
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT snapshot_id, created_ms, label, manifest_mac, copies, forget_verifier FROM snapshots "
                            + "ORDER BY created_ms, snapshot_id")) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    out.add(new CatalogSnapshot.SnapshotEntry(id, rs.getLong(2), rs.getString(3), rs.getString(4),
                            rs.getInt(5), manifest.getOrDefault(id, List.of()), data.getOrDefault(id, List.of()),
                            rs.getString(6)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new MetadataException("loadSnapshots", e);
        }
    }

    /** @return one snapshot with its chunk lists, if present */
    public synchronized Optional<CatalogSnapshot.SnapshotEntry> getSnapshot(String snapshotId) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT created_ms, label, manifest_mac, copies, forget_verifier FROM snapshots WHERE snapshot_id = ?")) {
            ps.setString(1, snapshotId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                List<List<String>> lists = List.of(new ArrayList<>(), new ArrayList<>());
                try (PreparedStatement q = db.prepareStatement(
                        "SELECT role, hash FROM snapshot_chunks WHERE snapshot_id = ? ORDER BY role, idx")) {
                    q.setString(1, snapshotId);
                    try (ResultSet c = q.executeQuery()) {
                        while (c.next()) lists.get(c.getInt(1)).add(c.getString(2));
                    }
                }
                return Optional.of(new CatalogSnapshot.SnapshotEntry(snapshotId, rs.getLong(1), rs.getString(2),
                        rs.getString(3), rs.getInt(4), lists.get(0), lists.get(1), rs.getString(5)));
            }
        } catch (SQLException e) {
            throw new MetadataException("getSnapshot", e);
        }
    }

    // ---------------------------------------------------------------- replicated log state machine

    /** @return the last replicated-log index applied to this catalog (0 if none) */
    public synchronized long appliedIndex() {
        return appliedIndex;
    }

    private long readAppliedIndex() throws SQLException {
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("SELECT applied_index FROM raft_state WHERE id = 1")) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private void setAppliedIndexTx(long index) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO raft_state (id, applied_index) VALUES (1, ?) "
                        + "ON CONFLICT(id) DO UPDATE SET applied_index = excluded.applied_index")) {
            ps.setLong(1, index);
            ps.executeUpdate();
        }
    }

    /**
     * Applies one command from the replicated log, together with recording {@code index}, in one
     * transaction. Deterministic: a command that is invalid here is invalid on every coordinator,
     * and changes nothing anywhere.
     *
     * @return the command's result: for InsertFile / CommitFile, whether it took effect; for
     * ImportCatalog, the number of files added, or the IllegalArgumentException that rejected it
     * @throws MetadataException if the database itself fails (the caller must stop applying)
     */
    public synchronized Object apply(long index, CatalogCommand command) {
        if (index <= appliedIndex) {
            throw new IllegalStateException("log entry " + index + " is already applied (at " + appliedIndex + ")");
        }
        Object result;
        if (command instanceof CatalogCommand.ImportCatalog ic && !isValidCatalog(ic.files())) {
            result = new IllegalArgumentException("catalog backup has malformed entries; nothing imported");
            transaction("apply", () -> {
                setAppliedIndexTx(index);
                return null;
            });
        } else {
            result = transaction("apply", () -> {
                Object r = switch (command) {
                    case CatalogCommand.InsertFile i -> insertFileTx(i.file());
                    case CatalogCommand.CommitFile c ->
                            commitFileTx(c.fileId(), c.chunkHashes(), c.shardHashes(), c.manifestMac(), c.committedEpochMs());
                    case CatalogCommand.UpsertNode u -> {
                        upsertNodeTx(u.node());
                        yield null;
                    }
                    case CatalogCommand.NodesSeen n -> {
                        nodesSeenTx(n.lastSeenEpochMs());
                        yield null;
                    }
                    case CatalogCommand.PutSetting p -> {
                        putSettingTx(p.key(), p.value());
                        yield null;
                    }
                    case CatalogCommand.ImportCatalog ic -> importCatalogTx(ic.files(), ic.importedEpochMs());
                    case CatalogCommand.CommitSnapshot cs -> isValidSnapshot(cs.snapshot()) && commitSnapshotTx(cs.snapshot());
                    case CatalogCommand.ForgetSnapshots f -> forgetSnapshotsTx(f.snapshotIds());
                };
                setAppliedIndexTx(index);
                return r;
            });
        }
        appliedIndex = index;
        return result;
    }

    private static boolean isValidCatalog(List<CatalogSnapshot.FileEntry> files) {
        try {
            validateCatalog(files);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * @return a complete copy of the database, including how far through the log it is. Moves the
     * write-ahead log into the database file, then reads the file: much cheaper than rebuilding it
     * (this runs on the Raft thread). Consistent because this method holds the store's lock, and
     * this connection is the only one.
     */
    public synchronized byte[] snapshot() {
        try {
            try (Statement st = db.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if (rs.next() && rs.getInt(1) != 0) {
                    throw new IllegalStateException("the catalog database is busy; cannot snapshot it");
                }
            }
            return Files.readAllBytes(dbFile);
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("Cannot snapshot the catalog", e);
        }
    }

    /**
     * Replaces the whole database with a snapshot from {@link #snapshot()} (e.g. from the leader).
     * The old write-ahead log is removed first: left behind, SQLite would replay its pages into
     * the new file.
     */
    public synchronized void restore(byte[] snapshot) {
        byte[] magic = "SQLite format 3\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        if (snapshot.length < magic.length
                || !java.util.Arrays.equals(java.util.Arrays.copyOf(snapshot, magic.length), magic)) {
            throw new IllegalArgumentException("not a catalog snapshot");
        }
        Path tmp = dbFile.resolveSibling(dbFile.getFileName() + ".restore-" + System.nanoTime());
        try {
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(tmp,
                    java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(snapshot);
                while (b.hasRemaining()) ch.write(b);
                ch.force(true);
            }
            db.close();
            Files.deleteIfExists(dbFile.resolveSibling(dbFile.getFileName() + "-wal"));
            Files.deleteIfExists(dbFile.resolveSibling(dbFile.getFileName() + "-shm"));
            Files.move(tmp, dbFile, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (java.nio.channels.FileChannel dir = java.nio.channels.FileChannel.open(dbFile.getParent(),
                    java.nio.file.StandardOpenOption.READ)) {
                dir.force(true);
            } catch (java.io.IOException ignored) {
                // not supported on every platform
            }
            db = connect(dbFile);
            appliedIndex = readAppliedIndex();
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("Cannot restore the catalog from a snapshot", e);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (java.io.IOException ignored) {
            }
        }
    }

    @Override
    public synchronized void close() {
        try {
            db.close();
        } catch (SQLException ignored) {
        }
    }

    /** Unchecked wrapper so callers aren't forced to handle SQL details. */
    public static final class MetadataException extends RuntimeException {
        MetadataException(String operation, SQLException cause) {
            super("Metadata " + operation + " failed: " + cause.getMessage(), cause);
        }
    }
}
