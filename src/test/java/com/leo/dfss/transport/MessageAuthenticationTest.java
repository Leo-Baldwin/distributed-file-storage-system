package com.leo.dfss.transport;

import com.leo.dfss.protocol.Message;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * After the handshake every message is encrypted and authenticated, bound to the session key and
 * its position in the stream.
 */
class MessageAuthenticationTest {

    private final byte[] key = new byte[32];

    private byte[] frames(byte[] sessionKey, String... types) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        TcpMessageWriter w = new TcpMessageWriter(buf);
        w.enableEncryption(sessionKey);
        for (String t : types) {
            w.send(new Message(t, "{}"), new byte[]{1, 2, 3});
        }
        return buf.toByteArray();
    }

    private TcpMessageReader reader(byte[] bytes, byte[] sessionKey) {
        TcpMessageReader r = new TcpMessageReader(new ByteArrayInputStream(bytes));
        r.enableEncryption(sessionKey);
        return r;
    }

    @Test
    void authenticMessages_areAccepted_inOrder() throws Exception {
        TcpMessageReader r = reader(frames(key, "A", "B"), key);
        assertEquals("A", r.read().getHeader().getType());
        assertEquals("B", r.read().getHeader().getType());
    }

    @Test
    void anyFlippedByte_isRejected() throws Exception {
        byte[] good = frames(key, "CHUNK_UPLOAD");
        for (int i = 4; i < good.length; i++) { // skip the length prefix, which would just mis-frame
            byte[] bad = good.clone();
            bad[i] ^= 1;
            int at = i;
            assertThrows(IOException.class, () -> reader(bad, key).read(), "byte " + at);
        }
    }

    @Test
    void replayedOrReorderedMessages_areRejected() throws Exception {
        byte[] one = frames(key, "A");
        byte[] twice = new byte[one.length * 2];
        System.arraycopy(one, 0, twice, 0, one.length);
        System.arraycopy(one, 0, twice, one.length, one.length);
        TcpMessageReader r = reader(twice, key);
        r.read();
        assertThrows(IOException.class, r::read, "the same message again is a replay");

        byte[] ab = frames(key, "A", "B");
        int firstLen = one.length; // "A" and "B" frames have the same length
        byte[] ba = new byte[ab.length];
        System.arraycopy(ab, firstLen, ba, 0, ab.length - firstLen);
        System.arraycopy(ab, 0, ba, ab.length - firstLen, firstLen);
        assertThrows(IOException.class, () -> reader(ba, key).read(), "B first is out of order");
    }

    @Test
    void messagesUnderAnotherSessionKey_areRejected() {
        byte[] other = Arrays.copyOf(key, 32);
        other[0] = 1;
        assertThrows(IOException.class, () -> reader(frames(other, "A"), key).read());
    }

    @Test
    void nothingAboutAMessage_isVisibleOnTheWire() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        TcpMessageWriter w = new TcpMessageWriter(buf);
        w.enableEncryption(key);
        byte[] body = "chunk hashes and file sizes".getBytes();
        w.send(new Message("FILES_GET_REQUEST", "{\"fileId\":\"secret-file-id\"}"), body);
        String wire = new String(buf.toByteArray(), java.nio.charset.StandardCharsets.ISO_8859_1);
        for (String visible : new String[]{"FILES_GET_REQUEST", "secret-file-id", "chunk hashes", "bodyLength"}) {
            assertFalse(wire.contains(visible), visible + " must not be readable on the network");
        }
        TcpMessageReader r = new TcpMessageReader(new ByteArrayInputStream(buf.toByteArray()));
        r.enableEncryption(key);
        var m = r.read();
        assertEquals("FILES_GET_REQUEST", m.getHeader().getType());
        assertArrayEquals(body, m.getBody());
    }

    @Test
    void aHugeClaimedLength_isRefusedBeforeAllocating() {
        byte[] lie = java.nio.ByteBuffer.allocate(8).putInt(Integer.MAX_VALUE).putInt(0).array();
        assertThrows(IOException.class, () -> reader(lie, key).read());
    }
}
