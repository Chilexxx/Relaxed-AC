package dev.relaxedac.velocity.alert;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Per-player ring buffer of recent alerts (in memory) for {@code /racn history}. */
public final class AlertHistory {
    private static final int MAX_PLAYERS = 20_000;
    private final ConcurrentHashMap<UUID, Deque<AlertEvent>> byPlayer = new ConcurrentHashMap<>();

    public void add(AlertEvent e, int capacity) {
        if (byPlayer.size() >= MAX_PLAYERS && !byPlayer.containsKey(e.player())) prune(e.time() - 3_600_000);
        Deque<AlertEvent> d = byPlayer.computeIfAbsent(e.player(), k -> new ArrayDeque<>());
        synchronized (d) {
            d.addLast(e);
            while (d.size() > capacity) d.pollFirst();
        }
    }

    /** Newest first. */
    public List<AlertEvent> recent(UUID player, int limit) {
        Deque<AlertEvent> d = byPlayer.get(player);
        if (d == null) return List.of();
        List<AlertEvent> out = new ArrayList<>(limit);
        synchronized (d) {
            var it = d.descendingIterator();
            while (it.hasNext() && out.size() < limit) out.add(it.next());
        }
        return out;
    }

    /** Finds a player's UUID by the name on their latest alert (for offline lookups). */
    public Optional<UUID> findByName(String name) {
        for (Map.Entry<UUID, Deque<AlertEvent>> en : byPlayer.entrySet()) {
            Deque<AlertEvent> d = en.getValue();
            synchronized (d) {
                AlertEvent last = d.peekLast();
                if (last != null && last.name().equalsIgnoreCase(name)) return Optional.of(en.getKey());
            }
        }
        return Optional.empty();
    }

    /** Drops players whose latest alert is older than the cutoff. */
    public void prune(long cutoff) {
        byPlayer.entrySet().removeIf(en -> {
            Deque<AlertEvent> d = en.getValue();
            synchronized (d) {
                AlertEvent last = d.peekLast();
                return last == null || last.time() < cutoff;
            }
        });
    }
}
