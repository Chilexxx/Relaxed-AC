package dev.relaxedac.velocity.util;

import org.slf4j.Logger;

import java.util.concurrent.ConcurrentHashMap;

/** Logs a warning at most once per interval per key, then reports how many were suppressed. */
public final class RateLimitedLog {
    private final Logger logger;
    private final long intervalMillis;
    private final ConcurrentHashMap<String, long[]> state = new ConcurrentHashMap<>();

    public RateLimitedLog(Logger logger, long intervalMillis) {
        this.logger = logger;
        this.intervalMillis = intervalMillis;
    }

    public void warn(String key, String message) {
        if (state.size() > 2048) state.clear();
        long now = System.currentTimeMillis();
        long[] st = state.computeIfAbsent(key, k -> new long[]{Long.MIN_VALUE / 2, 0});
        long suppressed;
        synchronized (st) {
            if (now - st[0] < intervalMillis) {
                st[1]++;
                return;
            }
            suppressed = st[1];
            st[0] = now;
            st[1] = 0;
        }
        logger.warn(suppressed > 0 ? message + " (+" + suppressed + " similar suppressed)" : message);
    }
}
