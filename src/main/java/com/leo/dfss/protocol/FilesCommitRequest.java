package com.leo.dfss.protocol;

/**
 * FILES_COMMIT (client → coordinator). The body is the file's chunk hashes in order, packed with
 * {@link com.leo.dfss.common.ChunkHashes#pack}. For an erasure-coded file, each chunk contributes
 * 1 + k + m hashes: the chunk's own hash (used to verify the decoded data), then its shards' hashes.
 *
 * @param manifestMac for an encrypted file, the client's authentication tag over the file's
 *                    metadata and hash list ({@link com.leo.dfss.crypto.ChunkCipher#manifestMac});
 *                    stored opaquely and returned on download
 */
public record FilesCommitRequest(String fileId, String manifestMac) {
}
