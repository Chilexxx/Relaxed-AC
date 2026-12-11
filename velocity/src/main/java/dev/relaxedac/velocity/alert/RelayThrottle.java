package dev.relaxedac.velocity.alert;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anti-spam for displayed alerts: at most one per (player, check) per cooldown. Alerts arriving
 * inside the cooldown are merged into a pending alert whose count is the sum, and shown by
 * {@link #drain} once the cooldown has passed, so nothing is silently lost.
 */
final class RelayThrottle {
    private static final long IDLE_MILLIS = 120_000;

    private static final class Slot {
        long lastShown = Long.MIN_VALUE / 2;
        long lastTouch;
        AlertEvent pending;
        int pendingCount;
    }

    private final ConcurrentHashMap<String, Slot> slots = new ConcurrentHashMap<>();

    /** Returns the alert to show now (count merged), or null if it was buffered. */
    AlertEvent offer(AlertEvent e, long now, long cooldown) {
        String key = e.player() + "|" + e.check().toLowerCase(Locale.ROOT);
        while (true) {
            Slot s = slots.computeIfAbsent(key, k -> new Slot());
            synchronized (s) {
                if (slots.get(key) != s) continue; // drain() just dropped it: use the live slot
                return offer(s, e, now, cooldown);
            }
        }
    }

    private AlertEvent offer(Slot s, AlertEvent e, long now, long cooldown) {
        {
            s.lastTouch = now;
            if (now - s.lastShown >= cooldown) {
                AlertEvent out = s.pending == null ? e : e.withCount(sat(s.pendingCount + e.count()));
                s.pending = null;
                s.pendingCount = 0;
                s.lastShown = now;
                return out;
            }
            s.pending = e;
            s.pendingCount = sat(s.pendingCount + e.count());
            return null;
        }
    }

    /** Pending alerts whose cooldown has passed; also forgets idle slots. */
    List<AlertEvent> drain(long now, long cooldown) {
        List<AlertEvent> out = new ArrayList<>();
        // a slot is kept for at least its cooldown, so an evicted one never lets an alert through early
        long idle = Math.max(IDLE_MILLIS, cooldown);
        for (String key : slots.keySet()) {
            Slot s = slots.get(key);
            if (s == null) continue;
            synchronized (s) {
                if (s.pending != null && now - s.lastShown >= cooldown) {
                    out.add(s.pending.withCount(s.pendingCount));
                    s.pending = null;
                    s.pendingCount = 0;
                    s.lastShown = now;
                }
                if (s.pending == null && now - s.lastTouch > idle) slots.remove(key, s);
            }
        }
        return out;
    }

    private static int sat(long v) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, v));
    }
}
