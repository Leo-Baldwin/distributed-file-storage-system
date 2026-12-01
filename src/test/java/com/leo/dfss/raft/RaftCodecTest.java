package com.leo.dfss.raft;

import com.leo.dfss.raft.RaftMessage.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class RaftCodecTest {

    private static void roundTrip(RaftMessage m) {
        RaftMessage back = RaftCodec.decode(RaftCodec.encode(m));
        // records compare byte arrays by reference, so compare their encodings
        assertArrayEquals(RaftCodec.encode(m), RaftCodec.encode(back));
        assertEquals(m.getClass(), back.getClass());
        assertEquals(m.term(), back.term());
        assertEquals(m.from(), back.from());
        assertEquals(m.to(), back.to());
    }

    @Test
    void everyMessageType_survivesEncoding() {
        byte[] cmd = "change".getBytes(StandardCharsets.UTF_8);
        roundTrip(new VoteRequest(3, "host-a:9000", "host-b:9000", 7, 2, true));
        roundTrip(new VoteResponse(3, "b", "a", true, false));
        roundTrip(new AppendRequest(4, "a", "b", 6, 3, List.of(new LogEntry(4, 7, cmd), new LogEntry(4, 8, null)), 6));
        roundTrip(new AppendRequest(4, "a", "b", 6, 3, List.of(), 6));
        roundTrip(new AppendResponse(4, "b", "a", false, 5, 6));
        roundTrip(new SnapshotRequest(5, "a", "c", 100, 4, 64, new byte[]{1, 2, 3}, true));
        roundTrip(new SnapshotResponse(5, "c", "a", 100, 67, 100));

        AppendRequest r = (AppendRequest) RaftCodec.decode(RaftCodec.encode(
                new AppendRequest(4, "a", "b", 6, 3, List.of(new LogEntry(4, 7, cmd), new LogEntry(4, 8, null)), 6)));
        assertArrayEquals(cmd, r.entries().get(0).command());
        assertNull(r.entries().get(1).command(), "the leader's no-op stays a no-op");
    }

    @Test
    void truncatedOrCorruptInput_isRejected_neverMisread() {
        byte[] good = RaftCodec.encode(new AppendRequest(4, "a", "b", 6, 3,
                List.of(new LogEntry(4, 7, new byte[100])), 6));
        for (int cut = 0; cut < good.length; cut++) {
            byte[] truncated = Arrays.copyOf(good, cut);
            assertThrows(IllegalArgumentException.class, () -> RaftCodec.decode(truncated), "cut at " + cut);
        }
        byte[] trailing = Arrays.copyOf(good, good.length + 1);
        assertThrows(IllegalArgumentException.class, () -> RaftCodec.decode(trailing));
        Random random = new Random(1);
        for (int i = 0; i < 2_000; i++) {
            byte[] junk = new byte[random.nextInt(64)];
            random.nextBytes(junk);
            try {
                RaftCodec.decode(junk);
            } catch (IllegalArgumentException expected) {
                // fine: anything else (e.g. OutOfMemoryError from a huge length) would fail the test
            }
        }
    }
}
