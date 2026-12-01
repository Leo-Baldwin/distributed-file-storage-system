package com.leo.dfss.config;

import com.leo.dfss.crypto.ChunkCipher;
import com.leo.dfss.crypto.DataKeys;
import com.leo.dfss.transport.TcpMessageReader;

import java.util.List;
import java.util.Objects;

/**
 * Settings for upload/download clients.
 *
 * @param coordinatorHost Coordinator address
 * @param coordinatorPort Coordinator port
 * @param chunkSizeBytes  size files are split into on upload
 * @param keys            data keys for client-side encryption; null uploads without encryption
 *                        (and can only download files that weren't encrypted)
 * @param clusterToken    secret proving cluster membership; null only for insecure clusters
 */
public record ClientConfig(String coordinatorHost, int coordinatorPort, int chunkSizeBytes, DataKeys keys,
                           com.leo.dfss.crypto.ClusterToken clusterToken, List<HostPort> moreCoordinators) {

    public static final int DEFAULT_CHUNK_SIZE_BYTES = 4 * 1024 * 1024; // 4 MiB

    /** Largest chunk size: an encrypted chunk must still fit in one message body. */
    public static final int MAX_CHUNK_SIZE_BYTES = TcpMessageReader.MAX_BODY_BYTES - ChunkCipher.OVERHEAD;

    public ClientConfig {
        Objects.requireNonNull(coordinatorHost, "coordinatorHost");
        moreCoordinators = moreCoordinators == null ? List.of() : List.copyOf(moreCoordinators);
        if (coordinatorPort <= 0 || coordinatorPort > 65_535) {
            throw new IllegalArgumentException("coordinatorPort out of range: " + coordinatorPort);
        }
        if (chunkSizeBytes <= 0 || chunkSizeBytes > MAX_CHUNK_SIZE_BYTES) {
            throw new IllegalArgumentException("chunkSizeBytes must be between 1 and " + MAX_CHUNK_SIZE_BYTES);
        }
    }

    /** Talking to a single coordinator. */
    public ClientConfig(String coordinatorHost, int coordinatorPort, int chunkSizeBytes, DataKeys keys,
                        com.leo.dfss.crypto.ClusterToken clusterToken) {
        this(coordinatorHost, coordinatorPort, chunkSizeBytes, keys, clusterToken, List.of());
    }

    /** @return every coordinator to try, the configured one first */
    public List<HostPort> coordinators() {
        List<HostPort> all = new java.util.ArrayList<>();
        all.add(new HostPort(coordinatorHost, coordinatorPort));
        all.addAll(moreCoordinators);
        return all;
    }

    /** Returns a copy that tries these coordinators (the first is tried first). */
    public ClientConfig withCoordinators(List<HostPort> coordinators) {
        return new ClientConfig(coordinators.get(0).host(), coordinators.get(0).port(), chunkSizeBytes, keys,
                clusterToken, List.copyOf(coordinators.subList(1, coordinators.size())));
    }

    public ClientConfig(String coordinatorHost, int coordinatorPort, int chunkSizeBytes) {
        this(coordinatorHost, coordinatorPort, chunkSizeBytes, null, null);
    }

    public static ClientConfig defaults() {
        return local(CoordinatorConfig.DEFAULT_PORT);
    }

    public static ClientConfig local(int coordinatorPort) {
        return new ClientConfig("localhost", coordinatorPort, DEFAULT_CHUNK_SIZE_BYTES, null, null);
    }

    public ClientConfig withChunkSize(int bytes) {
        return new ClientConfig(coordinatorHost, coordinatorPort, bytes, keys, clusterToken, moreCoordinators);
    }

    public ClientConfig withKeys(DataKeys dataKeys) {
        return new ClientConfig(coordinatorHost, coordinatorPort, chunkSizeBytes, dataKeys, clusterToken, moreCoordinators);
    }

    public ClientConfig withClusterToken(com.leo.dfss.crypto.ClusterToken token) {
        return new ClientConfig(coordinatorHost, coordinatorPort, chunkSizeBytes, keys, token, moreCoordinators);
    }

    @Override
    public String toString() {
        return "ClientConfig[" + coordinatorHost + ":" + coordinatorPort + ", chunk " + chunkSizeBytes
                + (keys == null ? ", unencrypted]" : ", encrypted]");
    }
}
