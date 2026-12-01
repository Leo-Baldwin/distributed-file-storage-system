package com.leo.dfss.config;

import java.util.ArrayList;
import java.util.List;

/** A network address written as {@code host:port}, as used for coordinators. */
public record HostPort(String host, int port) {

    public HostPort {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("missing host");
        if (port <= 0 || port > 65_535) throw new IllegalArgumentException("port out of range: " + port);
    }

    /** @throws IllegalArgumentException unless {@code value} is {@code host:port} */
    public static HostPort parse(String value) {
        String v = value == null ? "" : value.trim();
        int colon = v.lastIndexOf(':');
        if (colon <= 0 || colon == v.length() - 1) {
            throw new IllegalArgumentException("expected HOST:PORT but was '" + value + "'");
        }
        try {
            return new HostPort(v.substring(0, colon), Integer.parseInt(v.substring(colon + 1)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid port in '" + value + "'");
        }
    }

    /** Parses a comma-separated list, e.g. {@code a:9000,b:9000}. */
    public static List<HostPort> parseList(String value) {
        List<HostPort> list = new ArrayList<>();
        for (String part : (value == null ? "" : value).split(",")) {
            if (!part.isBlank()) list.add(parse(part));
        }
        if (list.isEmpty()) throw new IllegalArgumentException("expected at least one HOST:PORT");
        return List.copyOf(list);
    }

    @Override
    public String toString() {
        return host + ":" + port;
    }
}
