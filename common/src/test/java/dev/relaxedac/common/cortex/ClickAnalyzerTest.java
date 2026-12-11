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

    /**
     * Two-finger butterfly clicker with a drifting tempo (Ornstein-Uhlenbeck, tau 1.5 s), a short and a long
     * gap per finger pair and 8% timing noise: built to look human, but its tempo is far more even than people.
     */
    static List<Long> butterfly(Random rnd, int total, double lo, double hi) {
        List<Long> ticks = new ArrayList<>();
        double tempo = 0, fatigue = 0, pairSplit = 0.4, now = rnd.nextDouble() * 50, last = -1;
        boolean second = false;
        while (ticks.size() < total) {
            double end = now + 2000 + rnd.nextDouble() * 6000;
            while (now < end && ticks.size() < total) {
                double dt = last < 0 ? 0.05 : Math.min(0.5, (now - last) / 1000);
                last = now;
                double a = Math.exp(-dt / 1.5);
                tempo = Math.max(-1, Math.min(1, tempo * a + Math.sqrt(1 - a * a) * 0.65 * rnd.nextGaussian()));
                double cps = (lo + hi) / 2 + (hi - lo) / 2 * tempo;
                // a fast stretch tires the finger a little
                fatigue = cps > 5 ? Math.min(0.12, fatigue + dt * 0.004 * (cps - 5)) : Math.max(0, fatigue - dt * 0.03);
                cps = Math.max(lo, cps * (1 - fatigue));
                double ms = 1000.0 / cps;
                if (!second) pairSplit = 0.3 + rnd.nextDouble() * 0.15;
                ms = 2 * ms * (second ? 1 - pairSplit : pairSplit);
                second = !second;
                ms = Math.max(30, ms * (1 + 0.08 * rnd.nextGaussian()));
                now += ms;
                ticks.add((long) Math.floor(now / 50.0));
            }
            now += 800 + rnd.nextDouble() * 2500;
        }
        return ticks;
    }

    /** A person who clicks unusually evenly: one steady tempo per fight, small independent jitter, no pauses. */
    static List<Long> evenHuman(Random r, int total) {
        List<Long> ticks = new ArrayList<>();
        double now = r.nextDouble() * 50;
        while (ticks.size() < total) {
            double tempo = 80 + r.nextDouble() * 50;
            double end = now + 3000 + r.nextDouble() * 8000;
            while (now < end && ticks.size() < total) {
                now += tempo * Math.exp(r.nextGaussian() * 0.12);
                ticks.add((long) Math.floor(now / 50.0));
            }
            now += 800 + r.nextDouble() * 2500;
        }
        return ticks;
    }

    /** Players who have left, their long-run click rates measured: the server's own calibration. */
    private static CortexEngine calibratedEngine(int players, java.util.function.Function<Random, List<Long>> clicker) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        for (int i = 0; i < players; i++) {
            PlayerCortex p = engine.newPlayer(UUID.nameUUIDFromBytes(("pop" + i).getBytes()));
            for (long t : clicker.apply(new Random(1000 + i))) p.onSwing(t);
            p.onQuit();
        }
        return engine;
    }

    private static PlayerCortex feed(CortexEngine engine, List<Long> ticks, String name) {
        PlayerCortex p = engine.newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        for (long t : ticks) p.onSwing(t);
        return p;
    }

    @Test
    void butterflySimulatorIsSilentUntilCalibrated() {
        PlayerCortex p = feed(butterfly(new Random(41), 4000, 10, 15), "bf-uncal");
        System.out.println("[clicks] butterfly, uncalibrated: " + p.explain(Detector.AUTO_CLICKER));
        assertFalse(flagged(p), "even-tempo test flagged before the server measured its players");
    }

    @Test
    void butterflySimulatorIsFlaggedOnceCalibrated() {
        // a mixed population: ordinary and steady clickers
        CortexEngine engine = calibratedEngine(40, r -> clicks(r, 3500, 75, 140,
                r.nextBoolean() ? ClickAnalyzerTest::human : ClickAnalyzerTest::steadyHuman));
        System.out.println("[clicks] population even rate: " + engine.baselines().snapshot("rate." + ClickAnalyzer.EVEN));
        for (int seed = 0; seed < 3; seed++) {
            // about half an hour of combat clicking, over any number of sessions (the profile keeps the evidence)
            PlayerCortex p = feed(engine, butterfly(new Random(50 + seed), 20000, 10, 15), "bf" + seed);
            System.out.println("[clicks] butterfly, calibrated: " + p.explain(Detector.AUTO_CLICKER));
            assertTrue(flagged(p), "butterfly simulator not flagged, p=" + p.pValue(Detector.AUTO_CLICKER));
        }
        for (int seed = 0; seed < 5; seed++) {
            Random r = new Random(300 + seed);
            PlayerCortex h = feed(engine, clicks(r, 8000, 80, 140, ClickAnalyzerTest::steadyHuman), "steady-cal" + seed);
            assertFalse(flagged(h), "steady human flagged on a calibrated server");
        }
    }

    @Test
    void serverOfVeryEvenClickersNeverFlagsEvenTempo() {
        // where the server's real players click as evenly as the simulator, the null rate rises with them
        CortexEngine engine = calibratedEngine(40, r -> evenHuman(r, 3500));
        System.out.println("[clicks] even population rate: " + engine.baselines().snapshot("rate." + ClickAnalyzer.EVEN));
        for (int seed = 0; seed < 3; seed++) {
            PlayerCortex h = feed(engine, evenHuman(new Random(700 + seed), 20000), "even" + seed);
            System.out.println("[clicks] even human on an even server: " + h.explain(Detector.AUTO_CLICKER));
            assertFalse(flagged(h), "even clicker flagged where everybody clicks evenly");
        }
    }
}
