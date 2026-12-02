package com.leo.dfss.transport;

import com.google.gson.Gson;
import com.leo.dfss.protocol.Message;

import java.io.*;
import java.nio.charset.StandardCharsets;

/**
 * Reads framed protocol messages from a TCP byte stream.
 *
 * Framing format:
 * <pre>
 *   [4 bytes] headerLength
 *   [N bytes] header JSON (UTF-8), where N = headerLength
 *   [M bytes] optional body bytes, where M = bodyLength declared in the header
 * </pre>
 *
 * The returned {@link ReceivedMessage} contains:
 * - a deserialised {@link Message} header
 * - an optional binary body (byte[]), or {@code null} if no body was sent
 */
public class TcpMessageReader {

    private static final Gson GSON = new Gson();

    /** Largest JSON header accepted. Headers carry small control payloads only. */
    public static final int MAX_HEADER_BYTES = 64 * 1024;

    /** Largest binary body accepted. Must be at least as large as the biggest chunk size in use. */
    public static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

    private final DataInputStream in;

    /**
     * Creates a reader that consumes framed messages from the given InputStream.
     *
     * @param inputStream underlying TCP socket input stream
     */
    public TcpMessageReader(InputStream inputStream) {
        this.in = new DataInputStream(new BufferedInputStream(inputStream, 64 * 1024));
    }

    private FrameCipher cipher; // null until the handshake has agreed this direction's key
    private byte[] sessionBinding; // a hash of the handshake transcript: unique to this connection

    /**
     * @return a value unique to this authenticated connection (a hash of everything both ends
     * agreed in the handshake), for binding further proofs to it; null before the handshake
     */
    public byte[] sessionBinding() {
        return sessionBinding == null ? null : sessionBinding.clone();
    }

    void setSessionBinding(byte[] binding) {
        this.sessionBinding = binding;
    }

    /**
     * From now on every message must be one sealed block, encrypted and authenticated with this
     * direction's session key, in sequence (see {@link TcpMessageWriter}).
     */
    public void enableEncryption(byte[] sessionKey) {
        this.cipher = new FrameCipher(sessionKey);
    }

    /** Reads one sealed message: opens (decrypts and authenticates) it, then parses what's inside. */
    private ReceivedMessage readSealed(int maxHeaderBytes, int maxBodyBytes) throws IOException {
        int sealedLength = in.readInt();
        // Bounded before allocating: nobody can make us allocate more than the largest valid message
        long max = 4L + maxHeaderBytes + maxBodyBytes + FrameCipher.TAG_BYTES;
        if (sealedLength < 4 + FrameCipher.TAG_BYTES || sealedLength > max) {
            throw new IOException("Invalid sealed message length: " + sealedLength);
        }
        byte[] sealed = new byte[sealedLength];
        in.readFully(sealed);
        java.nio.ByteBuffer plain = java.nio.ByteBuffer.wrap(cipher.open(sealed)); // authenticated from here on
        int headerLength = plain.getInt();
        if (headerLength <= 0 || headerLength > maxHeaderBytes || headerLength > plain.remaining()) {
            throw new IOException("Invalid header length: " + headerLength);
        }
        byte[] headerBytes = new byte[headerLength];
        plain.get(headerBytes);
        Message header;
        try {
            header = GSON.fromJson(new String(headerBytes, StandardCharsets.UTF_8), Message.class);
        } catch (com.google.gson.JsonParseException e) {
            throw new IOException("Invalid header JSON", e);
        }
        if (header == null || header.getBodyLength() != plain.remaining() || header.getBodyLength() > maxBodyBytes) {
            throw new IOException("Invalid body length");
        }
        byte[] body = null;
        if (plain.remaining() > 0) {
            body = new byte[plain.remaining()];
            plain.get(body);
        }
        return new ReceivedMessage(header, body);
    }

    public ReceivedMessage read() throws IOException {
        return read(MAX_HEADER_BYTES, MAX_BODY_BYTES);
    }

    /**
     * Reads one message, accepting at most the given sizes. Used with small limits before a peer
     * has authenticated, so an unauthenticated peer can't make the server allocate large buffers.
     */
    public ReceivedMessage read(int maxHeaderBytes, int maxBodyBytes) throws IOException {
        try {
            if (cipher != null) {
                return readSealed(maxHeaderBytes, maxBodyBytes);
            }
            // 1) Read the 4-byte header length (EOFException indicates end-of-stream)
            int headerLength = in.readInt(); // throws EOFException if stream is closed.

            // Reject before allocating, so a peer can't make us allocate an arbitrary amount of memory
            if (headerLength <= 0 || headerLength > maxHeaderBytes) {
                throw new IOException("Invalid header length: " + headerLength);
            }

            // 2) Read exactly headerLength bytes of JSON header
            byte[] headerBytes = new byte[headerLength];
            in.readFully(headerBytes); // blocks until full header is read

            String headerString = new String(headerBytes, StandardCharsets.UTF_8);

            // 2b) Parse header JSON into a Message object
            Message header;
            try {
                header = GSON.fromJson(headerString, Message.class);
            } catch (com.google.gson.JsonParseException e) {
                throw new IOException("Invalid header JSON", e);
            }
            if (header == null) {
                throw new IOException("Invalid header JSON (parsed null)");
            }
            int bodyLength = header.getBodyLength();
            if (bodyLength < 0 || bodyLength > maxBodyBytes) {
                throw new IOException("Invalid body length: " + bodyLength);
            }

            // 3) If a body is declared, read exactly bodyLength bytes
            byte[] body = null;
            if (bodyLength > 0) {
                body = new byte[bodyLength];
                in.readFully(body);
            }

            return new ReceivedMessage(header, body);

        } catch (EOFException e) {
            return null;
        }
    }
}
