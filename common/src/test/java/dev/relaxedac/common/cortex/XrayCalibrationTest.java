package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Empirical calibration of the session p-value under the null (players with no knowledge of hidden ores),
 * across digging strategies including optional stopping. A valid test has P(p ≤ α) ≤ α.
 */
class XrayCalibrationTest {
    private static final long NOW = 1_765_000_000_000L;

    private interface Strategy {
        void dig(MinerSim sim, int sx, int sz, Random r);
    }

    /** Random tunneller: 1x2 tunnel that turns at random, mining any ore it sees. */
    private static void randomTunnel(MinerSim sim, int sx, int sz, Random r, int steps, boolean stopAtDiamond) {
        int x = sx, y = -58, z = sz, dir = r.nextInt(4);
        for (int i = 0; i < steps; i++) {
            if (r.nextDouble() < 0.15) dir = r.nextInt(4);
            if (r.nextDouble() < 0.05) y += r.nextBoolean() ? 1 : -1;
            y = Math.max(-61, Math.min(-53, y));
            x += dir == 0 ? 1 : dir == 1 ? -1 : 0;
            z += dir == 2 ? 1 : dir == 3 ? -1 : 0;
            boolean diamond = false;
            for (int dy = 1; dy >= 0; dy--) {
                if (sim.mine(x, y + dy, z)) {
                    for (int c : sim.mineVisibleOres(x, y + dy, z, false)) if (c == BlockClass.DIAMOND) diamond = true;
                }
            }
            if (diamond && stopAtDiamond) return;
        }
    }

    private static double[] run(Strategy s, long seed, int trips) {
        CortexEngine engine = new CortexEngine(new CortexConfig(), seed, () -> NOW);
        FakeWorld world = new FakeWorld(seed * 31 + 7);
        PlayerCortex player = engine.newPlayer(UUID.nameUUIDFromBytes(("cal" + seed).getBytes()));
        MinerSim sim = new MinerSim(world, player, seed);
        Random r = new Random(seed);
        for (int t = 0; t < trips; t++) {
            s.dig(sim, (t % 8) * 450, (t / 8) * 450, r);
            player.endMiningSession();
            sim.drainPlans();
            sim.pause(900);
        }
        assertTrue(player.drainFindings().stream().noneMatch(f -> f.detector() == Detector.XRAY),
                "honest strategy flagged (seed " + seed + ")");
        List<Double> ps = new ArrayList<>();
        for (XrayResult res : sim.results) if (res.conclusive()) ps.add(res.pValue());
        return ps.stream().mapToDouble(Double::doubleValue).toArray();
    }

    @Test
    void sessionPValuesAreSuperUniformForHonestMiners() {
        List<Strategy> strategies = List.of(
                (sim, sx, sz, r) -> sim.humanBranchMine(sx, -58, sz, 40, 12, 0.5),
                (sim, sx, sz, r) -> randomTunnel(sim, sx, sz, r, 220, false),
                (sim, sx, sz, r) -> randomTunnel(sim, sx, sz, r, 400, true));
        String[] names = {"branch(stop 50%)", "random tunnel", "dig-until-diamond"};
        int total = 0, le10 = 0, le05 = 0, le01 = 0;
        for (int i = 0; i < strategies.size(); i++) {
            int n = 0, a = 0, b = 0, c = 0;
            for (long seed = 1; seed <= 4; seed++) {
                for (double p : run(strategies.get(i), seed * 100 + i, 16)) {
                    n++;
                    if (p <= 0.10) a++;
                    if (p <= 0.05) b++;
                    if (p <= 0.01) c++;
                }
            }
            System.out.println("[calibration] " + names[i] + ": sessions=" + n + " P(p<=.10)=" + frac(a, n)
                    + " P(p<=.05)=" + frac(b, n) + " P(p<=.01)=" + frac(c, n));
            total += n;
            le10 += a;
            le05 += b;
            le01 += c;
        }
        System.out.println("[calibration] all: sessions=" + total + " P(p<=.10)=" + frac(le10, total)
                + " P(p<=.05)=" + frac(le05, total) + " P(p<=.01)=" + frac(le01, total));
        assertTrue(total >= 150, "too few sessions: " + total);
        // super-uniform within binomial noise (3 sd margin)
        assertTrue(le10 <= total * 0.10 + 3 * Math.sqrt(total * 0.09), "P(p<=.10) too high");
        assertTrue(le05 <= total * 0.05 + 3 * Math.sqrt(total * 0.0475), "P(p<=.05) too high");
        assertTrue(le01 <= total * 0.01 + 3 * Math.sqrt(total * 0.0099) + 1, "P(p<=.01) too high");
    }

    private static String frac(int a, int n) {
        return String.format(java.util.Locale.ROOT, "%.3f", n == 0 ? 0 : (double) a / n);
    }
}
