package dev.relaxedac.bukkit.perm;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AllowancesTest {
    private static Allowances of(Behaviour... bs) {
        long mask = 0;
        for (Behaviour b : bs) mask |= Allowances.bit(b);
        return new Allowances(false, mask, Set.of(), false);
    }

    @Test
    void everyFlagMapsToTheBehaviourStaffWouldExpect() {
        assertEquals(Behaviour.FLY, Behaviour.of("simulation", "Fly"));
        assertEquals(Behaviour.FLY, Behaviour.of("simulation", "FastFall"));
        assertEquals(Behaviour.FLY, Behaviour.of("envelope", "Gravity"));
        assertEquals(Behaviour.FLY, Behaviour.of("badpackets", "Fly"));
        assertEquals(Behaviour.SPEED, Behaviour.of("simulation", "Speed"));
        assertEquals(Behaviour.STEP, Behaviour.of("simulation", "Step"));
        assertEquals(Behaviour.KNOCKBACK, Behaviour.of("simulation", "Velocity"));
        assertEquals(Behaviour.NOSLOW, Behaviour.of("simulation", "NoSlow"));
        assertEquals(Behaviour.NOFALL, Behaviour.of("groundspoof", "NoFall"));
        assertEquals(Behaviour.CRITICALS, Behaviour.of("groundspoof", "Criticals"));
        assertEquals(Behaviour.TIMER, Behaviour.of("timer", "Blink"));
        assertEquals(Behaviour.VEHICLE, Behaviour.of("vehicle", "Fly"));
        assertEquals(Behaviour.REACH, Behaviour.of("reach", "Range"));
        assertEquals(Behaviour.REACH, Behaviour.of("wallhit", "Block"));
        assertEquals(Behaviour.KILLAURA, Behaviour.of("multiaura", "Targets"));
        assertEquals(Behaviour.FASTBREAK, Behaviour.of("fastbreak", "Progress"));
        assertEquals(Behaviour.NUKER, Behaviour.of("nuker", "Multi"));
        assertEquals(Behaviour.BUILD, Behaviour.of("place", "WhileBreaking"));
        assertEquals(Behaviour.INVENTORY, Behaviour.of("inventory", "X-Carry"));
        assertEquals(Behaviour.PACKETS, Behaviour.of("badpackets", "PingSpoof"));
        assertEquals(Behaviour.XRAY, Behaviour.of("cortex", "Xray"));
        assertEquals(Behaviour.AUTOCLICKER, Behaviour.of("cortex", "AutoClicker"));
        assertEquals(Behaviour.AUTOFISH, Behaviour.of("cortex", "AutoFish"));
        assertEquals(Behaviour.FREECAM, Behaviour.of("cortex", "Freecam"));
        assertEquals(Behaviour.EDGEJUMP, Behaviour.of("cortex", "EdgeJump"));
        assertEquals(Behaviour.BOT, Behaviour.of("cortex", "Bot"));
    }

    @Test
    void flyAllowsOnlyFlying() {
        Allowances a = of(Behaviour.FLY);
        assertTrue(a.allows("simulation", "Fly"));
        assertTrue(a.allows("badpackets", "Fly"));
        assertFalse(a.allows("simulation", "Speed"));
        assertFalse(a.allows("reach", "Range"));
        assertFalse(a.allows("badpackets", "PingSpoof"));
    }

    @Test
    void groupsCoverTheirMembers() {
        Allowances m = of(Behaviour.MOVEMENT);
        assertTrue(m.allows("simulation", "Fly"));
        assertTrue(m.allows("simulation", "Speed"));
        assertTrue(m.allows("timer", "Speed"));
        assertTrue(m.allows("vehicle", "Fly"));
        assertFalse(m.allows("reach", "Range"));
        Allowances c = of(Behaviour.COMBAT);
        assertTrue(c.allows("reach", "Range"));
        assertTrue(c.allows("cortex", "Aim"));
        assertFalse(c.allows("cortex", "Xray"));
    }

    @Test
    void checkBypassAndAll() {
        Allowances a = new Allowances(false, 0L, Set.of("reach"), false);
        assertTrue(a.allows("reach", "Range"));
        assertFalse(a.allows("hitbox", "Range"));
        assertTrue(a.bypasses("reach"));
        Allowances all = new Allowances(true, 0L, Set.of(), false);
        assertTrue(all.allows("simulation", "Speed"));
        assertTrue(all.bypasses("anything"));
        assertTrue(Allowances.NONE.none());
        assertFalse(Allowances.NONE.allows("simulation", "Fly"));
    }
}
