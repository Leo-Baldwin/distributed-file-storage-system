package com.leo.dfss.client;

import com.google.gson.Gson;

/**
 * Which machine and folder a snapshot is of. Encrypted with the data key before it is stored, so
 * the cluster can't see what is backed up.
 */
public record SnapshotLabel(String host, String path) {

    private static final Gson GSON = new Gson();

    public static SnapshotLabel of(String host, String path) {
        return new SnapshotLabel(host, path);
    }

    public String toJson() {
        return GSON.toJson(this);
    }

    /** @return the label, or null if the text isn't one */
    public static SnapshotLabel fromJson(String json) {
        try {
            SnapshotLabel l = GSON.fromJson(json, SnapshotLabel.class);
            return l == null || l.host() == null || l.path() == null ? null : l;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
