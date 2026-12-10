package dev.relaxedac.bukkit.engine.world;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-wide interning of chunk sections. Every player near the same terrain receives byte-identical
 * section data, so the decoded {@link Section} is shared (immutable, copy-on-write) between all their
 * replicas. Memory then scales with distinct terrain rather than with player count, which is what lets
 * a zone hold hundreds of players with full world replication.
 * <p>
 * Keys are a 128-bit hash of the raw section bytes; entries are weakly referenced so terrain nobody
 * has loaded any more is collected automatically. Thread-safe (used from every Netty thread).
 */
public final class SectionCache {
    private record Key(long h1, long h2, int length) {
    }

    private static final class Ref extends WeakReference<Section> {
        final Key key;

        Ref(Key key, Section s, ReferenceQueue<Section> q) {
            super(s, q);
            this.key = key;
        }
    }

    private final ConcurrentHashMap<Key, Ref> map = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Section> uniform = new ConcurrentHashMap<>();
    private final ReferenceQueue<Section> queue = new ReferenceQueue<>();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

    public Section uniform(int state) {
        Section s = uniform.get(state);
        if (s == null) {
            s = Section.uniform(state).markShared();
            Section prev = uniform.putIfAbsent(state, s);
            if (prev != null) s = prev;
        }
        return s;
    }

    /** Returns the cached section for these bytes, or null. */
    Section lookup(byte[] buf, int from, int to) {
        expunge();
        Ref r = map.get(key(buf, from, to));
        Section s = r == null ? null : r.get();
        if (s != null) hits.incrementAndGet();
        else misses.incrementAndGet();
        return s;
    }

    Section intern(byte[] buf, int from, int to, Section decoded) {
        decoded.markShared();
        Key k = key(buf, from, to);
        Ref fresh = new Ref(k, decoded, queue);
        while (true) {
            Ref existing = map.putIfAbsent(k, fresh);
            if (existing == null) return decoded;
            Section s = existing.get();
            if (s != null) return s;
            if (map.replace(k, existing, fresh)) return decoded;
        }
    }

    private void expunge() {
        Object r;
        while ((r = queue.poll()) != null) {
            Ref ref = (Ref) r;
            map.remove(ref.key, ref);
        }
    }

    public int size() { return map.size(); }
    public long hits() { return hits.get(); }
    public long misses() { return misses.get(); }

    private static Key key(byte[] b, int from, int to) {
        long h1 = 0x9E3779B97F4A7C15L ^ (to - from);
        long h2 = 0xC2B2AE3D27D4EB4FL + (to - from);
        int i = from;
        for (; i + 8 <= to; i += 8) {
            long v = (b[i] & 0xFFL) | (b[i + 1] & 0xFFL) << 8 | (b[i + 2] & 0xFFL) << 16 | (b[i + 3] & 0xFFL) << 24
                    | (b[i + 4] & 0xFFL) << 32 | (b[i + 5] & 0xFFL) << 40 | (b[i + 6] & 0xFFL) << 48 | (b[i + 7] & 0xFFL) << 56;
            h1 = mix(h1 ^ v) * 0x9E3779B97F4A7C15L;
            h2 = Long.rotateLeft(h2 + v * 0xC2B2AE3D27D4EB4FL, 31) * 0x165667B19E3779F9L;
        }
        for (; i < to; i++) {
            h1 = mix(h1 ^ (b[i] & 0xFFL)) * 0x9E3779B97F4A7C15L;
            h2 = Long.rotateLeft(h2 + (b[i] & 0xFFL) * 0xC2B2AE3D27D4EB4FL, 31) * 0x165667B19E3779F9L;
        }
        return new Key(mix(h1), mix(h2), to - from);
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
