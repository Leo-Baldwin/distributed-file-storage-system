package com.leo.dfss.meta;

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
 * Thread-safety: one JDBC connection, every method synchronised.
 */
public final class MetadataStore implements AutoCloseable {

    /** A node as last seen, used to restore the registry after a Coordinator restart. */
    public record StoredNode(String nodeId, String host, int port, String failureDomain,
                             long capacityBytes, long freeBytes, long lastSeenEpochMs) {
    }

    private final Connection db;

    private MetadataStore(Connection db) {
        this.db = db;
    }

    /** Opens (creating if needed) the metadata database at {@code dbFile}. */
    public static MetadataStore open(Path dbFile) {
        try {
            Path parent = dbFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Connection db = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement st = db.createStatement()) {
                createSchema(st);
            } catch (SQLException | RuntimeException e) {
                db.close(); // don't leak the connection if setup fails
                throw e;
            }
            return new MetadataStore(db);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot open metadata database " + dbFile, e);
        }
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
        } catch (SQLException e) {
            throw new MetadataException("upsertNode", e);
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
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new MetadataException("insertFile", e);
        }
    }

    public synchronized Optional<FileMetadata> getFile(String fileId) {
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
        } catch (SQLException e) {
            throw new MetadataException("getFile", e);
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
        try {
            db.setAutoCommit(false);
            try {
                try (PreparedStatement ps = db.prepareStatement(
                        "UPDATE files SET status = 'COMPLETE', committed_ms = ?, manifest_mac = ? "
                                + "WHERE file_id = ? AND status = 'UPLOADING'")) {
                    ps.setLong(1, committedEpochMs);
                    ps.setString(2, manifestMac);
                    ps.setString(3, fileId);
                    if (ps.executeUpdate() != 1) {
                        db.rollback();
                        return false;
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
                            for (int s = 0; s < shards.size(); s++) {
                                ps.setString(1, fileId);
                                ps.setInt(2, c);
                                ps.setInt(3, s);
                                ps.setString(4, shards.get(s));
                                ps.addBatch();
                            }
                        }
                        ps.executeBatch();
                    }
                }
                db.commit();
                return true;
            } catch (SQLException e) {
                db.rollback();
                throw e;
            } finally {
                db.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new MetadataException("commitFile", e);
        }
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
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new MetadataException("putSetting", e);
        }
    }

    // ---------------------------------------------------------------- catalog backup

    /** @return every committed file, with its chunk and shard lists */
    public synchronized List<CatalogSnapshot.FileEntry> exportCatalog() {
        List<CatalogSnapshot.FileEntry> files = new ArrayList<>();
        try (Statement st = db.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT file_id, name, size_bytes, chunk_size, copies, data_shards, parity_shards, encrypted,
                            manifest_mac, created_ms
                     FROM files WHERE status = 'COMPLETE' ORDER BY file_id""")) {
            while (rs.next()) {
                String id = rs.getString(1);
                files.add(new CatalogSnapshot.FileEntry(id, rs.getString(2), rs.getLong(3), rs.getInt(4), rs.getInt(5),
                        rs.getInt(6), rs.getInt(7), rs.getInt(8) != 0, rs.getString(9), rs.getLong(10),
                        null, null));
            }
        } catch (SQLException e) {
            throw new MetadataException("exportCatalog", e);
        }
        List<CatalogSnapshot.FileEntry> complete = new ArrayList<>(files.size());
        for (CatalogSnapshot.FileEntry f : files) {
            complete.add(new CatalogSnapshot.FileEntry(f.fileId(), f.name(), f.sizeBytes(), f.chunkSizeBytes(), f.copies(),
                    f.dataShards(), f.parityShards(), f.encrypted(), f.manifestMac(), f.createdEpochMs(),
                    getFileChunks(f.fileId()), f.dataShards() > 0 ? getFileShards(f.fileId()) : List.of()));
        }
        return complete;
    }

    /**
     * Restores files from a catalog snapshot, as COMPLETE. Files already present are left alone.
     *
     * @return number of files imported
     */
    public synchronized int importCatalog(List<CatalogSnapshot.FileEntry> files, long importedEpochMs) {
        int imported = 0;
        try {
            db.setAutoCommit(false);
            try {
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
                            for (int s = 0; s < f.shardHashes().get(c).size(); s++) {
                                ps.setString(1, f.fileId());
                                ps.setInt(2, c);
                                ps.setInt(3, s);
                                ps.setString(4, f.shardHashes().get(c).get(s));
                                ps.addBatch();
                            }
                        }
                        ps.executeBatch();
                    }
                    imported++;
                }
                db.commit();
                return imported;
            } catch (SQLException e) {
                db.rollback();
                throw e;
            } finally {
                db.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new MetadataException("importCatalog", e);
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
