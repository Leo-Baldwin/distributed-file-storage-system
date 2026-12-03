package com.leo.dfss.protocol;

/**
 * Forget these snapshots (their data is freed later, by garbage collection). {@code proofs[i]}
 * proves the sender holds the data key that made snapshot {@code i} (see ChunkCipher.forgetProof).
 */
public record SnapshotsForgetRequest(java.util.List<String> snapshotIds, java.util.List<String> proofs) {
}
