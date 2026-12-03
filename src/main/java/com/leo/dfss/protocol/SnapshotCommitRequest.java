package com.leo.dfss.protocol;

/** Records a backup snapshot; the body holds its manifest chunk hashes then its data chunk hashes. */
public record SnapshotCommitRequest(String snapshotId, long createdEpochMs, String label, String manifestMac, int copies, int manifestChunks,
                                    String forgetVerifier) {
}
