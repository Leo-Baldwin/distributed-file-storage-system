package com.leo.dfss.meta;

import com.leo.dfss.raft.StateMachine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets the replicated log drive the catalog: decodes each committed {@link CatalogCommand} and
 * applies it to the {@link MetadataStore}, which records the log position in the same transaction.
 *
 * Results are kept briefly by log index, so the coordinator that proposed a command can learn
 * what it did (e.g. whether a commit took effect).
 */
public final class CatalogStateMachine implements StateMachine {

    /** Told about every applied command and every wholesale replacement, on the Raft thread. */
    public interface Listener {
        void applied(CatalogCommand command, Object result);

        /** The whole catalog was replaced by a snapshot: rebuild anything derived from it. */
        void replaced();
    }

    private static final int RESULTS_KEPT = 4096;

    private final MetadataStore store;
    private final Listener listener;
    private final Map<Long, Object> results = new LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Object> eldest) {
            return size() > RESULTS_KEPT;
        }
    };

    public CatalogStateMachine(MetadataStore store, Listener listener) {
        this.store = store;
        this.listener = listener;
    }

    @Override
    public void apply(long index, byte[] command) {
        CatalogCommand c = CatalogCommand.decode(command);
        Object result = store.apply(index, c);
        synchronized (results) {
            results.put(index, result == null ? Boolean.TRUE : result);
        }
        listener.applied(c, result);
    }

    /** @return what the command at {@code index} did, if it was applied recently here (else null) */
    public Object resultOf(long index) {
        synchronized (results) {
            return results.remove(index);
        }
    }

    @Override
    public byte[] snapshot() {
        return store.snapshot();
    }

    @Override
    public void restore(byte[] snapshot) {
        store.restore(snapshot);
        listener.replaced();
    }

    @Override
    public long lastAppliedIndex() {
        return store.appliedIndex();
    }
}
