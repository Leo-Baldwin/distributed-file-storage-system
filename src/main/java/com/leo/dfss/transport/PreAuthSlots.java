package com.leo.dfss.transport;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;

/**
 * Limits connections that haven't authenticated yet: at most {@code perHost} from any one address
 * (so one host can't take every slot and lock everyone else out) and {@code total} overall.
 * Loopback connections only count towards the total: a local attacker has easier options anyway.
 */
final class PreAuthSlots {

    private final int perHost;
    private final int total;
    private final Map<InetAddress, Integer> byHost = new HashMap<>();
    private int inUse;

    PreAuthSlots(int perHost, int total) {
        this.perHost = perHost;
        this.total = total;
    }

    synchronized boolean tryAcquire(InetAddress from) {
        if (inUse >= total) return false;
        if (!from.isLoopbackAddress()) {
            int n = byHost.getOrDefault(from, 0);
            if (n >= perHost) return false;
            byHost.put(from, n + 1);
        }
        inUse++;
        return true;
    }

    synchronized void release(InetAddress from) {
        inUse--;
        if (!from.isLoopbackAddress()) {
            byHost.computeIfPresent(from, (k, n) -> n <= 1 ? null : n - 1);
        }
    }
}
