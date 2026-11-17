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

    public StatusResponse fetch() throws IOException {
        try (CoordinatorClient coordinator = CoordinatorClient.connect(config)) {
            return coordinator.request("STATUS_REQUEST", new Object(), null, "STATUS_RESPONSE", StatusResponse.class);
        }
    }
}
