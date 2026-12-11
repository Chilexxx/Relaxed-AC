package dev.relaxedac.bukkit.compensation;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Transaction bookkeeping. The server wraps state changes in our own ping packets; the client answers
 * pings strictly in order while handling packets, so a pong tells us exactly which packets the client
 * had processed before its next tick. Between the pre-ping and post-ping of a change the client may or
 * may not have applied it; after the post-ping it definitely has.
 * <p>
 * Confined to the player's Netty event loop.
 */
public final class Latency {
    /** Ping ids we use are negative so they never collide with anything vanilla or proxies send. */
    private static final int ID_START = -1_000_000;

    private int nextId = ID_START;
    private int lastWrittenId = Integer.MIN_VALUE;
    private int lastAnsweredId = Integer.MIN_VALUE;
    private final ArrayDeque<long[]> inflight = new ArrayDeque<>(); // {id, sentNanos}
    private final Int2ObjectOpenHashMap<List<Runnable>> onAnswered = new Int2ObjectOpenHashMap<>();
    private long rttNanos = 100_000_000L;
    private long rttVarNanos = 50_000_000L;
    private long lastAnswerNanos = System.nanoTime();
    private long lastAnsweredSentNanos = System.nanoTime();
    private int outOfOrder;

    /**
     * Ids handed out but not written yet (a post-ping is deferred so every packet of a flush shares it).
     * They are not answered: the client has not even been sent them.
     */
    private final IntOpenHashSet unwritten = new IntOpenHashSet();

    private java.util.function.Consumer<Throwable> errorHandler;

    /** Where failures of tasks run on an answer are reported (the player's debug log). */
    public void onError(java.util.function.Consumer<Throwable> handler) { this.errorHandler = handler; }

    public int allocate() {
        int id = nextId--;
        if (nextId < -2_000_000_000) nextId = ID_START;
        unwritten.add(id);
        return id;
    }

    /** Must be called right before the ping is written to the channel. */
    public void written(int id) {
        unwritten.remove(id);
        inflight.addLast(new long[]{id, System.nanoTime()});
        lastWrittenId = id;
    }

    public int lastWrittenId() { return lastWrittenId; }

    public boolean isOurs(int id) { return id <= ID_START && id > -2_000_000_001; }

    /** Runs {@code task} when the ping {@code id} is answered (or immediately if it already was). */
    public void onAnswer(int id, Runnable task) {
        if (id == Integer.MIN_VALUE || answered(id)) {
            task.run();
            return;
        }
        onAnswered.computeIfAbsent(id, k -> new ArrayList<>(2)).add(task);
    }

    /** Whether the ping {@code id} (and therefore everything written before it) has been answered. */
    public boolean answered(int id) {
        if (id == Integer.MIN_VALUE) return true;
        if (unwritten.contains(id)) return false;
        for (long[] p : inflight) if (p[0] == id) return false;
        return true;
    }

    /**
     * Handles a pong. Returns false if it was not expected (spoofed, duplicated or out of order).
     */
    public boolean answer(int id) {
        if (inflight.isEmpty()) return false;
        boolean found = false;
        for (long[] p : inflight) if (p[0] == id) { found = true; break; }
        if (!found) return false;
        boolean inOrder = inflight.peekFirst()[0] == id;
        if (!inOrder) outOfOrder++;
        long now = System.nanoTime();
        while (!inflight.isEmpty()) {
            long[] p = inflight.pollFirst();
            int pid = (int) p[0];
            if (pid == id) {
                lastAnsweredSentNanos = p[1];
                long sample = now - p[1];
                long err = sample - rttNanos;
                rttNanos += err / 8;
                rttVarNanos += (Math.abs(err) - rttVarNanos) / 4;
            }
            lastAnsweredId = pid;
            List<Runnable> tasks = onAnswered.remove(pid);
            if (tasks != null) {
                for (Runnable r : tasks) {
                    // one failing task must not lose the rest, nor leave older pings unanswered
                    try {
                        r.run();
                    } catch (Throwable t) {
                        if (errorHandler != null) errorHandler.accept(t);
                    }
                }
            }
            if (pid == id) break;
        }
        lastAnswerNanos = now;
        return inOrder;
    }

    public int lastAnsweredId() { return lastAnsweredId; }
    /** When the most recently answered ping was written (server clock). */
    public long lastAnsweredSentNanos() { return lastAnsweredSentNanos; }
    public long rttMillis() { return rttNanos / 1_000_000L; }
    public long jitterMillis() { return rttVarNanos / 1_000_000L; }
    public int pending() { return inflight.size(); }
    public int outOfOrder() { return outOfOrder; }

    /** Age of the oldest unanswered ping, in milliseconds (0 when none). */
    public long oldestPendingMillis() {
        long[] p = inflight.peekFirst();
        return p == null ? 0 : (System.nanoTime() - p[1]) / 1_000_000L;
    }

    public long millisSinceLastAnswer() { return (System.nanoTime() - lastAnswerNanos) / 1_000_000L; }
}
