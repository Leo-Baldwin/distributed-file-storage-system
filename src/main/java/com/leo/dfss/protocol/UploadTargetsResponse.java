package com.leo.dfss.protocol;

/** Nodes to upload new chunks to (one per failure domain), and the copy count that applies. */
public record UploadTargetsResponse(java.util.List<NodeEndpoint> targets, int copies) {
}
