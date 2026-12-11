package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Click timing is simulated in milliseconds and quantised to 50 ms client ticks, which is what the server
 * actually observes (vanilla handles clicks in the client tick loop).
 */
class ClickAnalyzerTest {
    private static final long NOW = 1_765_000_000_000L;

    interface Interval {
        double next(Random r, double tempo);
    }

    /** Bursts of clicks separated by pauses; each burst has its own tempo (ms). */
    static List<Long> clicks(Random r, int total, double minTempo, double maxTempo, Interval interval) {
        List<Long> ticks = new ArrayList<>();
        double t = r.nextDouble() * 50;
        while (ticks.size() < total) {
            int burst = 10 + r.nextInt(50);
            double tempo = minTempo + r.nextDouble() * (maxTempo - minTempo);
            for (int i = 0; i < burst && ticks.size() < total; i++) {
                tempo = Math.max(55, Math.min(170, tempo * Math.exp(r.nextGaussian() * 0.03)));
                t += interval.next(r, tempo);
                ticks.add((long) Math.floor(t / 50.0));
            }
            t += 500 + r.nextDouble() * 2500;
        }
        return ticks;
    }

    /** Human: lognormal intervals, tempo drift, occasional double clicks (bounce) and hesitations. */
    static double human(Random r, double tempo) {
        double u = r.nextDouble();
        if (u < 0.03) return 15 + r.nextDouble() * 35;
        double iv = tempo * Math.exp(r.nextGaussian() * 0.25);
        if (u < 0.08) iv += 120 + r.nextDouble() * 220;
        return iv;
    }

    /** A steadier human: smaller spread, rare hesitations, no double clicks. */
    static double steadyHuman(Random r, double tempo) {
        double iv = tempo * Math.exp(r.nextGaussian() * 0.18);
        if (r.nextDouble() < 0.025) iv += 150 + r.nextDouble() * 200;
        return iv;
    }

    private static PlayerCortex feed(List<Long> ticks, String name) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex p = engine.newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        for (long t : ticks) p.onSwing(t);
        return p;
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.AUTO_CLICKER);
    }

    @Test
    void humanClickingIsNotFlagged() {
        for (int seed = 1; seed <= 5; seed++) {
            Random r = new Random(seed);
            PlayerCortex p = feed(clicks(r, 8000, 75, 145, ClickAnalyzerTest::human), "human" + seed);
            System.out.println("[clicks] human seed " + seed + ": p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_CLICKER))
                    + " " + p.explain(Detector.AUTO_CLICKER));
            assertFalse(flagged(p), "human flagged");
            assertTrue(p.pValue(Detector.AUTO_CLICKER) > 1e-3);
        }
    }

    @Test
    void steadyHumanIsNotFlagged() {
        for (int seed = 1; seed <= 5; seed++) {
            Random r = new Random(100 + seed);
            PlayerCortex p = feed(clicks(r, 8000, 80, 140, ClickAnalyzerTest::steadyHuman), "steady" + seed);
            System.out.println("[clicks] steady human seed " + seed + ": p=" + CortexStats.fmtP(p.pValue(Detector.AUTO_CLICKER))
                    + " " + p.explain(Detector.AUTO_CLICKER));
            assertFalse(flagged(p), "steady human flagged");
        }
    }

    @Test
    void constantClickerIsFlagged() {
        Random r = new Random(7);
        PlayerCortex p = feed(clicks(r, 3000, 83.3, 83.4, (rr, tempo) -> 1000.0 / 12), "const");
        System.out.println("[clicks] constant 12cps: " + p.explain(Detector.AUTO_CLICKER));
        assertTrue(flagged(p), "constant clicker not flagged, p=" + p.pValue(Detector.AUTO_CLICKER));
    }

    @Test
    void constantClickersAtOtherRatesAreFlagged() {
        // fixed-period clocks at 8, 10, 14 and 16.7 cps (tick-quantised phase patterns differ per rate)
        double[] periods = {125, 100, 1000.0 / 14, 60};
        for (int i = 0; i < periods.length; i++) {
            double period = periods[i];
            Random r = new Random(20 + i);
            PlayerCortex p = feed(clicks(r, 3000, period, period, (rr, tempo) -> period), "const" + i);
            System.out.println("[clicks] constant " + CortexStats.f1(1000 / period) + "cps: " + p.explain(Detector.AUTO_CLICKER));
            assertTrue(flagged(p), "constant clicker " + period + "ms not flagged, p=" + p.pValue(Detector.AUTO_CLICKER));
        }
    }

    /**
     * Independent random delays (uniform or gaussian jitter) are not judged by tempo statistics alone: a
     * perfectly steady human produces the same tick-quantised picture, so flagging it would risk false flags.
     */
    @Test
    void steadyIidClickingIsNotFlaggedOnTempoAlone() {
        Random r = new Random(8);
        PlayerCortex p = feed(clicks(r, 3000, 100, 100, (rr, tempo) -> tempo * Math.exp(rr.nextGaussian() * 0.15)), "iid");
        assertFalse(flagged(p), "steady i.i.d. clicking flagged");
    }
}
