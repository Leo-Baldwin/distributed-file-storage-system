package com.leo.dfss.protocol;

/**
 * FILES_INIT_REQUEST (client → coordinator): start uploading a file.
 *
 * @param copies       how many full copies to keep (0 = cluster default); ignored if erasure coded
 * @param dataShards   erasure coding: data shards per chunk (k); 0 = use full copies instead
 * @param parityShards erasure coding: parity shards per chunk (m)
 * @param encrypted    the client encrypts chunks and the name before upload (sizes are plaintext sizes)
 */
public record FilesInitRequest(String filename, long totalSizeBytes, int chunkSizeBytes, int copies,
                               int dataShards, int parityShards, boolean encrypted) {
}
