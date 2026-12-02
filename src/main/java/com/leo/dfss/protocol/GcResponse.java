package com.leo.dfss.protocol;

/** What garbage collection did, or why it declined to run. */
public record GcResponse(boolean ran, String message, int candidates, int deleteTasks) {
}
