package com.leo.dfss.protocol;

/** Asks for one snapshot and where its manifest chunks are. */
public record SnapshotGetRequest(String snapshotId) {
}
