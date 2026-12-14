package dev.relaxedac.bukkit.replay;

/**
 * The last {@link #CAP} ticks of one player (where it was, where it looked, what it did), kept in memory in a ring
 * that is overwritten all the time. Nothing is written anywhere until the player flags: then {@link ReplayStore}
 * copies the frames around the flag out of it. About 15 KB per online player, no allocation per tick.
 * <p>
 * Written by the player's Netty thread once a tick, copied out by the replay thread: both under this object's lock
 * (held for a few array writes, never contended for longer).
 */
public final class ReplayRecorder {
    /** 30 seconds of ticks. */
    public static final int CAP = 600;

    public static final int GROUND = 1, SNEAK = 2, SPRINT = 4, SWING = 8, ATTACK = 16, DIG = 32, PLACE = 64, USE = 128;

    private final double[] x = new double[CAP], y = new double[CAP], z = new double[CAP];
    private final float[] yaw = new float[CAP], pitch = new float[CAP];
    private final short[] bits = new short[CAP];
    private final String[] held = new String[CAP];
    private final long[] time = new long[CAP];
    private long total;

    /** One client tick. {@code item}: the id of what is in the main hand ("minecraft:air" for nothing). */
    public synchronized void record(double px, double py, double pz, float pyaw, float ppitch, int pbits, String item, long millis) {
        int i = (int) (total % CAP);
        x[i] = px;
        y[i] = py;
        z[i] = pz;
        yaw[i] = pyaw;
        pitch[i] = ppitch;
        bits[i] = (short) pbits;
        held[i] = item;
        time[i] = millis;
        total++;
    }

    /** How many ticks were recorded so far (a running count: a flag remembers it to find its own tick later). */
    public synchronized long total() { return total; }

    /** The frames recorded since tick {@code from} (counted like {@link #total()}), as much of them as the ring still has. */
    public synchronized Frames copySince(long from) {
        long first = Math.max(from, Math.max(0, total - CAP));
        int n = (int) Math.max(0, total - first);
        Frames f = new Frames(n, first);
        for (int k = 0; k < n; k++) {
            int i = (int) ((first + k) % CAP);
            f.x[k] = x[i];
            f.y[k] = y[i];
            f.z[k] = z[i];
            f.yaw[k] = yaw[i];
            f.pitch[k] = pitch[i];
            f.bits[k] = bits[i];
            f.held[k] = held[i];
            f.time[k] = time[i];
        }
        return f;
    }

    /** A copied stretch of frames. {@code first}: the running tick count of frame 0. */
    public static final class Frames {
        public final int n;
        public final long first;
        public final double[] x, y, z;
        public final float[] yaw, pitch;
        public final short[] bits;
        public final String[] held;
        public final long[] time;

        public Frames(int n, long first) {
            this.n = n;
            this.first = first;
            x = new double[n];
            y = new double[n];
            z = new double[n];
            yaw = new float[n];
            pitch = new float[n];
            bits = new short[n];
            held = new String[n];
            time = new long[n];
        }
    }
}
