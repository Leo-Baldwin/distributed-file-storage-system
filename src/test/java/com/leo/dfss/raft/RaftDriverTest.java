package com.leo.dfss.raft;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** {@link RaftDriver} on real threads and a real clock, with an in-memory network. */
class RaftDriverTest {

    private static final RaftNode.Settings SETTINGS = new RaftNode.Settings(10, 20, 2, 1000, 64);
    private static final List<String> MEMBERS = List.of("a", "b", "c");

    /** A state machine that can be read from other threads. */
    static final class Log implements StateMachine {
        final List<String> applied = Collections.synchronizedList(new ArrayList<>());

        @Override public void apply(long index, byte[] command) { applied.add(new String(command, StandardCharsets.UTF_8)); }
        @Override public byte[] snapshot() { return String.join("\n", applied).getBytes(StandardCharsets.UTF_8); }
        @Override public void restore(byte[] s) {
            applied.clear();
            String text = new String(s, StandardCharsets.UTF_8);
            if (!text.isEmpty()) applied.addAll(List.of(text.split("\n")));
        }
        @Override public long lastAppliedIndex() { return 0; }
    }

    private final Map<String, RaftDriver> drivers = new ConcurrentHashMap<>();
    private final Map<String, MemoryRaftStorage> disks = new ConcurrentHashMap<>();
    private final Map<String, Log> logs = new ConcurrentHashMap<>();
    private final Map<String, Boolean> leaderFlags = new ConcurrentHashMap<>();
    private final Set<String> down = ConcurrentHashMap.newKeySet();

    private RaftDriver start(String id, List<String> members) {
        disks.putIfAbsent(id, new MemoryRaftStorage());
        Log log = new Log();
        logs.put(id, log);
        RaftDriver d = new RaftDriver(id, members, disks.get(id), log, SETTINGS, 10, m -> {
            RaftDriver target = drivers.get(m.to());
            if (target != null && !down.contains(m.to()) && !down.contains(m.from())) target.receive(m);
        }, leader -> leaderFlags.put(id, leader));
        drivers.put(id, d);
        down.remove(id);
        d.start();
        return d;
    }

    private void stop(String id) {
        down.add(id);
        drivers.remove(id).close();
    }

    @AfterEach
    void closeAll() {
        drivers.values().forEach(RaftDriver::close);
    }

