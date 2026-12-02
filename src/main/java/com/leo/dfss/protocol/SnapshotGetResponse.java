package com.leo.dfss.protocol;

/** One snapshot; the body is a ChunkPlacements list for its manifest chunks, in order. */
public record SnapshotGetResponse(SnapshotInfo snapshot, java.util.List<NodeEndpoint> nodes) {
}
