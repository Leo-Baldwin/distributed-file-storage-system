package com.leo.dfss.transport;

import com.leo.dfss.config.NodeConfig;
import com.leo.dfss.node.NodeServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Another program listening on 127.0.0.1 at the same port as one of our servers. On macOS the OS
 * allows the overlap (and hands such ports out as "free"), and local connections then reach the
 * other program, which never greets us: this caused a long-standing intermittent test hang.
 */
class LocalConnectionSafetyTest {

    @TempDir
    Path dir;

    /** Plays the other program: listens on 127.0.0.1 only, accepts, never speaks. */
    private static ServerSocket otherProgram(int port) throws IOException {
        return new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
    }

    /** True if a connection to 127.0.0.1:port arrives at this listener. */
    private static boolean receivesLocalConnections(VerifiedListener listener) throws IOException {
        int port = listener.socket().getLocalPort();
        try (Socket client = new Socket("127.0.0.1", port)) {
            listener.socket().setSoTimeout(2_000);
            try (Socket accepted = listener.accept()) {
                return accepted.getPort() == client.getLocalPort();
            } catch (java.net.SocketTimeoutException e) {
                return false;
            }
        }
    }

    @Test
    void aFixedPortThatAnotherProgramListensOnLocally_isRefused() throws Exception {
        try (ServerSocket other = otherProgram(0)) {
            BindException e = assertThrows(BindException.class, () -> VerifiedListener.open(other.getLocalPort()));
            System.out.println("refused as expected: " + e.getMessage());
        }
    }

    @Test
    void anyFreePort_isOneWeReallyReceiveLocalConnectionsOn() throws Exception {
        for (int i = 0; i < 20; i++) {
            // Ports are often handed out in sequence: trap the next one, as other programs might
            int next;
            try (ServerSocket peek = new ServerSocket(0)) {
                next = peek.getLocalPort() + 1;
            }
            ServerSocket trap;
            try {
                trap = otherProgram(next);
            } catch (BindException taken) {
                continue;
            }
            try (trap; VerifiedListener listener = VerifiedListener.open(0)) {
                assertNotEquals(trap.getLocalPort(), listener.socket().getLocalPort(), "landed on the trapped port");
                assertTrue(receivesLocalConnections(listener));
            }
        }
    }

    @Test
    void aNodeConfiguredOnSuchAPort_refusesToStart_ratherThanRunUnreachable() throws Exception {
        try (ServerSocket other = otherProgram(0)) {
            NodeServer node = new NodeServer(NodeConfig.local(other.getLocalPort(), dir.resolve("node"), 1));
            Thread t = new Thread(node::start, "node-on-trapped-port");
            t.setDaemon(true);
            t.start();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> node.awaitReady(10, TimeUnit.SECONDS));
            assertInstanceOf(BindException.class, e.getCause());
            node.shutdown();
        }
    }

    @Test
    void aClientConnectingToSomethingThatNeverGreetsIt_failsQuicklyAndSaysWhy() throws Exception {
        try (ServerSocket silent = otherProgram(0); Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", silent.getLocalPort()));
            TcpMessageReader reader = new TcpMessageReader(socket.getInputStream());
            TcpMessageWriter writer = new TcpMessageWriter(socket.getOutputStream());
            IOException e = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(IOException.class,
                    () -> Handshake.client(socket, reader, writer, null, 300)));
            assertTrue(e.getMessage().contains("another program"), e.getMessage());
        }
    }
}
