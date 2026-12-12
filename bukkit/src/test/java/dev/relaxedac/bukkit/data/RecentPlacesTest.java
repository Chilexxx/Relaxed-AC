package dev.relaxedac.bukkit.data;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RecentPlacesTest {
    @Test
    void blockPlacedJustBeforeLanding() {
        RecentPlaces r = new RecentPlaces();
        r.note(10, 64, -5, 100);
        assertTrue(r.standsOn(10.5, 65.0, -4.5, 0.3, 102));
        assertTrue(r.standsOn(11.2, 65.0, -4.5, 0.3, 103)); // on its edge
        assertFalse(r.standsOn(11.4, 65.0, -4.5, 0.3, 103)); // past it
        assertFalse(r.standsOn(10.5, 65.4, -4.5, 0.3, 103)); // above it
        assertFalse(r.standsOn(10.5, 65.0, -4.5, 0.3, 113)); // long ago
    }

    @Test
    void clicksThatNeverBecomeABlockRunOut() {
        RecentPlaces r = new RecentPlaces();
        int stood = 0;
        for (int t = 1; t <= 200; t++) {
            r.note(0, 64, 0, t);
            if (r.standsOn(0.5, 65, 0.5, 0.3, t)) stood++;
        }
        assertTrue(stood <= 33, "stood " + stood + " ticks on nothing");
    }
}
