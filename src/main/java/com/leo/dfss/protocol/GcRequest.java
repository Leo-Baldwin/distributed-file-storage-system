package com.leo.dfss.protocol;

/** Run garbage collection (or only count what it would free). */
public record GcRequest(boolean dryRun) {
}
