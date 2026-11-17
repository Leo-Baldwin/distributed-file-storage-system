package com.leo.dfss.common;

import com.google.gson.Gson;
import com.leo.dfss.crypto.ClusterToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/**
 * Where one backup of the Coordinator's catalog lives: its generation number and the hashes of
 * the chunks holding it, with an HMAC under the cluster token so only a cluster member could have
 * made it. Both the Coordinator and the nodes verify pointers before trusting them.
 */
public record CatalogPointer(long generation, long createdEpochMs, boolean encrypted, List<String> chunkHashes,
                             String mac) {

    private static final Gson GSON = new Gson();
    /** A backup is never split into more chunks than this (4 GiB at 4 MiB per chunk). */
    public static final int MAX_CHUNKS = 1024;

    /** Creates a signed pointer. Without a token (insecure clusters) the tag is a plain checksum. */
    public static CatalogPointer sign(ClusterToken token, long generation, long createdEpochMs, boolean encrypted,
                                      List<String> chunkHashes) {
        CatalogPointer unsigned = new CatalogPointer(generation, createdEpochMs, encrypted, List.copyOf(chunkHashes), null);
        return new CatalogPointer(generation, createdEpochMs, encrypted, unsigned.chunkHashes(), unsigned.tag(token));
    }

    /** @return true if the pointer is well-formed and its tag is valid under {@code token} */
    public boolean isValid(ClusterToken token) {
        if (generation < 1 || chunkHashes == null || chunkHashes.isEmpty() || chunkHashes.size() > MAX_CHUNKS
                || !chunkHashes.stream().allMatch(ChunkHashes::isValid) || mac == null) {
            return false;
        }
        return MessageDigest.isEqual(tag(token).getBytes(StandardCharsets.US_ASCII),
                mac.getBytes(StandardCharsets.US_ASCII));
    }

    private String tag(ClusterToken token) {
        byte[] message = ("dfs-catalog-pointer-v1|" + generation + "|" + createdEpochMs + "|" + encrypted + "|"
                + String.join(",", chunkHashes)).getBytes(StandardCharsets.UTF_8);
        return token == null ? ChunkHashes.sha256Hex(message) : HexFormat.of().formatHex(token.mac(message));
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    /** @return the parsed pointer, or null if the JSON is malformed */
    public static CatalogPointer fromJson(String json) {
        try {
            return json == null ? null : GSON.fromJson(json, CatalogPointer.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
