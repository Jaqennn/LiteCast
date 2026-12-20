/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.dlna;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Per-listener state. Some Android sockets repeatedly fail I/O while isClosed() is still false. */
final class SocketRetry {
    private static final int MAX_FAILURES = 5;
    private static final long LOG_INTERVAL = TimeUnit.SECONDS.toNanos(10);
    private final String operation;
    private final Consumer<String> log;
    private int failures;
    private long lastLog = System.nanoTime() - LOG_INTERVAL;

    SocketRetry(String operation, Consumer<String> log) {
        this.operation = operation;
        this.log = log;
    }

    void succeeded() { failures = 0; }

    boolean retry(IOException error) {
        long now = System.nanoTime();
        if (now - lastLog >= LOG_INTERVAL) {
            lastLog = now;
            log.accept(operation + " failed: " + error);
        }
        if (++failures >= MAX_FAILURES) return false;
        try {
            Thread.sleep(100L << (failures - 1)); // 100, 200, 400, 800 ms
            return true;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
