package dev.relaxedac.bukkit.check.combat;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ClickRateTest {
    @Test
    void programAndFingers() {
        ClickRate program = new ClickRate();
        int flags = 0;
        for (int t = 0; t < 600; t++) if (t % 25 > 4 && program.hitAt(t * 50 + 7 + Math.sin(t * 7.3) * 20)) flags++;
        assertTrue(flags > 3, flags + " flags");
        for (int seed = 0; seed < 200; seed++) {
            Random r = new Random(seed);
            ClickRate fingers = new ClickRate();
            double ms = 0, pace = 56 + r.nextInt(80); // up to 18 clicks a second
            for (int i = 0; i < 2000; i++) {
                ms += pace * (1 + r.nextGaussian() * 0.15);
                assertFalse(fingers.hitAt(Math.ceil(ms / 50) * 50 + r.nextInt(8)), "pace " + pace);
            }
        }
    }
}
