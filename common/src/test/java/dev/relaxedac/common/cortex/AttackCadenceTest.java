package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Attacks timed by the weapon cooldown clock (aura) against a person timing hits by eye. */
class AttackCadenceTest {
    private static final long NOW = 1_765_000_000_000L;

    private static PlayerCortex player(String name) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        return engine.newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
    }

    private static void attack(PlayerCortex p, long tick) {
        p.onSwing(tick);
        p.onAttack(tick, 7, 0.0F, 0.0F, 2.5, true);
    }

    @Test
    void clockTimedAttacksAreFlagged() {
        PlayerCortex p = player("aura");
        long t = 100;
        for (int fight = 0; fight < 7; fight++) {
            t += 25 + fight * 5; // the first hit of each fight comes after a longer gap
            for (int i = 0; i < 12; i++) attack(p, t += 12);
            t += 30;
        }
        System.out.println("[cadence] aura: p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_CLICKER)) + " " + p.explain(Detector.AUTO_CLICKER));
        assertTrue(p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.AUTO_CLICKER), "aura not flagged");
    }

    @Test
    void personTimingHitsIsNotFlagged() {
        for (int seed = 1; seed <= 20; seed++) {
            Random r = new Random(seed);
            PlayerCortex p = player("human" + seed);
            long t = 100;
            for (int fight = 0; fight < 60; fight++) {
                int hits = 5 + r.nextInt(20);
                // a careful player waits for the cooldown: 12.5 ticks plus a reaction delay of 0-4 ticks,
                // sometimes a late or an early click
                for (int i = 0; i < hits; i++) {
                    double gap = 13 + Math.abs(r.nextGaussian()) * (seed <= 10 ? 1.6 : 0.8); // 11-20: very steady
                    if (r.nextDouble() < 0.08) gap += 3 + r.nextInt(10);
                    attack(p, t += Math.round(gap));
                }
                t += 100 + r.nextInt(400);
            }
            System.out.println("[cadence] human " + seed + ": p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_CLICKER)) + " " + p.explain(Detector.AUTO_CLICKER));
            assertFalse(p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.AUTO_CLICKER), "human flagged");
        }
    }
}
