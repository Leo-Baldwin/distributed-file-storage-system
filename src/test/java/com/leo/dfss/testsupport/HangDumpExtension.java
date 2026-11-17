package com.leo.dfss.testsupport;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * If a test runs longer than {@link #THRESHOLD_SECONDS}, prints a full thread dump to stdout
 * (so it appears in CI logs) and saves it under target/hang-dumps/. Turns a rare, silent stall
 * into evidence of exactly where every thread was blocked. Registered for every test via
 * META-INF/services and junit-platform.properties.
 */
public class HangDumpExtension implements BeforeEachCallback, AfterEachCallback {

    static final long THRESHOLD_SECONDS = 20;

    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "HangDumpWatchdog");
        t.setDaemon(true);
        return t;
    });
    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(HangDumpExtension.class);

    @Override
    public void beforeEach(ExtensionContext context) {
        String name = context.getRequiredTestClass().getSimpleName() + "." + context.getRequiredTestMethod().getName();
        ScheduledFuture<?> alarm = WATCHDOG.schedule(() -> dump(name), THRESHOLD_SECONDS, TimeUnit.SECONDS);
        context.getStore(NS).put("alarm", alarm);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        ScheduledFuture<?> alarm = context.getStore(NS).remove("alarm", ScheduledFuture.class);
        if (alarm != null) {
            alarm.cancel(false);
        }
    }

    private static void dump(String testName) {
        StringBuilder sb = new StringBuilder("=== HANG DUMP: " + testName + " has run for over "
                + THRESHOLD_SECONDS + " s ===\n");
        for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            sb.append('"').append(info.getThreadName()).append("\" ").append(info.getThreadState());
            if (info.getLockName() != null) sb.append(" on ").append(info.getLockName());
            if (info.getLockOwnerName() != null) sb.append(" owned by \"").append(info.getLockOwnerName()).append('"');
            sb.append('\n');
            for (StackTraceElement frame : info.getStackTrace()) {
                sb.append("    at ").append(frame).append('\n');
            }
            sb.append('\n');
        }
        System.out.println(sb);
        try {
            Path dir = Files.createDirectories(Path.of("target", "hang-dumps"));
            Files.writeString(dir.resolve(testName + "-" + System.currentTimeMillis() + ".txt"), sb);
        } catch (Exception ignored) {
        }
    }
}
