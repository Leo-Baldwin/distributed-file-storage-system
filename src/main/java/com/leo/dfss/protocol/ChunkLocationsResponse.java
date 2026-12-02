package com.leo.dfss.protocol;

/** Nodes referenced by the body, a ChunkPlacements list (CHUNK_LOCATIONS_REQUEST's body holds the hashes). */
public record ChunkLocationsResponse(java.util.List<NodeEndpoint> nodes) {
}
