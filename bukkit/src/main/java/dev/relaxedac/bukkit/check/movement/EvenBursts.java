package dev.relaxedac.bukkit.check.movement;

/**
 * Fake lag: a program holds all moves back and lets them go together, again and again. A bad connection does that
 * too, but never with the same pause and the same number of moves every time, and some moves always get through in
 * between. So only a long row of equal bursts with nothing between them counts.
 */
public final class EvenBursts {
    private static final long MS = 1_000_000L, PAUSE = 600 * MS, TOGETHER = 120 * MS, EVEN = 70 * MS;
    private static final int ROW = 7;

    private long start = Long.MIN_VALUE, prevGap, last;
    private int moves, prevMoves, row;

    /** One move arrived. True when it ends a row of equal bursts. */
    public boolean move(long now) {
        if (start == Long.MIN_VALUE) {
            begin(now);
            return false;
        }
        long pause = now - last;
        last = now;
        if (pause < PAUSE) {
            moves++;
            if (now - start > TOGETHER) row = 0; // moves that came on their own: this connection delivers normally
            return false;
        }
        // a burst is over and the next one begins
        long gap = now - start;
        boolean same = moves >= 8 && Math.abs(gap - prevGap) <= EVEN && Math.abs(moves - prevMoves) <= 2;
        row = same ? row + 1 : 0;
        prevGap = gap;
        prevMoves = moves;
        begin(now);
        if (row < ROW) return false;
        row = ROW - 2;
        return true;
    }

    private void begin(long now) {
        start = last = now;
        moves = 1;
    }
}
