package com.leo.dfss.protocol;

/**
 * FILES_INIT_REQUEST (client → coordinator): start uploading a file.
 *
 * @param copies how many copies to keep of this file's chunks; 0 means the cluster default
 */
public record FilesInitRequest(String filename, long totalSizeBytes, int chunkSizeBytes, int copies) {
}
