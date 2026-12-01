package com.leo.dfss.raft;

import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a {@link RaftNode} in real time: a single thread feeds it clock ticks, incoming messages
 * and proposals one at a time (so the node itself needs no locking), sends what it produces
 * through a {@link Transport}, and reports leadership changes.
 */
public final class RaftDriver implements AutoCloseable {

    /** Delivers messages to other members. May drop them (Raft retries); must not block for long. */
    public interface Transport {
        void send(RaftMessage message);
    }

    /** Told on the driver thread when this member becomes a ready leader, or stops being one. */
    public interface LeadershipListener {
        void leadershipChanged(boolean leader);
    }

    /** This member isn't the leader; {@link #leaderHint()} is who is, if known (else null). */
    public static final class NotLeaderException extends Exception {
        private final String leaderHint;

        public NotLeaderException(String leaderHint) {
            super(leaderHint == null ? "not the leader (no leader known yet)" : "not the leader; try " + leaderHint);
            this.leaderHint = leaderHint;
        }

        public String leaderHint() {
            return leaderHint;
        }
    }

    private final RaftNode node;
    private final Transport transport;
    private final LeadershipListener listener;
    private final long tickMs;
    private final int members;
    private final ScheduledExecutorService loop;
    private volatile boolean leaderReady;
    private volatile String leaderId;
    private volatile long lastApplied;
    private volatile boolean closed;
    private volatile boolean failed;
    private final Runnable onFatal;

    public RaftDriver(String id, List<String> members, RaftStorage storage, StateMachine stateMachine,
                      RaftNode.Settings settings, long tickMs, Transport transport, LeadershipListener listener) {
        this(id, members, storage, stateMachine, settings, tickMs, transport, listener, () -> { });
    }

    /**
     * @param onFatal called (on the driver thread) if storage or the state machine fails: this
     *                member has stopped and must not keep serving (its state may lag the group's)
     */
    public RaftDriver(String id, List<String> members, RaftStorage storage, StateMachine stateMachine,
                      RaftNode.Settings settings, long tickMs, Transport transport, LeadershipListener listener,
                      Runnable onFatal) {
        this.onFatal = onFatal;
        this.node = new RaftNode(id, members, storage, stateMachine, new Random(), settings);
        this.transport = transport;
        this.listener = listener;
        this.tickMs = tickMs;
        this.members = members.size();
        this.loop = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Raft-" + id);
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Starts the clock. A single-member group elects itself before this returns (nobody else can
     * vote, so there is nothing to wait for), so it can accept proposals straight away.
     */
    public void start() {
        if (members == 1) {
            CompletableFuture<Void> elected = new CompletableFuture<>();
            submit(() -> {
                for (int i = 0; i < 10_000 && !node.isLeaderReady(); i++) node.tick();
            });
            submit(() -> elected.complete(null));
            try {
                elected.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("single-member Raft group failed to elect itself", e);
            }
        }
        loop.scheduleAtFixedRate(() -> step(node::tick), tickMs, tickMs, TimeUnit.MILLISECONDS);
    }

    /** A message arrived from another member (any thread). */
    public void receive(RaftMessage message) {
        submit(() -> node.receive(message));
    }

    /**
     * Proposes a command and waits until it is applied here.
     *
     * @return the command's log index
     * @throws NotLeaderException if this member isn't the leader
     * @throws TimeoutException   if it wasn't applied in time (its fate is unknown: it may still apply)
     * @throws ExecutionException if it will never apply, or its outcome can't be known
     */
    public long proposeAndWait(byte[] command, long timeoutMs)
            throws NotLeaderException, TimeoutException, ExecutionException, InterruptedException {
        record Proposed(CompletableFuture<Boolean> outcome, long index) {
        }
        if (failed) {
            throw new ExecutionException(new IllegalStateException("this member stopped after a storage failure"));
        }
        CompletableFuture<Proposed> submitted = new CompletableFuture<>();
        submit(() -> {
            CompletableFuture<Boolean> outcome = node.propose(command);
            submitted.complete(new Proposed(outcome, node.lastLogIndex()));
        });
        Proposed p = submitted.get(timeoutMs, TimeUnit.MILLISECONDS);
        if (p.outcome() == null) {
            throw new NotLeaderException(leaderId);
        }
        Boolean applied = p.outcome().get(timeoutMs, TimeUnit.MILLISECONDS);
        if (!applied) {
            throw new ExecutionException(new IllegalStateException("another leader's entry took its place; not applied"));
        }
        return p.index();
    }

    /** @return true if this member is the leader and its state machine is fully up to date */
    public boolean isLeaderReady() {
        return leaderReady;
    }

    /** @return the current leader's ID as far as this member knows, or null */
    public String leaderId() {
        return leaderId;
    }

    /** @return true if a storage or state machine failure stopped this member */
    public boolean hasFailed() {
        return failed;
    }

    /** @return the last log index applied to the state machine */
    public long lastApplied() {
        return lastApplied;
    }

    /**
     * Stops the driver thread (pending proposals are abandoned). It is not interrupted: an
     * interrupt during a disk write closes the file mid-append.
     */
    @Override
    public void close() {
        closed = true;
        loop.shutdown(); // the clock stops; queued events finish (they return quickly once closed)
        try {
            if (!loop.awaitTermination(5, TimeUnit.SECONDS)) {
                loop.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (leaderReady) {
            leaderReady = false;
            listener.leadershipChanged(false);
        }
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (Throwable ignored) {
            // already failing
        }
    }

    private void submit(Runnable action) {
        if (closed) return;
        try {
            loop.execute(() -> step(action));
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    /** Runs one event, then sends the node's output and reports any change of leadership. */
    private void step(Runnable action) {
        if (failed) {
            return; // stopped by a failure: nothing further may run
        }
        try {
            action.run();
        } catch (Throwable e) {
            // A storage or state machine failure (or e.g. out of memory): this member can't safely
            // continue. Nothing queued may run after it (it could apply later entries past the one
            // that failed), and it must stop presenting itself as leader at once.
            failed = true;
            closed = true;
            System.out.println("FATAL Raft error, stopping this member: " + e);
            e.printStackTrace();
            loop.shutdown();
            leaderId = null;
            if (leaderReady) {
                leaderReady = false;
                safely(() -> listener.leadershipChanged(false));
            }
            safely(onFatal);
            return;
        }
        for (RaftMessage m : node.drainOutbox()) {
            try {
                transport.send(m);
            } catch (RuntimeException e) {
                // a lost message; Raft retries
            }
        }
        leaderId = node.leaderId();
        lastApplied = node.lastApplied();
        boolean ready = node.isLeaderReady();
        if (ready != leaderReady) {
            leaderReady = ready;
            listener.leadershipChanged(ready);
        }
    }
}
