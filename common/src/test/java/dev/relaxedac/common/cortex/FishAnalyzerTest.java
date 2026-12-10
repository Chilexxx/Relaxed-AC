package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FishAnalyzerTest {
    private static final long NOW = 1_765_000_000_000L;
    private static final long MS = 1_000_000L;

    interface Reaction {
        double ms(Random r);
    }

    /**
     * Simulates fishing as the server sees it: bite at the server, client learns after rtt/2, reacts,
     * reel packet arrives rtt/2 later.
     */
    private static PlayerCortex fish(String name, int catches, long seed, Reaction reaction, Reaction recast, Reaction rtt) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex p = engine.newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        Random r = new Random(seed);
        long t = 1_000 * MS;
        for (int i = 0; i < catches; i++) {
            p.onFishCast(t);
            t += (long) ((5_000 + r.nextDouble() * 25_000) * MS);
            p.onFishBite(t);
            double ping = rtt.ms(r);
            t += (long) ((reaction.ms(r) + ping) * MS);
            p.onFishReel(t, (int) Math.round(ping));
            t += (long) (recast.ms(r) * MS);
        }
        return p;
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.AUTO_FISH);
    }

    @Test
    void humanFisherIsNotFlagged() {
        for (int seed = 1; seed <= 5; seed++) {
            PlayerCortex p = fish("human" + seed, 400, seed,
                    r -> 330 * Math.exp(r.nextGaussian() * 0.3),
                    r -> 900 * Math.exp(r.nextGaussian() * 0.5),
                    r -> 40 + r.nextInt(60));
            System.out.println("[fish] human: p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_FISH)) + " " + p.explain(Detector.AUTO_FISH));
            assertFalse(flagged(p));
            assertTrue(p.pValue(Detector.AUTO_FISH) > 1e-3);
        }
    }

    @Test
    void constantReactionBotIsFlagged() {
        PlayerCortex p = fish("bot", 200, 3,
                r -> 150 + r.nextGaussian() * 3,
                r -> 400 + r.nextGaussian() * 3,
                r -> 50 + r.nextGaussian() * 2);
        System.out.println("[fish] constant bot: " + p.explain(Detector.AUTO_FISH));
        assertTrue(flagged(p), "p=" + p.pValue(Detector.AUTO_FISH));
    }

    @Test
    void instantReactionBotIsFlagged() {
        PlayerCortex p = fish("instant", 120, 4,
                r -> r.nextDouble() * 30,
                r -> 600 * Math.exp(r.nextGaussian() * 0.5),
                r -> 30 + r.nextInt(80));
        System.out.println("[fish] instant bot: " + p.explain(Detector.AUTO_FISH));
        assertTrue(flagged(p), "p=" + p.pValue(Detector.AUTO_FISH));
    }
}
