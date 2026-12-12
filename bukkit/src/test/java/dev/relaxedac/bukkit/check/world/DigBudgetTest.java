package dev.relaxedac.bukkit.check.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DigBudgetTest {
    private static final long TICK = 50_000_000L;

    @Test
    void sweepingWithHiccupsIsFine() {
        DigBudget b = new DigBudget();
        long now = 0;
        for (int round = 0; round < 200; round++) {
            for (int i = 0; i < 12; i++) assertTrue(b.start(now += TICK, 2)); // one block a tick
            now += 8 * TICK; // nothing arrives, then eight ticks at once
            for (int i = 0; i < 8; i++) assertTrue(b.start(now, 2));
        }
    }

    @Test
    void nukerRunsOut() {
        for (int perTick : new int[]{3, 5, 20}) {
            DigBudget b = new DigBudget();
            int denied = 0, ticks = 0;
            while (denied == 0 && ticks < 40) {
                ticks++;
                for (int i = 0; i < perTick; i++) if (!b.start(ticks * TICK, 2)) denied++;
            }
            assertTrue(denied > 0 && ticks <= 25, perTick + " blocks a tick: " + ticks + " ticks");
        }
    }
}
