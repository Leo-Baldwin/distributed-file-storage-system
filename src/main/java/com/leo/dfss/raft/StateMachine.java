package com.leo.dfss.raft;

/**
 * What the replicated log drives. Every node applies the same commands in the same order, so
 * every node's state machine ends up identical.
 */
public interface StateMachine {

    /** Applies one committed command. Called in log order, exactly once per index per lifetime. */
    void apply(long index, byte[] command);

    /** @return a complete copy of the current state, for log compaction */
    byte[] snapshot();

    /** Replaces the whole state with a snapshot. */
    void restore(byte[] snapshot);

    /**
     * @return the last index whose effects are durably part of this state machine (0 if it keeps
     * nothing across restarts), so a restarted node doesn't apply anything twice
     */
    long lastAppliedIndex();
}