    private static void await(BooleanSupplier c, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for: " + what);
            Thread.sleep(10);
        }
    }

    private RaftDriver leader() {
        return drivers.values().stream().filter(RaftDriver::isLeaderReady).findFirst().orElse(null);
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void threeMembers_electALeader_andEveryProposalAppliesEverywhere() throws Exception {
        for (String id : MEMBERS) start(id, MEMBERS);
        await(() -> leader() != null, "a leader");
        RaftDriver leader = leader();
        for (int i = 0; i < 50; i++) leader.proposeAndWait(b("c" + i), 5_000);
        await(() -> logs.values().stream().allMatch(l -> l.applied.size() == 50), "all members apply 50 commands");
        for (Log l : logs.values()) assertEquals(logs.get("a").applied, l.applied);
        String id = drivers.entrySet().stream().filter(e -> e.getValue() == leader).findFirst().orElseThrow().getKey();
        assertEquals(Boolean.TRUE, leaderFlags.get(id), "the leader was told it leads");
    }

    @Test
    void aFollower_refusesProposals_andNamesTheLeader() throws Exception {
        for (String id : MEMBERS) start(id, MEMBERS);
        await(() -> leader() != null, "a leader");
        String leaderId = leader().leaderId();
        RaftDriver follower = drivers.entrySet().stream().filter(e -> !e.getKey().equals(leaderId))
                .findFirst().orElseThrow().getValue();
        await(() -> leaderId.equals(follower.leaderId()), "the follower to learn the leader");
        RaftDriver.NotLeaderException e = assertThrows(RaftDriver.NotLeaderException.class,
                () -> follower.proposeAndWait(b("x"), 1_000));
        assertEquals(leaderId, e.leaderHint());
    }

    @Test
    void whenTheLeaderStops_anotherTakesOver_andTheOldOneCatchesUpOnReturn() throws Exception {
        for (String id : MEMBERS) start(id, MEMBERS);
        await(() -> leader() != null, "a leader");
        for (int i = 0; i < 10; i++) leader().proposeAndWait(b("before" + i), 5_000);
        String old = leader().leaderId();

        stop(old);
        await(() -> leader() != null, "a new leader");
        assertNotEquals(old, leader().leaderId());
        for (int i = 0; i < 10; i++) leader().proposeAndWait(b("after" + i), 5_000);

        start(old, MEMBERS); // same disk, fresh state machine: replays the log
        await(() -> logs.get(old).applied.size() == 20, "the returning member to catch up");
        assertEquals(logs.get(leader().leaderId()).applied, logs.get(old).applied);
        assertFalse(leaderFlags.getOrDefault(old, false));
    }

    @Test
    void aStateMachineFailure_stopsTheMemberCompletely_neverSkippingTheEntry() throws Exception {
        List<String> applied = Collections.synchronizedList(new ArrayList<>());
        boolean[] failedOnce = {false};
        StateMachine flaky = new StateMachine() {
            @Override public void apply(long index, byte[] c) {
                String s = new String(c, StandardCharsets.UTF_8);
                if (s.equals("c3") && !failedOnce[0]) {
                    failedOnce[0] = true;
                    try {
                        Thread.sleep(300); // a struggling disk: more work queues up meanwhile
                    } catch (InterruptedException ignored) {
                    }
                    throw new IllegalStateException("disk error");
                }
                applied.add(s);
            }
            @Override public byte[] snapshot() { return new byte[0]; }
            @Override public void restore(byte[] s) { }
            @Override public long lastAppliedIndex() { return 0; }
        };
        boolean[] fatal = {false};
        List<Boolean> leadership = Collections.synchronizedList(new ArrayList<>());
        RaftDriver d = new RaftDriver("solo", List.of("solo"), new MemoryRaftStorage(), flaky, SETTINGS, 10,
                m -> { }, leadership::add, () -> fatal[0] = true);
        d.start();
        try {
            for (int i = 0; i < 3; i++) d.proposeAndWait(b("c" + i), 2_000);
            // c3 fails; c4..c7 are already queued behind it and must not run afterwards
            List<Thread> proposers = new ArrayList<>();
            for (int i = 3; i < 8; i++) {
                String cmd = "c" + i;
                Thread t = new Thread(() -> {
                    try {
                        d.proposeAndWait(b(cmd), 1_000);
                    } catch (Exception ignored) {
                    }
                });
                proposers.add(t);
                t.start();
                if (i == 3) Thread.sleep(50); // c3 first; the rest arrive while it is failing
            }
            for (Thread t : proposers) t.join();
            await(d::hasFailed, "the failure to stop the member");
            assertFalse(d.isLeaderReady(), "a failed member mustn't present itself as leader");
            assertTrue(fatal[0], "the owner is told");
            assertEquals(List.of(true, false), leadership);
            assertThrows(java.util.concurrent.ExecutionException.class, () -> d.proposeAndWait(b("c4"), 1_000),
                    "proposals are refused at once");
            Thread.sleep(100);
            assertEquals(List.of("c0", "c1", "c2"), applied, "nothing after the failed entry was applied");
        } finally {
            d.close();
        }
    }

    @Test
    void aSingleMember_leadsAlone() throws Exception {
        start("solo", List.of("solo"));
        await(() -> leader() != null, "the single member to lead");
        leader().proposeAndWait(b("hello"), 5_000);
        assertEquals(List.of("hello"), logs.get("solo").applied);
    }
}
