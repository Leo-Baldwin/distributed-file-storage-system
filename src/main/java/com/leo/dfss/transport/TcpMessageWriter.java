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
 * After the handshake ({@link #enableEncryption}) each message is instead one sealed block:
 * <pre>
 *   [4 bytes] sealedLength
 *   [N bytes] AES-256-GCM( [4 bytes headerLength][header JSON][body] ), including its 16-byte tag
 * </pre>
 *
 * This class is the symmetrical counterpart to {@link TcpMessageReader}.
 */
public class TcpMessageWriter {

    private static final Gson GSON = new Gson();

    private final DataOutputStream out;

    private FrameCipher cipher; // null until the handshake has agreed this direction's key

    /** From now on every message is encrypted and authenticated with this direction's session key. */
    public void enableEncryption(byte[] sessionKey) {
        this.cipher = new FrameCipher(sessionKey);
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

        if (cipher != null) {
            // Sealed: the header (message type included) and body are both encrypted
            java.nio.ByteBuffer plain = java.nio.ByteBuffer.allocate(4 + headerLength + bodyLength);
            plain.putInt(headerLength).put(headerBytes);
            if (bodyLength > 0) plain.put(body);
            byte[] sealed = cipher.seal(plain.array());
            out.writeInt(sealed.length);
            out.write(sealed);
            out.flush();
            return;
        }

        // 2) Write 4-byte header length prefix
        out.writeInt(headerLength);

        // 3) Write header JSON bytes
        out.write(headerBytes);

        // 4) Write optional binary body bytes (if present)
        if (bodyLength > 0) {
            out.write(body);
        }

        // 5) Flush stream to ensure all framed bytes are transmitted
        out.flush();
    }
}
