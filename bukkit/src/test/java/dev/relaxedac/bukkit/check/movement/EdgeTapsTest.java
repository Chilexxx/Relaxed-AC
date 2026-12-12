package dev.relaxedac.bukkit.check.movement;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class EdgeTapsTest {
    @Test
    void program() {
        EdgeTaps e = new EdgeTaps();
        int hits = 0;
        for (int i = 0; i < 12; i++) if (e.jump(i % 3, true)) hits++;
        assertEquals(8, hits);
    }

    @Test
    void fingersAndAutoJump() {
        EdgeTaps auto = new EdgeTaps();
        for (int i = 0; i < 500; i++) assertFalse(auto.jump(3, true));
        int flagged = 0;
        for (int seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            EdgeTaps hand = new EdgeTaps();
            boolean any = false;
            // a quick tapper: one press in seven lasts a single tick
            for (int i = 0; i < 300; i++) any |= hand.jump(r.nextInt(4), r.nextInt(7) == 0);
            if (any) flagged++;
        }
        assertTrue(flagged <= 3, flagged + " of 300");
    }
}
