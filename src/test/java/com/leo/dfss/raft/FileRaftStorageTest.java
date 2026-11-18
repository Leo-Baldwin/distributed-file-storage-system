package com.leo.dfss.raft;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileRaftStorageTest {

    @TempDir
    Path dir;

    private static LogEntry e(long term, long index, String cmd) {
        return new LogEntry(term, index, cmd == null ? null : cmd.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> commands(RaftStorage s) {
        return s.entries().stream().map(x -> x.index() + ":" + x.term() + ":"
                + (x.command() == null ? "noop" : new String(x.command(), StandardCharsets.UTF_8))).toList();
    }

    @Test
    void everything_survivesReopening() {
        FileRaftStorage s = new FileRaftStorage(dir);
        s.saveTermAndVote(7, "n2");
        s.append(List.of(e(1, 1, "a"), e(1, 2, null), e(2, 3, "c")));
        s.close();

        FileRaftStorage r = new FileRaftStorage(dir);
        assertEquals(7, r.currentTerm());
        assertEquals("n2", r.votedFor());
        assertEquals(List.of("1:1:a", "2:1:noop", "3:2:c"), commands(r));
        r.saveTermAndVote(8, null);
        r.close();
        assertNull(new FileRaftStorage(dir).votedFor());
    }

    @Test
    void truncationAndSnapshots_surviveReopening() {
        FileRaftStorage s = new FileRaftStorage(dir);
        s.append(List.of(e(1, 1, "a"), e(1, 2, "b"), e(1, 3, "c"), e(2, 4, "d")));
        s.truncateFrom(3);
        s.append(List.of(e(3, 3, "x")));
        s.saveSnapshot(2, 1, "state-at-2".getBytes(StandardCharsets.UTF_8), true);
        s.close();

        FileRaftStorage r = new FileRaftStorage(dir);
        assertEquals(2, r.snapshotIndex());
        assertEquals(1, r.snapshotTerm());
        assertEquals("state-at-2", new String(r.snapshotData(), StandardCharsets.UTF_8));
        assertEquals(List.of("3:3:x"), commands(r));
    }

    @Test
    void aRecordTornByACrash_isCutOff_andTheLogStaysUsable() throws Exception {
        FileRaftStorage s = new FileRaftStorage(dir);
        s.append(List.of(e(1, 1, "a"), e(1, 2, "b")));
        s.close();
        // Simulate power loss halfway through appending a third record
        byte[] partial = {0, 0, 0, 40, 1, 2, 3, 4, 5};
        Files.write(dir.resolve("log"), partial, StandardOpenOption.APPEND);

        FileRaftStorage r = new FileRaftStorage(dir);
        assertEquals(List.of("1:1:a", "2:1:b"), commands(r));
        r.append(List.of(e(1, 3, "c")));
        r.close();
        assertEquals(List.of("1:1:a", "2:1:b", "3:1:c"), commands(new FileRaftStorage(dir)));
    }

    @Test
    void aCorruptedRecord_isNotTrusted() throws Exception {
        FileRaftStorage s = new FileRaftStorage(dir);
        s.append(List.of(e(1, 1, "a"), e(1, 2, "b")));
        s.close();
        byte[] bytes = Files.readAllBytes(dir.resolve("log"));
        bytes[bytes.length - 6] ^= 0x40; // flip a bit inside the second record
        Files.write(dir.resolve("log"), bytes);

        assertEquals(List.of("1:1:a"), commands(new FileRaftStorage(dir)));
    }

    @Test
    void aCrashBetweenSavingASnapshotAndRewritingTheLog_isRecoveredCorrectly() throws Exception {
        // A snapshot that replaced a conflicting log: the old log's tail belongs to another history
        FileRaftStorage s = new FileRaftStorage(dir);
        s.append(List.of(e(1, 1, "a"), e(1, 2, "b"), e(1, 3, "c"), e(1, 4, "d"), e(1, 5, "e")));
        s.close();
        byte[] oldLog = Files.readAllBytes(dir.resolve("log"));
        FileRaftStorage r = new FileRaftStorage(dir);
        r.saveSnapshot(3, 2, "other-history-at-3".getBytes(StandardCharsets.UTF_8), false);
        r.close();
        Files.write(dir.resolve("log"), oldLog); // as if the power failed before the log rewrite
        FileRaftStorage reopened = new FileRaftStorage(dir);
        assertEquals(3, reopened.snapshotIndex());
        assertEquals(List.of(), commands(reopened), "entries 4 and 5 came from the replaced history");
        reopened.close();

        // A snapshot from compaction keeps the matching entries after it, even if the log rewrite was lost
        Path other = dir.resolve("compaction");
        FileRaftStorage c = new FileRaftStorage(other);
        c.append(List.of(e(1, 1, "a"), e(1, 2, "b"), e(1, 3, "c"), e(1, 4, "d"), e(1, 5, "e")));
        c.close();
        byte[] beforeCompaction = Files.readAllBytes(other.resolve("log"));
        FileRaftStorage c2 = new FileRaftStorage(other);
        c2.saveSnapshot(3, 1, "state-at-3".getBytes(StandardCharsets.UTF_8), true);
        c2.close();
        Files.write(other.resolve("log"), beforeCompaction);
        assertEquals(List.of("4:1:d", "5:1:e"), commands(new FileRaftStorage(other)));
    }

    @Test
    void aRaftNode_onDisk_remembersItsVoteAndLogAcrossARestart() {
        // A one-node group commits on its own; after a "crash", a new node object on the same
        // directory must have the same term, vote and committed entries
        java.util.Random random = new java.util.Random(1);
        RaftSimulation.RecordingStateMachine sm = new RaftSimulation.RecordingStateMachine();
        FileRaftStorage disk = new FileRaftStorage(dir);
        RaftNode node = new RaftNode("solo", List.of("solo"), disk, sm, random, RaftNode.Settings.DEFAULT);
        for (int i = 0; i < 30 && node.role() != RaftNode.Role.LEADER; i++) node.tick();
        assertEquals(RaftNode.Role.LEADER, node.role());
        assertTrue(node.propose("hello".getBytes(StandardCharsets.UTF_8)).join());
        long term = node.currentTerm();
        disk.close();

        RaftSimulation.RecordingStateMachine fresh = new RaftSimulation.RecordingStateMachine();
        RaftNode restarted = new RaftNode("solo", List.of("solo"), new FileRaftStorage(dir), fresh, random,
                RaftNode.Settings.DEFAULT);
        assertEquals(term, restarted.currentTerm());
        for (int i = 0; i < 30 && fresh.applied.isEmpty(); i++) restarted.tick();
        assertEquals(List.of("hello"), fresh.applied, "the committed entry is replayed after the restart");
    }
}
