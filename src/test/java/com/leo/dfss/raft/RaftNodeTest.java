package com.leo.dfss.raft;

import com.leo.dfss.raft.RaftMessage.AppendRequest;
import com.leo.dfss.raft.RaftMessage.SnapshotRequest;
import com.leo.dfss.raft.RaftMessage.VoteResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exact message sequences that once broke {@link RaftNode}, replayed by hand. (Found by an
 * independent review; the simulator now checks for both, but these pin the precise cases.)
 */
class RaftNodeTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static LogEntry e(long term, long index, String cmd) {
        return new LogEntry(term, index, cmd == null ? null : b(cmd));
    }

    /** Ticks until the node runs a real election (pre-vote first, granted by n2 and n3). */
    private static void electAsLeader(RaftNode node, String... voters) {
        for (int i = 0; i < 100 && node.role() == RaftNode.Role.FOLLOWER; i++) node.tick();
        assertEquals(RaftNode.Role.PRE_CANDIDATE, node.role());
        for (String v : voters) node.receive(new VoteResponse(node.currentTerm() + 1, v, node.id(), true, true));
        assertEquals(RaftNode.Role.CANDIDATE, node.role());
        for (String v : voters) node.receive(new VoteResponse(node.currentTerm(), v, node.id(), true, false));
        assertEquals(RaftNode.Role.LEADER, node.role());
    }

    @Test
    void aProposalOverwrittenHere_isNotReportedFailed_ifAnotherLeaderLaterCommitsIt() {
        // 5 nodes. L leads term t and proposes X at index 2; only A receives it. B wins term t+1
        // (without X) and overwrites L's copy, then crashes. A wins term t+2 with X and commits it.
        RaftSimulation.RecordingStateMachine sm = new RaftSimulation.RecordingStateMachine();
        List<String> members = List.of("L", "A", "B", "C", "D");
        RaftNode l = new RaftNode("L", members, new MemoryRaftStorage(), sm, new Random(1), RaftNode.Settings.DEFAULT);
        electAsLeader(l, "A", "B");
        long t = l.currentTerm();
        CompletableFuture<Boolean> x = l.propose(b("X"));
        l.drainOutbox();

        l.receive(new AppendRequest(t + 1, "B", "L", 0, 0, List.of(e(t + 1, 1, null)), 0));
        assertFalse(x.isDone(), "being overwritten here proves nothing: A still has X");

        l.receive(new AppendRequest(t + 2, "A", "L", 0, 0,
                List.of(e(t, 1, null), e(t, 2, "X"), e(t + 2, 3, null)), 3));
        assertEquals(List.of("X"), sm.applied);
        assertTrue(x.isDone());
        assertTrue(x.join(), "X was committed, so its proposer must not be told it failed");
    }

    @Test
    void aProposalWhosePositionTakesAnotherEntry_isReportedFailed() {
        RaftSimulation.RecordingStateMachine sm = new RaftSimulation.RecordingStateMachine();
        RaftNode l = new RaftNode("L", List.of("L", "A", "B"), new MemoryRaftStorage(), sm, new Random(1),
                RaftNode.Settings.DEFAULT);
        electAsLeader(l, "A");
        long t = l.currentTerm();
        CompletableFuture<Boolean> x = l.propose(b("X"));
        l.receive(new AppendRequest(t + 1, "A", "L", 0, 0, List.of(e(t + 1, 1, null), e(t + 1, 2, "Y")), 2));
        assertEquals(List.of("Y"), sm.applied);
        assertFalse(x.join(), "Y took X's position, so X will never apply");
    }

    @Test
    void aFollower_onlyCommitsEntriesItHasConfirmedMatchTheLeaders() {
        // F holds a stale entry 3 from an old leader. The new leader's heartbeat confirms only up to
        // 2 but says "committed up to 3" (its own, different, entry 3): F must not apply its stale one
        RaftSimulation.RecordingStateMachine sm = new RaftSimulation.RecordingStateMachine();
        RaftNode f = new RaftNode("F", List.of("F", "L", "M"), new MemoryRaftStorage(), sm, new Random(1),
                RaftNode.Settings.DEFAULT);
        f.receive(new AppendRequest(1, "M", "F", 0, 0, List.of(e(1, 1, "a"), e(1, 2, "b"), e(1, 3, "stale")), 0));
        f.receive(new AppendRequest(2, "L", "F", 2, 1, List.of(), 3));
        assertEquals(2, f.commitIndex());
        assertEquals(List.of("a", "b"), sm.applied);
        f.receive(new AppendRequest(2, "L", "F", 2, 1, List.of(e(2, 3, "new")), 3));
        assertEquals(List.of("a", "b", "new"), sm.applied);
    }

    @Test
    void aStaleBatch_neverMovesCommitBackwards_soALateSnapshotCantRollBack() {
        RaftSimulation.RecordingStateMachine sm = new RaftSimulation.RecordingStateMachine();
        RaftNode f = new RaftNode("F", List.of("F", "L", "M"), new MemoryRaftStorage(), sm, new Random(1),
                RaftNode.Settings.DEFAULT);
        List<LogEntry> five = new ArrayList<>();
        for (int i = 1; i <= 5; i++) five.add(e(1, i, "x" + i));
        f.receive(new AppendRequest(1, "L", "F", 0, 0, five, 5));
        assertEquals(5, f.lastApplied());

        // A late, smaller batch whose leaderCommit is ahead: commit must stay at 5, not drop to 2
        f.receive(new AppendRequest(1, "L", "F", 1, 1, List.of(e(1, 2, "x2")), 6));
        assertEquals(5, f.commitIndex());

        // A delayed snapshot covering only up to 4 must not be installed (it would re-apply 5)
        f.receive(new SnapshotRequest(1, "L", "F", 4, 1, 0, b("@4\n"), true));
        assertEquals(5, f.lastApplied());
        f.receive(new AppendRequest(1, "L", "F", 5, 1, List.of(e(1, 6, "x6")), 6));
        assertEquals(List.of("x1", "x2", "x3", "x4", "x5", "x6"), sm.applied, "each index applied exactly once");
    }
}
