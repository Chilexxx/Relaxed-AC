package dev.relaxedac.bukkit.data;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Time the anticheat itself spends on the network threads, for {@code /rac perf}: the inbound checks, the
 * per-tick processing and the outbound tracking, not the server's own handling of the packets.
 */
public final class Perf {
    private Perf() {
    }

    public static final LongAdder inNanos = new LongAdder();
    public static final LongAdder tickNanos = new LongAdder();
    public static final LongAdder outNanos = new LongAdder();
    public static final LongAdder ticks = new LongAdder();
    public static final LongAdder packetsIn = new LongAdder();
    public static final LongAdder packetsOut = new LongAdder();
    /** Slowest single client tick since the last read. */
    private static final AtomicLong maxTick = new AtomicLong();

    public static void tick(long nanos) {
        tickNanos.add(nanos);
        ticks.increment();
        long m;
        while (nanos > (m = maxTick.get()) && !maxTick.compareAndSet(m, nanos)) {
            // retry
        }
    }

    public static long takeMaxTick() { return maxTick.getAndSet(0); }

    /** All of it: the per-tick processing runs inside the inbound path, so it is already in {@code inNanos}. */
    public static long total() { return inNanos.sum() + outNanos.sum(); }
}
