package com.leo.dfss.raft;

import com.leo.dfss.raft.RaftMessage.AppendRequest;
import com.leo.dfss.raft.RaftMessage.AppendResponse;
import com.leo.dfss.raft.RaftMessage.SnapshotRequest;
import com.leo.dfss.raft.RaftMessage.SnapshotResponse;
import com.leo.dfss.raft.RaftMessage.VoteRequest;
import com.leo.dfss.raft.RaftMessage.VoteResponse;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A compact binary encoding of {@link RaftMessage}s for the network. Decoding treats its input
 * as untrusted: every length is checked against the bytes actually present.
 */
public final class RaftCodec {

    private static final byte VOTE_REQ = 1, VOTE_RESP = 2, APPEND_REQ = 3, APPEND_RESP = 4, SNAP_REQ = 5, SNAP_RESP = 6;
    private static final int MAX_ID_BYTES = 255;

    private RaftCodec() {
    }

    public static byte[] encode(RaftMessage m) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(buf);
            switch (m) {
                case VoteRequest r -> {
                    head(out, VOTE_REQ, r);
                    out.writeLong(r.lastLogIndex());
                    out.writeLong(r.lastLogTerm());
                    out.writeBoolean(r.preVote());
                }
                case VoteResponse r -> {
                    head(out, VOTE_RESP, r);
                    out.writeBoolean(r.granted());
                    out.writeBoolean(r.preVote());
                }
                case AppendRequest r -> {
                    head(out, APPEND_REQ, r);
                    out.writeLong(r.prevLogIndex());
                    out.writeLong(r.prevLogTerm());
                    out.writeLong(r.leaderCommit());
                    out.writeInt(r.entries().size());
                    for (LogEntry e : r.entries()) {
                        out.writeLong(e.term());
                        out.writeLong(e.index());
                        bytes(out, e.command());
                    }
                }
                case AppendResponse r -> {
                    head(out, APPEND_RESP, r);
                    out.writeBoolean(r.success());
                    out.writeLong(r.matchIndex());
                    out.writeLong(r.rejectedPrev());
                }
                case SnapshotRequest r -> {
                    head(out, SNAP_REQ, r);
                    out.writeLong(r.lastIncludedIndex());
                    out.writeLong(r.lastIncludedTerm());
                    out.writeLong(r.offset());
                    out.writeBoolean(r.done());
                    bytes(out, r.data());
                }
                case SnapshotResponse r -> {
                    head(out, SNAP_RESP, r);
                    out.writeLong(r.lastIncludedIndex());
                    out.writeLong(r.nextOffset());
                    out.writeLong(r.matchIndex());
                }
            }
            return buf.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e); // writing to memory can't fail
        }
    }

    /** @throws IllegalArgumentException if the bytes aren't a well-formed message */
    public static RaftMessage decode(byte[] bytes) {
        try {
            ByteBuffer in = ByteBuffer.wrap(bytes);
            byte type = in.get();
            long term = in.getLong();
            String from = string(in);
            String to = string(in);
            RaftMessage m = switch (type) {
                case VOTE_REQ -> new VoteRequest(term, from, to, in.getLong(), in.getLong(), bool(in));
                case VOTE_RESP -> new VoteResponse(term, from, to, bool(in), bool(in));
                case APPEND_REQ -> {
                    long prevIndex = in.getLong(), prevTerm = in.getLong(), commit = in.getLong();
                    int count = in.getInt();
                    // each entry takes at least 20 bytes, which bounds a lying count
                    if (count < 0 || count > in.remaining() / 20) throw new IllegalArgumentException("bad entry count");
                    List<LogEntry> entries = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        entries.add(new LogEntry(in.getLong(), in.getLong(), bytes(in)));
                    }
                    yield new AppendRequest(term, from, to, prevIndex, prevTerm, entries, commit);
                }
                case APPEND_RESP -> new AppendResponse(term, from, to, bool(in), in.getLong(), in.getLong());
                case SNAP_REQ -> {
                    long index = in.getLong(), snapTerm = in.getLong(), offset = in.getLong();
                    boolean done = bool(in);
                    byte[] data = bytes(in);
                    if (data == null || offset < 0) throw new IllegalArgumentException("bad snapshot piece");
                    yield new SnapshotRequest(term, from, to, index, snapTerm, offset, data, done);
                }
                case SNAP_RESP -> new SnapshotResponse(term, from, to, in.getLong(), in.getLong(), in.getLong());
                default -> throw new IllegalArgumentException("unknown Raft message type " + type);
            };
            if (in.hasRemaining()) throw new IllegalArgumentException("trailing bytes");
            return m;
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("truncated Raft message");
        }
    }

    private static void head(DataOutputStream out, byte type, RaftMessage m) throws IOException {
        out.writeByte(type);
        out.writeLong(m.term());
        string(out, m.from());
        string(out, m.to());
    }

    private static void string(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length > MAX_ID_BYTES) throw new IllegalArgumentException("member id too long");
        out.writeByte(b.length);
        out.write(b);
    }

    private static String string(ByteBuffer in) {
        int len = in.get() & 0xFF;
        byte[] b = new byte[len];
        in.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void bytes(DataOutputStream out, byte[] b) throws IOException {
        out.writeInt(b == null ? -1 : b.length);
        if (b != null) out.write(b);
    }

    private static byte[] bytes(ByteBuffer in) {
        int len = in.getInt();
        if (len == -1) return null;
        if (len < 0 || len > in.remaining()) throw new IllegalArgumentException("bad length");
        byte[] b = new byte[len];
        in.get(b);
        return b;
    }

    private static boolean bool(ByteBuffer in) {
        byte b = in.get();
        if (b != 0 && b != 1) throw new IllegalArgumentException("bad boolean");
        return b == 1;
    }
}
