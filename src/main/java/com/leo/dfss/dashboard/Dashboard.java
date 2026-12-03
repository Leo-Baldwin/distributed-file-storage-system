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
 */
public final class Dashboard implements AutoCloseable {

    private static final Gson GSON = new Gson();
    private static final Map<String, String[]> FILES = Map.of(
            "/", new String[]{"index.html", "text/html; charset=utf-8"},
            "/app.js", new String[]{"app.js", "text/javascript; charset=utf-8"},
            "/style.css", new String[]{"style.css", "text/css; charset=utf-8"});

    private final HttpServer server;
    private final ClusterWatcher watcher;
    private final int port;

    private Dashboard(HttpServer server, ClusterWatcher watcher) {
        this.server = server;
        this.watcher = watcher;
        this.port = server.getAddress().getPort();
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
        Dashboard d = new Dashboard(server, watcher);
        server.createContext("/", d::handle);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "dashboard-http");
            t.setDaemon(true);
            return t;
        }));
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

    /** @return the address to open in a browser */
    public String url() {
        return "http://127.0.0.1:" + port + "/";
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
        ex.sendResponseHeaders(code, head ? -1 : body.length);
        if (!head) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }
    }

    /** For tests: takes a reading now instead of waiting for the next one. */
    void refreshNow() {
        watcher.refresh();
    }

    @Override
    public void close() {
        watcher.close();
        server.stop(0);
    }
}
