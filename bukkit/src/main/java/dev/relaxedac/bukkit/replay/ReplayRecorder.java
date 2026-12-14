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
    /** 30 seconds of ticks: a clip that runs longer is copied out of it piece by piece while it is made. */
    public static final int CAP = 600;

    public static final int GROUND = 1, SNEAK = 2, SPRINT = 4, SWING = 8, ATTACK = 16, DIG = 32, PLACE = 64, USE = 128, USING = 256;

    private final double[] x = new double[CAP], y = new double[CAP], z = new double[CAP];
    private final float[] yaw = new float[CAP], pitch = new float[CAP];
    private final short[] bits = new short[CAP];
    private final String[] held = new String[CAP];
    /** Off hand, head, chest, legs, feet: one shared array as long as nothing changes (so no copy per tick). */
    private final String[][] equip = new String[CAP][];
    private final long[] time = new long[CAP];
    private long total;

    /** What the player changed in the world (placed / broke a block, dropped an item), so a replay can show it too. */
    public static final int EV_PLACE = 1, EV_BREAK = 2, EV_DROP = 3, EV_DIG = 4, EV_ABORT = 5;
    private static final int EV_CAP = 512;
    private final long[] evTick = new long[EV_CAP];
    private final byte[] evKind = new byte[EV_CAP];
    private final int[] evX = new int[EV_CAP], evY = new int[EV_CAP], evZ = new int[EV_CAP];
    private final String[] evNow = new String[EV_CAP], evBefore = new String[EV_CAP];
    private long evTotal;

    /** One world change at the tick being recorded now. Blocks: {@code now}/{@code before} are block data strings; a drop: {@code now} is the item id. */
    public synchronized void event(int kind, int bx, int by, int bz, String now, String before) {
        eventLater(0, kind, bx, by, bz, now, before);
    }

    /** A world change {@code ticks} after the tick being recorded now (a break the server undoes shows for a moment). */
    public synchronized void eventLater(int ticks, int kind, int bx, int by, int bz, String now, String before) {
        int i = (int) (evTotal % EV_CAP);
        evTick[i] = Math.max(0, total - 1) + Math.max(0, ticks);
        evKind[i] = (byte) kind;
        evX[i] = bx;
        evY[i] = by;
        evZ[i] = bz;
        evNow[i] = now;
        evBefore[i] = before == null ? "" : before;
        evTotal++;
    }

    /** A world change, {@code frame} counted from the start of the copied frames. */
    public record Event(int frame, int kind, int x, int y, int z, String now, String before) {}

    /** One client tick. {@code item}: the id of what is in the main hand ("minecraft:air" for nothing). */
    public synchronized void record(double px, double py, double pz, float pyaw, float ppitch, int pbits, String item, String[] gear, long millis) {
        int i = (int) (total % CAP);
        x[i] = px;
        y[i] = py;
        z[i] = pz;
        yaw[i] = pyaw;
        pitch[i] = ppitch;
        bits[i] = (short) pbits;
        held[i] = item;
        equip[i] = gear;
        time[i] = millis;
        total++;
    }

    /** Running tick count up to which this player's frames are in a saved clip: the next clip starts there at the earliest. */
    public volatile long clippedUntil;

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
            f.equip[k] = equip[i];
            f.time[k] = time[i];
        }
        for (long e = Math.max(0, evTotal - EV_CAP); e < evTotal; e++) {
            int i = (int) (e % EV_CAP);
            if (evTick[i] >= first && evTick[i] < first + n) {
                f.events.add(new Event((int) (evTick[i] - first), evKind[i], evX[i], evY[i], evZ[i], evNow[i], evBefore[i]));
            }
        }
        f.events.sort(java.util.Comparator.comparingInt(Event::frame)); // (an undone break is recorded ahead of its tick)
        return f;
    }

    /** A copied stretch of frames. {@code first}: the running tick count of frame 0. */
    // (slice: frames a..b-1 as their own stretch, without the world events)
    public static final class Frames {
        public final int n;
        public final long first;
        public final double[] x, y, z;
        public final float[] yaw, pitch;
        public final short[] bits;
        public final String[] held;
        public final String[][] equip;
        public final long[] time;
        public final java.util.List<Event> events = new java.util.ArrayList<>();

        public Frames slice(int a, int b) {
            Frames s = new Frames(b - a, first + a);
            System.arraycopy(x, a, s.x, 0, s.n);
            System.arraycopy(y, a, s.y, 0, s.n);
            System.arraycopy(z, a, s.z, 0, s.n);
            System.arraycopy(yaw, a, s.yaw, 0, s.n);
            System.arraycopy(pitch, a, s.pitch, 0, s.n);
            System.arraycopy(bits, a, s.bits, 0, s.n);
            System.arraycopy(held, a, s.held, 0, s.n);
            System.arraycopy(equip, a, s.equip, 0, s.n);
            System.arraycopy(time, a, s.time, 0, s.n);
            return s;
        }

        /**
         * Stretches copied one after the other ({@code first} of each where the one before ended) as one, up to
         * running tick {@code until} (not included), with their world events.
         */
        public static Frames join(java.util.List<Frames> parts, long until) {
            int n = 0;
            for (Frames f : parts) n += (int) Math.max(0, Math.min(f.n, until - f.first));
            Frames out = new Frames(n, parts.isEmpty() ? 0 : parts.get(0).first);
            int at = 0;
            for (Frames f : parts) {
                int k = (int) Math.max(0, Math.min(f.n, until - f.first));
                if (k == 0) break;
                System.arraycopy(f.x, 0, out.x, at, k);
                System.arraycopy(f.y, 0, out.y, at, k);
                System.arraycopy(f.z, 0, out.z, at, k);
                System.arraycopy(f.yaw, 0, out.yaw, at, k);
                System.arraycopy(f.pitch, 0, out.pitch, at, k);
                System.arraycopy(f.bits, 0, out.bits, at, k);
                System.arraycopy(f.held, 0, out.held, at, k);
                System.arraycopy(f.equip, 0, out.equip, at, k);
                System.arraycopy(f.time, 0, out.time, at, k);
                for (Event e : f.events) {
                    if (e.frame() < k) out.events.add(new Event(e.frame() + at, e.kind(), e.x(), e.y(), e.z(), e.now(), e.before()));
                }
                at += k;
            }
            return out;
        }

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
            equip = new String[n][];
            time = new long[n];
        }
    }
}
