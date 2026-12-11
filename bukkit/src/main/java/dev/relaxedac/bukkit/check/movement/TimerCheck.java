package dev.relaxedac.bukkit.check.movement;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;

import java.util.Locale;

/**
 * Timer (tick speed) and selective blink, measured with our own transactions as the clock so network
 * lag can never cause a flag.
 * <p>
 * A pong for a ping we wrote at server time {@code S} proves that every tick after it in the stream was
 * produced by the client <em>after</em> it received that ping, i.e. after {@code S}. Those ticks
 * reached us by now, so there can be at most {@code (now - S) / 50ms} of them, plus the at most ten
 * catch-up ticks a vanilla client runs in one frame after a freeze. Network delay only makes the count
 * smaller, never larger: lag, jitter and burst delivery are all safe by construction.
 */
public final class TimerCheck extends Check {
    private static final int SAMPLES = 128;
    /**
     * Ticks a vanilla client can run beyond real time: one frame of up to 10 owed ticks
     * ({@code Minecraft#runTick}: {@code Math.min(10, ticksToDo)}), the fractional residual carried
     * between frames, plus a safety margin for very slow frames right after joining.
     */
    private static final double CATCH_UP_SLACK = 21.0; // two capped frames (freeze while handling packets) + residual

    private final long[] sampleTick = new long[SAMPLES];
    private final long[] sampleSent = new long[SAMPLES];
    private int head, size;
    private long ticks;
    private long lastSampleSent = Long.MIN_VALUE;
    private double msPerTick = 50.0;
    private long lastTickNanos = System.nanoTime();
    private long firstPongAfterTick = -1;
    /** Quarter seconds since {@link #firstPongAfterTick} in which an answer arrived, and the last of them. */
    private int pongSlots, lastPongSlot;
    private double worstExcess;

    public TimerCheck(RacPlayer p) {
        super(p, "timer", "movement");
    }

    /** Called for every pong of ours, in stream order, with the time we wrote that ping. */
    public void onPong(long sentNanos) {
        if (lastSampleSent == Long.MIN_VALUE || sentNanos - lastSampleSent >= 200_000_000L) {
            int i = (head + size) % SAMPLES;
            if (size == SAMPLES) head = (head + 1) % SAMPLES;
            else size++;
            sampleTick[i] = ticks;
            sampleSent[i] = sentNanos;
            lastSampleSent = sentNanos;
        }
        blinkCheck();
    }

    /** One client tick (tick end received). */
    public void onTick(boolean tickEnd) {
        long now = System.nanoTime();
        lastTickNanos = now;
        firstPongAfterTick = -1;
        if (!tickEnd) return;
        ticks++;
        // forget samples older than 60 s
        while (size > 0 && now - sampleSent[head] > 60_000_000_000L) {
            head = (head + 1) % SAMPLES;
            size--;
        }
        // No hold-back while a resource pack loads: a stalled client only ever runs fewer ticks, and the
        // catch-up after a stall is at most ten ticks a frame, which the slack already covers.
        if (!active() || size == 0 || !player.settled()) return;
        // Bedrock: Geyser answers our pings itself unless it forwards them (forward-player-ping), so a tick the
        // Bedrock client produced before a ping reached Geyser can still arrive after the answer, after a stall
        // of the Bedrock connection all at once. Their slack covers such a stall; a faster clock still adds up.
        double slack = player.bedrock() ? config().num("bedrock-catch-up-ticks", 100.0) : CATCH_UP_SLACK;
        double worst = 0;
        int worstIdx = -1;
        for (int k = 0; k < size; k++) {
            int i = (head + k) % SAMPLES;
            double allowed = (now - sampleSent[i]) / 1_000_000.0 / msPerTick + slack;
            double excess = (ticks - sampleTick[i]) - allowed;
            if (excess > worst) {
                worst = excess;
                worstIdx = i;
            }
        }
        worstExcess = worst;
        if (worst >= config().num("min-excess-ticks", 2.0)) {
            double secs = (now - sampleSent[worstIdx]) / 1.0E9;
            long n = ticks - sampleTick[worstIdx];
            // report the current speed (window of ~2 s), not the average since the window started
            int recent = worstIdx;
            for (int k = size - 1; k >= 0; k--) {
                int i = (head + k) % SAMPLES;
                if (now - sampleSent[i] >= 2_000_000_000L) {
                    recent = i;
                    break;
                }
            }
            double rSecs = Math.max(0.05, (now - sampleSent[recent]) / 1.0E9);
            double speed = (ticks - sampleTick[recent]) / (rSecs * (1000.0 / msPerTick));
            boolean sb = flag("Speed", Math.min(5.0, worst), String.format(Locale.ROOT,
                    "%d ticks in %.2fs (max %.0f) ~%.2fx", n, secs, secs * (1000.0 / msPerTick) + slack, speed));
            // consume the excess so one burst is one flag
            for (int k = 0; k < size; k++) sampleTick[(head + k) % SAMPLES] += (long) Math.ceil(worst);
            if (sb) player.movement().requestSetback();
        }
    }

    /** The server changed the client's tick rate (/tick rate): restart the measurement. */
    public void setTickRate(float tickRate) {
        msPerTick = tickRate <= 0 ? 50.0 : 1000.0 / tickRate;
        size = 0;
        head = 0;
        lastSampleSent = Long.MIN_VALUE;
    }

    /** Respawn / world change: the client may pause for loading screens. */
    public void reset() {
        size = 0;
        head = 0;
        lastSampleSent = Long.MIN_VALUE;
    }

    public long millisSinceTick() { return (System.nanoTime() - lastTickNanos) / 1_000_000L; }

    public double worstExcess() { return worstExcess; }

    /**
     * Selective blink: a vanilla client answers pings on its main thread between ticks, so if it keeps
     * answering at a normal pace for seconds it must also be ticking. A frozen client answers nothing,
     * then everything at once followed by its ticks; a lagging connection delays both equally.
     * <p>
     * "Keeps answering" is the point: a client that froze right after answering one ping answers the next
     * ones three seconds later, all in one burst, and only then ticks. That is one answer, a silence and a
     * burst, not a stream. So the answers have to arrive spread over the whole time, in most quarter
     * seconds of it, before the missing ticks mean anything.
     */
    private void blinkCheck() {
        // a Bedrock client may not answer our pings at all (Geyser does, while the client is paused or frozen)
        if (player.bedrock()) return;
        if (!active() || !player.tickEndMode() || !player.clientLoaded() || player.dead() || player.packGrace()) return;
        long now = System.nanoTime();
        if (firstPongAfterTick < 0) {
            firstPongAfterTick = now;
            lastPongSlot = 0;
            pongSlots = 1;
            return;
        }
        long span = (now - firstPongAfterTick) / 1_000_000L;
        int slot = (int) (span / 250);
        if (slot != lastPongSlot) {
            lastPongSlot = slot;
            pongSlots++;
        }
        if (span > config().num("blink-ms", 2500)) {
            // answered in at least three of every four quarter seconds: the client was running all along
            if (pongSlots * 4 >= (slot + 1) * 3) {
                flag("Blink", 1.0, "answered transactions for " + span + "ms without ticking");
            }
            firstPongAfterTick = now;
            lastPongSlot = 0;
            pongSlots = 1;
        }
    }
}
