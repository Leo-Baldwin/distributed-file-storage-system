package com.leo.dfss.client;

import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.protocol.StatusResponse;

import java.io.IOException;

/** Fetches the cluster's status from the Coordinator. */
public class StatusClient {

    private final ClientConfig config;

    public StatusClient(ClientConfig config) {
        this.config = config;
    }

    /** Runs (or with {@code dryRun}, only counts) garbage collection. */
    public com.leo.dfss.protocol.GcResponse collectGarbage(boolean dryRun) throws IOException {
        return CoordinatorClient.call(config, "GC_REQUEST", new com.leo.dfss.protocol.GcRequest(dryRun), null,
                "GC_RESPONSE", com.leo.dfss.protocol.GcResponse.class).value();
    }

    /** Which files and snapshots couldn't be read in full right now. */
    public com.leo.dfss.protocol.CheckResponse check() throws IOException {
        return CoordinatorClient.call(config, "CHECK_REQUEST", new Object(), null, "CHECK_RESPONSE",
                com.leo.dfss.protocol.CheckResponse.class).value();
    }

    public StatusResponse fetch() throws IOException {
        return CoordinatorClient.call(config, "STATUS_REQUEST", new Object(), null, "STATUS_RESPONSE",
                StatusResponse.class).value();
    }
}
