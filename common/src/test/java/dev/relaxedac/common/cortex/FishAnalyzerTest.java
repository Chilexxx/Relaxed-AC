package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    /** Mouse turn after a catch: rows {ticks after the reel, yaw delta, pitch delta}; may be empty. */
    interface AfterCatch {
        double[][] turn(Random r);
    }

    /** Mouse while waiting for a bite: a turn starting this tick (rows {offset, yaw, pitch}), or null. */
    interface Idle {
        double[][] start(Random r);
    }

    private static final double STEP = 0.1076; // mouse-sensitivity grid of the recorded player

    private static double grid(double v) {
        return Math.rint(v / STEP) * STEP;
    }

    /** A smooth hand turn of {@code yaw}/{@code pitch} degrees over {@code ticks} ticks starting at {@code at}. */
    private static double[][] smooth(int at, int ticks, double yaw, double pitch) {
        double[][] rows = new double[ticks][];
        double doneY = 0, doneP = 0, sum = 0;
        for (int i = 0; i < ticks; i++) sum += Math.sin(Math.PI * (i + 0.5) / ticks);
        double accY = 0, accP = 0;
        for (int i = 0; i < ticks; i++) {
            double w = Math.sin(Math.PI * (i + 0.5) / ticks) / sum;
            accY += yaw * w;
            accP += pitch * w;
            double dy = grid(accY - doneY), dp = grid(accP - doneP);
            doneY += dy;
            doneP += dp;
            rows[i] = new double[]{at + i, dy, dp};
        }
        return rows;
    }

    /**
     * Fishing tick by tick (50 ms client ticks) with the rotation sent every tick: cast, wait for the bite, human
     * reaction, reel, recast; the mouse follows {@code afterCatch} after every reel and {@code idle} in between.
     */
    private static PlayerCortex fishTicks(String name, int catches, long seed, AfterCatch afterCatch, Idle idle) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex p = engine.newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        Random r = new Random(seed);
        java.util.Map<Long, double[]> planned = new java.util.HashMap<>();
        long[] tick = {0};
        float[] look = {47.88f, 32.15f};
        Runnable step = () -> {
            long t = ++tick[0];
            double[][] idleTurn = idle.start(r);
            if (idleTurn != null) plan(planned, t, idleTurn);
            double[] d = planned.remove(t);
            if (d != null) {
                look[0] += (float) d[0];
                look[1] = (float) Math.max(-90, Math.min(90, look[1] + d[1]));
            }
            p.onRotation(t, look[0], look[1], t == 1 ? PlayerCortex.FORCED : 0);
        };
        step.run();
        for (int i = 0; i < catches; i++) {
            p.onFishCast(NOW + tick[0] * 50 * MS);
            for (int w = 100 + r.nextInt(500); w > 0; w--) step.run();
            long bite = NOW + tick[0] * 50 * MS;
            p.onFishBite(bite);
            double ping = 40 + r.nextInt(60);
            double reactMs = 330 * Math.exp(r.nextGaussian() * 0.3) + ping;
            for (int w = (int) Math.ceil(reactMs / 50); w > 0; w--) step.run();
            p.onFishReel(bite + (long) (reactMs * MS), (int) ping);
            plan(planned, tick[0] + 1, afterCatch.turn(r));
            for (int w = (int) Math.round(900 * Math.exp(r.nextGaussian() * 0.5) / 50); w > 0; w--) step.run();
        }
        for (int w = 0; w < 60; w++) step.run();
        return p;
    }

    private static void plan(java.util.Map<Long, double[]> planned, long from, double[][] rows) {
        for (double[] row : rows) {
            planned.merge(from + (long) row[0], new double[]{row[1], row[2]}, (a, b) -> new double[]{a[0] + b[0], a[1] + b[1]});
        }
    }

    /** The recorded client: after about every fourth catch 5..15° of yaw, a 6-tick bell on the grid; the pitch may wobble a step and back. */
    private static double[][] antiAfkNudge(Random r) {
        if (r.nextInt(4) != 0) return NONE;
        double[] bell = {0.09, 0.27, 0.31, 0.19, 0.09, 0.05};
        int at = 2 + r.nextInt(8);
        double total = 5 + r.nextDouble() * 10;
        double[][] rows = new double[bell.length][];
        for (int i = 0; i < bell.length; i++) {
            rows[i] = new double[]{at + i, Math.max(STEP, grid(total * bell[i] + r.nextGaussian() * 0.1)), 0};
        }
        if (r.nextBoolean()) {
            rows[1][2] = STEP;
            rows[4][2] = -STEP;
        }
        return rows;
    }

    private static final double[][] NONE = new double[0][];

    private static long turnTrials(PlayerCortex p) {
        BernoulliEvidence b = p.profile().bernoulli(FishAnalyzer.TURN);
        return b == null ? 0 : b.trials();
    }

    @Test
    void levelNudgesWhileFishingAreFlagged() {
        PlayerCortex p = fishTicks("nudger", 100, 7, FishAnalyzerTest::antiAfkNudge, r -> null);
        System.out.println("[fish] anti-AFK nudge bot: p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_FISH)) + " "
                + p.explain(Detector.AUTO_FISH));
        assertTrue(flagged(p), "p=" + p.pValue(Detector.AUTO_FISH));
        assertTrue(p.explain(Detector.AUTO_FISH).contains(FishAnalyzer.TURN));
    }

    @Test
    void humansMovingTheMouseWhileFishingAreNotFlagged() {
        for (int seed = 1; seed <= 6; seed++) {
            // fidgets in all directions now and then, and looks around after half the catches
            PlayerCortex fidget = fishTicks("fidget" + seed, 400, seed,
                    r -> r.nextDouble() < 0.5 ? smooth(r.nextInt(30), 2 + r.nextInt(13), r.nextGaussian() * 6,
                            r.nextGaussian() * 3) : NONE,
                    r -> r.nextDouble() < 0.003 ? smooth(0, 2 + r.nextInt(11), r.nextGaussian() * 5,
                            r.nextGaussian() * 2) : null);
            // habitually re-aims a little to the right after most catches, by hand (size and duration vary)
            PlayerCortex habit = fishTicks("habit" + seed, 400, 100 + seed,
                    r -> r.nextDouble() < 0.7 ? smooth(1 + r.nextInt(15), 3 + r.nextInt(10),
                            5 * Math.exp(r.nextGaussian() * 0.4), r.nextGaussian() * 0.8) : NONE,
                    r -> r.nextDouble() < 0.001 ? smooth(0, 2 + r.nextInt(11), r.nextGaussian() * 5,
                            r.nextGaussian() * 2) : null);
            for (PlayerCortex p : new PlayerCortex[]{fidget, habit}) {
                System.out.println("[fish] mouse human: p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_FISH)) + " "
                        + p.explain(Detector.AUTO_FISH));
                assertFalse(flagged(p));
                assertTrue(p.pValue(Detector.AUTO_FISH) > 1e-3);
            }
        }
    }

    @Test
    void afkHumanWhoNeverMovesTheMouseIsNotFlagged() {
        PlayerCortex p = fishTicks("afk", 400, 11, r -> NONE, r -> null);
        System.out.println("[fish] AFK human: " + p.explain(Detector.AUTO_FISH));
        assertFalse(flagged(p));
        assertEquals(0, turnTrials(p));
        assertTrue(p.pValue(Detector.AUTO_FISH) > 1e-3);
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
