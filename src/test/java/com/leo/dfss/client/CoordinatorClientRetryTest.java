package com.leo.dfss.client;

import com.leo.dfss.config.ClientConfig;
import com.leo.dfss.crypto.ClusterToken;
import com.leo.dfss.protocol.Message;
import com.leo.dfss.transport.Handshake;
import com.leo.dfss.transport.ReceivedMessage;
import com.leo.dfss.transport.TcpMessageReader;
import com.leo.dfss.transport.TcpMessageWriter;
import com.leo.dfss.transport.VerifiedListener;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** How {@link CoordinatorClient#call} copes with a coordinator that dies mid-request. */
class CoordinatorClientRetryTest {

    record Ack(String status) {
    }

    /** A fake coordinator: answers LEADER_CHECK, then handles one request per connection. */
    private static Thread fakeCoordinator(VerifiedListener listener, ClusterToken token, AtomicInteger requests,
                                          java.util.function.IntFunction<Message> replyForAttempt) {
        Thread t = new Thread(() -> {
            while (true) {
                try (Socket s = listener.accept()) {
                    TcpMessageReader reader = new TcpMessageReader(s.getInputStream());
                    TcpMessageWriter writer = new TcpMessageWriter(s.getOutputStream());
                    if (!Handshake.server(s, reader, writer, token, "fake")) continue;
                    reader.read(); // LEADER_CHECK
                    writer.send(new Message("LEADER_OK", ""), null);
                    ReceivedMessage req = reader.read();
                    if (req == null) continue;
                    Message reply = replyForAttempt.apply(requests.incrementAndGet());
                    if (reply != null) writer.send(reply, null); // null: die without replying
                } catch (IOException e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Test
    void aRequestWhoseConnectionDropsBeforeTheReply_isRetried() throws Exception {
        ClusterToken token = ClusterToken.generate();
        AtomicInteger requests = new AtomicInteger();
        try (VerifiedListener listener = VerifiedListener.open(0)) {
            fakeCoordinator(listener, token, requests,
                    n -> n == 1 ? null : new Message("FILES_COMMIT_ACK", "{\"status\":\"OK\"}"));
            ClientConfig config = ClientConfig.local(listener.socket().getLocalPort()).withClusterToken(token);
            Ack ack = CoordinatorClient.call(config, "FILES_COMMIT", new Object(), null, "FILES_COMMIT_ACK", Ack.class).value();
            assertEquals("OK", ack.status());
            assertEquals(2, requests.get(), "sent again after the first attempt got no reply");
        }
    }

    @Test
    void anErrorAnswer_isFinal_notRetried() throws Exception {
        ClusterToken token = ClusterToken.generate();
        AtomicInteger requests = new AtomicInteger();
        try (VerifiedListener listener = VerifiedListener.open(0)) {
            fakeCoordinator(listener, token, requests, n -> new Message("ERROR", "Unknown fileId: x"));
            ClientConfig config = ClientConfig.local(listener.socket().getLocalPort()).withClusterToken(token);
            IOException e = assertThrows(IOException.class, () ->
                    CoordinatorClient.call(config, "FILES_GET_REQUEST", new Object(), null, "FILES_GET_RESPONSE", Ack.class));
            assertTrue(e.getMessage().contains("Unknown fileId"));
            assertEquals(1, requests.get());
        }
    }
}
