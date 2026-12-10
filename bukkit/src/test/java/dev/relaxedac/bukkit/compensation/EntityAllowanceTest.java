package dev.relaxedac.bukkit.compensation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityAllowanceTest {
    private static final double EPS = 1.0E-12;

    @Test
    void beingStoppedOrHeldUpCostsNothing() {
        // walked into something: no movement instead of the predicted 0.2
        assertEquals(0.0, EntityAllowance.gain(0, 0, 0, 0.2, 0, 0), EPS);
        // partly stopped, and standing on something instead of falling
        assertEquals(0.0, EntityAllowance.gain(0.1, 0, -0.05, 0.2, -0.4, -0.1), EPS);
        // exactly the prediction
        assertEquals(0.0, EntityAllowance.gain(0.2, -0.4, -0.1, 0.2, -0.4, -0.1), EPS);
    }

    @Test
    void movingFurtherThanPredictedIsCounted() {
        assertEquals(0.3, EntityAllowance.gain(0.5, 0, 0, 0.2, 0, 0), EPS);       // faster
        assertEquals(0.1, EntityAllowance.gain(-0.1, 0, 0, 0.2, 0, 0), EPS);      // the other way
        assertEquals(0.3, EntityAllowance.gain(0, 0.3, 0, 0, -0.4, 0), EPS);      // rising while predicted to fall
        assertEquals(0.5, EntityAllowance.gain(0, -0.9, 0, 0, -0.4, 0), EPS);     // falling faster
        assertEquals(0.6, EntityAllowance.gain(0.4, 0.2, -0.3, 0.2, 0, -0.1), EPS); // summed over the axes
    }

    @Test
    void aStepOrAJumpFitsButFlyingDoesNot() {
        EntityAllowance a = new EntityAllowance();
        assertTrue(a.take(0.6));  // stepped up onto a boat
        assertTrue(a.take(0.42)); // jumped off it
        for (int t = 0; t < 40; t++) a.tick();
        assertTrue(a.take(0.6));

        // rising 0.3 a tick next to an entity: stopped within a few ticks, however long it goes on
        EntityAllowance fly = new EntityAllowance();
        int accepted = 0;
        for (int t = 0; t < 200; t++) {
            fly.tick();
            if (fly.take(0.3)) accepted++;
        }
        assertTrue(accepted < 70, "accepted " + accepted + " of 200 flying ticks");
        assertFalse(new EntityAllowance().take(2.5)); // more than the whole budget in one tick
    }

    @Test
    void theBudgetRefills() {
        EntityAllowance a = new EntityAllowance();
        assertTrue(a.take(2.0));
        assertFalse(a.take(0.2));
        for (int t = 0; t < 3; t++) a.tick();
        assertTrue(a.take(0.2));
    }
}
