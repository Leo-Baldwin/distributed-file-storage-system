package com.leo.dfss.coordinator;

/**
 * A file known to the Coordinator.
 *
 * Lifecycle: UPLOADING (created by FILES_INIT_REQUEST) → COMPLETE (after a successful FILES_COMMIT).
 * Only COMPLETE files can be downloaded. The ordered chunk hashes are stored separately and only
 * exist once the file is committed.
 *
 * @param copies       how many full copies of each chunk the cluster keeps (unused if erasure coded)
 * @param dataShards   erasure coding: data shards per chunk (k); 0 = stored as full copies
 * @param parityShards erasure coding: parity shards per chunk (m)
 * @param encrypted    chunks and name were encrypted by the client; sizes are plaintext sizes and
 *                     each stored chunk is {@link com.leo.dfss.crypto.ChunkCipher#OVERHEAD} bytes larger
 */
public record FileMetadata(String fileId,
                           String fileName,
                           long totalSizeBytes,
                           int chunkSizeBytes,
                           Status status,
                           long createdEpochMs,
                           int copies,
                           int dataShards,
                           int parityShards,
                           boolean encrypted) {

    /** An unencrypted file stored with full copies. */
    public FileMetadata(String fileId, String fileName, long totalSizeBytes, int chunkSizeBytes, Status status,
                        long createdEpochMs, int copies) {
        this(fileId, fileName, totalSizeBytes, chunkSizeBytes, status, createdEpochMs, copies, 0, 0, false);
    }

    public boolean isErasureCoded() {
        return dataShards > 0;
    }

    /** @return shards per chunk (k + m), or 0 for a file stored with full copies */
    public int totalShards() {
        return dataShards + parityShards;
    }

    /** @return the length of chunk {@code index} (the last one may be short) */
    public int chunkLength(long index) {
        return (int) Math.min(chunkSizeBytes, totalSizeBytes - index * chunkSizeBytes);
    }

    public enum Status {
        UPLOADING,
        COMPLETE
    }

    /** @return number of chunks this file is split into (the last may be partial; 0 for an empty file) */
    public long totalChunks() {
        return totalChunks(totalSizeBytes, chunkSizeBytes);
    }

    /** Ceiling division: a 10-byte file in 4-byte chunks has 3 chunks (4, 4, 2). */
    public static long totalChunks(long totalSizeBytes, int chunkSizeBytes) {
        if (chunkSizeBytes <= 0) {
            throw new IllegalArgumentException("chunkSizeBytes must be positive");
        }
        if (totalSizeBytes < 0) {
            throw new IllegalArgumentException("totalSizeBytes must not be negative");
        }
        // Written without "size + chunk - 1" so it can't overflow for sizes near Long.MAX_VALUE
        return totalSizeBytes / chunkSizeBytes + (totalSizeBytes % chunkSizeBytes == 0 ? 0 : 1);
    }
}
