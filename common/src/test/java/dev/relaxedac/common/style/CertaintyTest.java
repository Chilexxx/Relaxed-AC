package dev.relaxedac.common.style;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CertaintyTest {
    @Test
    void oneNumberForEveryCheck() {
        assertEquals(0, Certainty.percent("Simulation", "Speed", 0));
        assertEquals("maybe", Certainty.word(Certainty.percent("Simulation", "Speed", 1)));
        assertEquals("CHEAT", Certainty.word(Certainty.percent("simulation", "Speed", 12)));
        assertEquals("CHEAT", Certainty.word(Certainty.percent("cortex", "AutoFish", 1)));
        assertEquals("maybe", Certainty.word(Certainty.percent("badpackets", "NoReminder", 2)));
        assertEquals(99, Certainty.percent("vehicle", "Fly", 568));
        int last = 0;
        for (double vl = 0.5; vl < 40; vl += 0.5) {
            int p = Certainty.percent("reach", null, vl);
            assertTrue(p >= last);
            last = p;
        }
    }
}
