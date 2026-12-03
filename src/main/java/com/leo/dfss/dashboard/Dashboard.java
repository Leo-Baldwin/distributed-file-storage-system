package com.leo.dfss.dashboard;

import com.google.gson.Gson;
import com.leo.dfss.config.ClientConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

/**
 * A read-only web page showing the cluster: coordinators and the leader, storage nodes, copy
 * health, repairs, space and snapshots, refreshed every couple of seconds.
 *
 * It runs on the machine you look from, not on a coordinator: it talks to the cluster over the
 * usual encrypted, token-authenticated connections, so no coordinator opens anything new to the
 * network, and when the leader dies the page follows the new one instead of dying with it.
 *
 * The page is served on the loopback address only, so only this machine can open it. Requests
 * must name that address in their Host header too: otherwise a web page elsewhere could point a
 * name it controls at 127.0.0.1 ("DNS rebinding") and read the dashboard through the browser.
 * And each run makes a random key, part of the address it prints: opening that address once
 * sets a cookie, and every request needs it, so other users and programs on this machine can't
 * read the dashboard either.
 */
public final class Dashboard implements AutoCloseable {

    private static final Gson GSON = new Gson();
    private static final Map<String, String[]> FILES = Map.of(
            "/", new String[]{"index.html", "text/html; charset=utf-8"},
            "/app.js", new String[]{"app.js", "text/javascript; charset=utf-8"},
            "/style.css", new String[]{"style.css", "text/css; charset=utf-8"});

    private final HttpServer server;
    private final java.util.concurrent.ExecutorService executor;
    private final ClusterWatcher watcher;
    private final int port;
    private final String key = java.util.HexFormat.of().formatHex(randomBytes(16));

    private Dashboard(HttpServer server, java.util.concurrent.ExecutorService executor, ClusterWatcher watcher) {
        this.server = server;
        this.executor = executor;
        this.watcher = watcher;
        this.port = server.getAddress().getPort();
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new java.security.SecureRandom().nextBytes(b);
        return b;
    }

    /**
     * Starts watching the cluster and serving the page.
     *
     * @param port      the local port (0 picks a free one)
     * @param refreshMs how often to take a reading
     */
    public static Dashboard start(ClientConfig config, int port, long refreshMs) throws IOException {
        if (config.clusterToken() == null) {
            throw new IllegalArgumentException("The dashboard needs the cluster token (--cluster-token-file)");
        }
        // Loopback only: binding to a specific address also means nothing else can share the port
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16);
        ClusterWatcher watcher = new ClusterWatcher(config, refreshMs);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "dashboard-http");
            t.setDaemon(true);
            return t;
        });
        Dashboard d = new Dashboard(server, executor, watcher);
        server.createContext("/", d::handle);
        server.setExecutor(executor);
        watcher.start();
        server.start();
        return d;
    }

    /** @return the port the page is served on */
    public int port() {
        return port;
    }

    /** @return the address the page is listening on (always a loopback address) */
    public InetSocketAddress listeningOn() {
        return server.getAddress();
    }

    /** @return the address to open in a browser (it carries this run's key) */
    public String url() {
        return "http://127.0.0.1:" + port + "/?key=" + key;
    }

    /** @return the Cookie header value that requests need (for scripts; browsers get it from {@link #url}) */
    public String cookie() {
        return cookieName() + "=" + key;
    }

    // Cookies are per host, not per port: name it by port so two dashboards don't clash
    private String cookieName() {
        return "dfs_dashboard_" + port;
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            Set<String> allowedHosts = Set.of("127.0.0.1:" + port, "localhost:" + port, "[::1]:" + port);
            String host = ex.getRequestHeaders().getFirst("Host");
            if (host == null || !allowedHosts.contains(host.toLowerCase(java.util.Locale.ROOT))) {
                send(ex, 403, "text/plain; charset=utf-8", "Open the dashboard as " + url() + "\n");
                return;
            }
            if (!"GET".equals(ex.getRequestMethod()) && !"HEAD".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Allow", "GET, HEAD");
                send(ex, 405, "text/plain; charset=utf-8", "The dashboard is read-only\n");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if (!hasKeyCookie(ex)) {
                if (sameKey(queryKey(ex.getRequestURI().getRawQuery()))) {
                    // The address 'dfs dashboard' printed: remember the key, and drop it from the address bar
                    ex.getResponseHeaders().set("Set-Cookie", cookie() + "; Path=/; HttpOnly; SameSite=Strict");
                    ex.getResponseHeaders().set("Location", path);
                    send(ex, 303, "text/plain; charset=utf-8", "");
                } else {
                    send(ex, 401, "text/plain; charset=utf-8",
                            "Open the full address 'dfs dashboard' printed (it includes this run's key)\n");
                }
                return;
            }
            if ("/api/state".equals(path)) {
                send(ex, 200, "application/json; charset=utf-8", GSON.toJson(watcher.latest()));
                return;
            }
            String[] file = FILES.get(path);
            if (file == null) {
                send(ex, 404, "text/plain; charset=utf-8", "Not found\n");
                return;
            }
            try (InputStream in = Dashboard.class.getResourceAsStream("/dashboard/" + file[0])) {
                if (in == null) throw new IOException("missing resource " + file[0]);
                send(ex, 200, file[1], in.readAllBytes());
            }
        }
    }

    private boolean hasKeyCookie(HttpExchange ex) {
        for (String header : ex.getRequestHeaders().getOrDefault("Cookie", java.util.List.of())) {
            for (String part : header.split(";")) {
                String[] kv = part.strip().split("=", 2);
                if (kv.length == 2 && kv[0].equals(cookieName()) && sameKey(kv[1])) return true;
            }
        }
        return false;
    }

    private static String queryKey(String query) {
        if (query == null) return null;
        for (String part : query.split("&")) {
            if (part.startsWith("key=")) return part.substring(4);
        }
        return null;
    }

    private boolean sameKey(String candidate) {
        return candidate != null && java.security.MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.US_ASCII), key.getBytes(StandardCharsets.US_ASCII));
    }

    private static void send(HttpExchange ex, int code, String type, String text) throws IOException {
        send(ex, code, type, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        var h = ex.getResponseHeaders();
        h.set("Content-Type", type);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        // Only this page's own files; never shown inside another site's frame
        h.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
        boolean head = "HEAD".equals(ex.getRequestMethod());
        ex.sendResponseHeaders(code, head || body.length == 0 ? -1 : body.length);
        if (!head) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow(); // stop() doesn't stop the executor it was given
        watcher.close();
    }
}
