package dev.relaxedac.bukkit.check.movement;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class EvenBurstsTest {
    private static final long MS = 1_000_000L;

    @Test
    void fakeLag() {
        EvenBursts b = new EvenBursts();
        int flags = 0;
        for (int i = 0; i < 20; i++) for (int k = 0; k < 24; k++) if (b.move(i * 1250 * MS + k * MS)) flags++;
        assertTrue(flags >= 3, flags + " flags");
    }

    @Test
    void normalPlayAndBadConnections() {
        for (int seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            EvenBursts b = new EvenBursts();
            int stall = 100 + r.nextInt(1500); // how long this connection hangs at most
            long free = 0, t = 0, arrived = 0;
            for (int i = 0; i < 12000; i++) {
                t += 50 * MS;
                if (t > free && r.nextInt(30) == 0) free = t + r.nextInt(stall) * MS;
                arrived = Math.max(arrived + MS / 10, Math.max(t, free));
                assertFalse(b.move(arrived), "seed " + seed);
            }
        }
    }

    @Test
    void wifiThatLooksForNetworksEverySoOften() {
        EvenBursts b = new EvenBursts(); // hangs 0.8 s out of every 1.5 s, like clockwork
        for (int i = 0; i < 6000; i++) {
            long t = i * 50L, hang = t / 1500 * 1500 + 800;
            assertFalse(b.move(Math.max(t, hang) * MS + i));
        }
    }
}
