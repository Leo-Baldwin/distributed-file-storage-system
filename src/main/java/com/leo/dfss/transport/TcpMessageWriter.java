package com.leo.dfss.transport;

import com.google.gson.Gson;
import com.leo.dfss.protocol.Message;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes framed protocol messages to a TCP byte stream.
 *
 * Framing format:
 * <pre>
 *   [4 bytes] headerLength
 *   [N bytes] header JSON (UTF-8), where N = headerLength
 *   [M bytes] optional body bytes, where M = bodyLength declared in the header
 * </pre>
 *
 * This class is the symmetrical counterpart to {@link TcpMessageReader}.
 */
public class TcpMessageWriter {

    private static final Gson GSON = new Gson();

    private final DataOutputStream out;

    private javax.crypto.Mac mac;   // null until the handshake has established a session key
    private long sequence;          // number of authenticated messages sent so far

    /** From now on every message carries HMAC-SHA256(sessionKey, sequence | header | body). */
    public void enableMac(byte[] sessionKey) {
        this.mac = newMac(sessionKey);
        this.sequence = 0;
    }

    static javax.crypto.Mac newMac(byte[] key) {
        try {
            javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
            m.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return m;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is required by every Java platform", e);
        }
    }

    /** The tag for a message at position {@code sequence}: binds it to its place in the stream. */
    static byte[] tag(javax.crypto.Mac mac, long sequence, byte[] headerBytes, byte[] body) {
        mac.reset();
        mac.update(java.nio.ByteBuffer.allocate(12).putLong(sequence).putInt(headerBytes.length).array());
        mac.update(headerBytes);
        if (body != null) {
            mac.update(body);
        }
        return mac.doFinal();
    }

    /**
     * Creates a writer that sends framed messages to the given OutputStream.
     *
     * @param outputStream underlying TCP socket output stream
     */
    public TcpMessageWriter(OutputStream outputStream) {
        // Buffered so the length prefix, header and body go out together on flush()
        this.out = new DataOutputStream(new java.io.BufferedOutputStream(outputStream, 64 * 1024));
    }

    /**
     * Serialises and writes a framed message to the stream.
     *
     * @param header protocol header (will have bodyLength populated automatically)
     * @param body   optional binary payload (may be null)
     * @throws IOException if writing to the stream fails
     */
    public synchronized void send(Message header, byte[] body) throws IOException {
        if (header == null) {
            throw new IllegalArgumentException("Header cannot be null");
        }

        int bodyLength = (body != null) ? body.length : 0;
        // Refuse to send what the receiving TcpMessageReader would reject anyway
        if (bodyLength > TcpMessageReader.MAX_BODY_BYTES) {
            throw new IOException("Message body of " + bodyLength + " bytes exceeds the "
                    + TcpMessageReader.MAX_BODY_BYTES + " byte limit");
        }
        header.setBodyLength(bodyLength);

        // 1) Serialise header object to JSON bytes
        String headerString = GSON.toJson(header);
        byte[] headerBytes = headerString.getBytes(StandardCharsets.UTF_8);
        int headerLength = headerBytes.length;
        if (headerLength > TcpMessageReader.MAX_HEADER_BYTES) {
            throw new IOException("Message header of " + headerLength + " bytes exceeds the "
                    + TcpMessageReader.MAX_HEADER_BYTES + " byte limit");
        }

        // 2) Write 4-byte header length prefix
        out.writeInt(headerLength);

        // 3) Write header JSON bytes
        out.write(headerBytes);

        // 4) Write optional binary body bytes (if present)
        if (bodyLength > 0) {
            out.write(body);
        }

        // 4b) With a session key, append the authentication tag
        if (mac != null) {
            out.write(tag(mac, sequence++, headerBytes, bodyLength > 0 ? body : null));
        }

        // 5) Flush stream to ensure all framed bytes are transmitted
        out.flush();
    }
}
