package com.leo.dfss.transport;

import java.io.Closeable;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * A listening socket that has been confirmed to actually receive connections made to this
 * computer's loopback addresses.
 *
 * Why: on macOS, another program can listen on {@code 127.0.0.1:P} while we listen on all
 * addresses at the same port P. The OS allows it, and even hands out P when we ask for "any free
 * port". Connections to {@code 127.0.0.1:P} then silently reach the other program instead of us.
 * (Seen in practice: local developer tools listen this way.) So after binding, we connect to
 * ourselves on each loopback address and check that the connection arrives. With an
 * automatically chosen port we simply try another; with a fixed port we refuse to start, with a
 * message saying why.
 */
public final class VerifiedListener implements Closeable {

    /**
     * How long to wait for our own test connection. With a fixed port a false "shadowed" verdict
     * would refuse to start, so be patient; with an automatically chosen port a wrong guess just
     * means trying another, and a local connection normally arrives in well under a millisecond.
     */
    static final int PROBE_TIMEOUT_MS = 2_000;
    static final int PROBE_TIMEOUT_ANY_PORT_MS = 250;
    private static final int ATTEMPTS_FOR_ANY_PORT = 20;

    private final ServerSocket socket;
    private final int probeTimeoutMs;
    // Real clients that connected while we were checking: served first, never dropped
    private final Deque<Socket> early = new ArrayDeque<>();

    private VerifiedListener(ServerSocket socket, int probeTimeoutMs) {
        this.socket = socket;
        this.probeTimeoutMs = probeTimeoutMs;
    }

    /**
     * Listens on all addresses at {@code port} (0 = any free port).
     *
     * @throws BindException if the port is in use, or another program receives local connections to it
     */
    public static VerifiedListener open(int port) throws IOException {
        IOException failure = null;
        int attempts = port == 0 ? ATTEMPTS_FOR_ANY_PORT : 1;
        for (int i = 0; i < attempts; i++) {
            VerifiedListener listener = new VerifiedListener(new ServerSocket(port),
                    port == 0 ? PROBE_TIMEOUT_ANY_PORT_MS : PROBE_TIMEOUT_MS);
            try {
                String shadowedBy = listener.findShadowingListener();
                if (shadowedBy == null) {
                    return listener;
                }
                failure = new BindException("Port " + listener.socket.getLocalPort() + " is also being listened on by"
                        + " another program at " + shadowedBy + ", so local connections would reach it instead of"
                        + " this server. Choose a different port.");
            } catch (IOException e) {
                failure = e;
            }
            listener.close();
        }
        throw failure;
    }

    /** @return the next connection (blocking) */
    public Socket accept() throws IOException {
        Socket s = early.poll();
        return s != null ? s : socket.accept();
    }

    /** @return the underlying socket (for its port, and closing it to stop the server) */
    public ServerSocket socket() {
        return socket;
    }

    @Override
    public void close() throws IOException {
        for (Socket s : early) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        early.clear();
        socket.close();
    }

    /** @return the loopback address and port where someone else receives our connections, or null */
    private String findShadowingListener() throws IOException {
        int port = socket.getLocalPort();
        for (InetAddress loopback : loopbacks()) {
            Socket probe = new Socket();
            try {
                probe.connect(new InetSocketAddress(loopback, port), PROBE_TIMEOUT_MS);
            } catch (IOException e) {
                probe.close();
                continue; // that address family isn't available here (e.g. no IPv6)
            }
            try (probe) {
                if (!receivedOwnProbe(probe)) {
                    return loopback.getHostAddress() + ":" + port;
                }
            }
        }
        return null;
    }

    private boolean receivedOwnProbe(Socket probe) throws IOException {
        long deadline = System.currentTimeMillis() + probeTimeoutMs;
        try {
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    return false;
                }
                socket.setSoTimeout((int) left);
                Socket s;
                try {
                    s = socket.accept();
                } catch (SocketTimeoutException e) {
                    return false;
                }
                if (s.getPort() == probe.getLocalPort() && s.getInetAddress().isLoopbackAddress()) {
                    s.close();
                    return true;
                }
                early.add(s);
            }
        } finally {
            socket.setSoTimeout(0);
        }
    }

    private static List<InetAddress> loopbacks() {
        List<InetAddress> list = new ArrayList<>();
        for (String a : new String[]{"127.0.0.1", "::1"}) {
            try {
                list.add(InetAddress.getByName(a));
            } catch (IOException ignored) {
            }
        }
        return list;
    }
}
