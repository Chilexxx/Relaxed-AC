package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.StatMath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CortexCoreTest {
    private static final long NOW = 1_765_000_000_000L;

    // ------------------------------------------------------------------ statistics

    @Test
    void binomialTailMatchesBruteForce() {
        int n = 40;
        double p = 0.3;
        for (int k = 0; k <= n; k++) {
            double brute = 0;
            for (int i = k; i <= n; i++) {
                brute += Math.exp(CortexStats.logGamma(n + 1) - CortexStats.logGamma(i + 1) - CortexStats.logGamma(n - i + 1)
                        + i * Math.log(p) + (n - i) * Math.log1p(-p));
            }
            assertEquals(brute, CortexStats.binomialUpperTail(n, k, p), 1e-10 + brute * 1e-8, "k=" + k);
        }
    }

    @Test
    void mixtureEProcessKnownValueAndValidity() {
        // all hits: E = (1 - r0^(n+1)) / ((n+1)(1-r0) r0^n)
        double expected = Math.log((1 - Math.pow(0.7, 61)) / (61 * 0.3 * Math.pow(0.7, 60)));
        assertEquals(expected, CortexStats.logMixtureE(60, 60, 0.7), 1e-6);
        assertEquals(0, CortexStats.logMixtureE(0, 0, 0.3), 1e-12);
        // Ville: under the null (rate = r0) the running e-process rarely ever exceeds 1/alpha
        Random r = new Random(1);
        int crossed = 0, runs = 400;
        for (int run = 0; run < runs; run++) {
            long k = 0;
            for (int n = 1; n <= 2000; n++) {
                if (r.nextDouble() < 0.25) k++;
                if (n % 10 == 0 && CortexStats.anytimeP(n, k, 0.25) <= 0.01) {
                    crossed++;
                    break;
                }
            }
        }
        assertTrue(crossed <= runs * 0.01 + 3 * Math.sqrt(runs * 0.01), "crossed " + crossed + "/" + runs);
    }

    @Test
    void fisherIsStableForManySessions() {
        assertEquals(StatMath.fisher(30, 10), CortexStats.fisherP(30, 10), 1e-12);
        assertEquals(StatMath.fisher(900, 400), Math.exp(CortexStats.logFisherSurvival(900, 400)), 1e-9);
        // 1000 honest sessions: χ² ≈ 2000 with df 2000 → p ≈ 0.5 (StatMath.fisher works in log space).
        assertEquals(CortexStats.fisherP(2000, 1000), StatMath.fisher(2000, 1000), 1e-9);
        double p = CortexStats.fisherP(2000, 1000);
        assertTrue(p > 0.3 && p < 0.7, "p=" + p);
    }

    // ------------------------------------------------------------------ model

    @Test
    void modelHasSanePriorsAndBoundedLearning() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        CortexModel model = engine.model();
        double[] none = new double[CortexModel.SIZE];
        none[0] = 1;
        assertTrue(model.predict(none) < 0.05, "prior suspicion without evidence must be low");
        double[] strong = none.clone();
        strong[CortexModel.EV_OFFSET + Detector.XRAY.ordinal()] = 1.0; // p = 1e-6
        assertTrue(model.predict(strong) > 0.6);

        double[] before = model.weights();
        model.train(strong, false, engine.config());
        double[] after = model.weights();
        for (int i = 0; i < before.length; i++) {
            assertTrue(Math.abs(after[i] - before[i]) <= engine.config().maxWeightStep + 1e-12, "weight " + i);
        }
        assertTrue(model.predict(strong) > 0.6, "one wrong verdict must not wreck the model");

        for (int i = 0; i < 100_000; i++) model.train(strong, false, engine.config());
        double[] w = model.weights();
        assertTrue(w[CortexModel.EV_OFFSET + Detector.XRAY.ordinal()] >= 2.5 - 1e-9, "weights stay in bounds");
        double[] extreme = none.clone();
        extreme[CortexModel.EV_OFFSET + Detector.XRAY.ordinal()] = 2.0; // p = 1e-12
        extreme[CortexModel.EV_OFFSET + Detector.AIM.ordinal()] = 2.0;
        assertTrue(model.predict(extreme) > 0.5, "overwhelming evidence still convinces a fully biased model");
        model.reset();
        assertArrayEquals(CortexModel.priorWeights(), model.weights());
    }

    @Test
    void verdictsTrainAndClear() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex p = engine.newPlayer(UUID.randomUUID());
        for (int i = 0; i < 200; i++) p.onJump(new JumpSample(i, 0, 5, 0.1, 0.28, false));
        assertTrue(p.pValue(Detector.EDGE_JUMP) < 1e-6);
        p.verdict(false);
        assertEquals(1.0, p.pValue(Detector.EDGE_JUMP));
        assertEquals(1, engine.model().updates());
        p.verdict(true);
        assertTrue(p.exportProfile().confirmedCheater());
    }

    @Test
    void populationCanOnlyRaiseNullRates() {
        PopulationBaselines b = new PopulationBaselines();
        for (int i = 0; i < 100; i++) b.observe("rate.x", 0.01);
        assertEquals(0.25, b.adaptiveNullRate("x", 0.25, 50, 4), 1e-12);
        for (int i = 0; i < 100; i++) b.observe("rate.y", 0.3 + (i % 10) * 0.01);
        assertTrue(b.adaptiveNullRate("y", 0.25, 50, 4) > 0.33);
        assertEquals(0.25, b.adaptiveNullRate("z", 0.25, 50, 4), 1e-12);
    }

    // ------------------------------------------------------------------ persistence & network

    @Test
    void profileAndEngineStateRoundTrip(@TempDir Path dir) throws Exception {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        UUID id = UUID.randomUUID();
        PlayerCortex p = engine.newPlayer(id);
        Random r = new Random(1);
        for (int i = 0; i < 300; i++) p.onJump(new JumpSample(i, r.nextInt(3), 5, 0.1, 0.28, false));
        p.onJoin(NOW);
        PlayerProfile exported = p.exportProfile();
        CortexEngine.saveProfile(dir, exported);
        PlayerProfile loaded = CortexEngine.loadProfile(dir, id);
        assertArrayEquals(exported.toBytes(), loaded.toBytes());
        assertEquals(exported.bernoulli(EdgeJumpAnalyzer.KEY).trials(), loaded.bernoulli(EdgeJumpAnalyzer.KEY).trials());
        assertEquals(1, loaded.maxActiveHours24(NOW));
        PlayerCortex resumed = engine.newPlayer(loaded);
        assertEquals(p.pValue(Detector.EDGE_JUMP), resumed.pValue(Detector.EDGE_JUMP), 1e-12);
        assertEquals(0, CortexEngine.loadProfile(dir, UUID.randomUUID()).xrayTrials());

        engine.baselines().observe("click.cps", 9.5);
        engine.model().train(p.features(), true, engine.config());
        Path state = dir.resolve("cortex-engine.bin");
        engine.saveState(state);
        CortexEngine other = new CortexEngine(new CortexConfig(), 2, () -> NOW);
        assertTrue(other.loadState(state));
        assertArrayEquals(engine.model().weights(), other.model().weights());
        assertEquals(1, other.baselines().snapshot("click.cps").n());
    }

    @Test
    void networkProfileImportAdoptsCumulativeXrayButCannotFlagAlone() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex p = engine.newPlayer(UUID.randomUUID());
        // a strong x-ray history from other zones (χ² = 80 over 5 sessions)
        p.importNetwork(0.4, Map.of("Cortex.Xray", 12.0, "Fly", 3.0), 80, 5, 2.5);
        NetProfile snap = p.networkSnapshot();
        assertEquals(80, snap.xrayChiSquare(), 1e-12);
        assertEquals(5, snap.xrayTrials());
        assertEquals(12.0, snap.checkVl().get("Cortex.Xray"));
        assertFalse(snap.checkVl().containsKey("Fly"));
        assertTrue(p.suspicion() >= 0.4);
        assertTrue(p.pValue(Detector.XRAY) < 1e-6);
        assertTrue(p.drainFindings().isEmpty(), "imported statistics alone must not flag");
        // an older, smaller network profile does not overwrite local evidence
        p.importNetwork(0, Map.of(), 10, 3, 0);
        assertEquals(80, p.networkSnapshot().xrayChiSquare(), 1e-12);
    }

    @Test
    void configAppliesFlattenedKeys() {
        CortexConfig cfg = new CortexConfig();
        List<String> rejected = cfg.apply(Map.of(
                "xray.alternatives", 399,
                "click-null-rate", "0.3",
                "freecam_enabled", false,
                "nonsense.key", 1,
                "flag-p", "abc"));
        assertEquals(399, cfg.xrayAlternatives);
        assertEquals(0.3, cfg.clickNullRate, 1e-12);
        assertFalse(cfg.freecamEnabled);
        assertTrue(rejected.contains("nonsense.key"));
        assertTrue(rejected.contains("flag-p"));
        CortexEngine engine = new CortexEngine(cfg, 1, () -> NOW);
        cfg.xrayAlternatives = 5;
        assertEquals(399, engine.config().xrayAlternatives, "engine keeps its own copy");
    }

    @Test
    void blockClassMapping() {
        assertEquals(BlockClass.DIAMOND, BlockClass.fromKey("minecraft:deepslate_diamond_ore"));
        assertEquals(BlockClass.NETHER_GOLD, BlockClass.fromKey("minecraft:nether_gold_ore"));
        assertEquals(BlockClass.GOLD, BlockClass.fromKey("minecraft:gold_ore"));
        assertEquals(BlockClass.ANCIENT_DEBRIS, BlockClass.fromKey("ancient_debris"));
        assertEquals(BlockClass.STONE, BlockClass.fromKey("minecraft:tuff"));
        assertEquals(BlockClass.CAVE_AIR, BlockClass.fromKey("minecraft:cave_air"));
        assertEquals(BlockClass.FLUID, BlockClass.fromKey("minecraft:lava"));
        assertEquals(BlockClass.OTHER, BlockClass.fromKey("minecraft:cobblestone"));
        assertEquals(BlockClass.CONTAINER, BlockClass.fromKey("minecraft:red_shulker_box"));
        long packed = LongHashSet.pack(-29_999_999, -64, 29_999_999);
        assertEquals(-29_999_999, LongHashSet.unpackX(packed));
        assertEquals(-64, LongHashSet.unpackY(packed));
        assertEquals(29_999_999, LongHashSet.unpackZ(packed));
    }

    @Test
    void networkBaselinesMergeExactly() throws Exception {
        PopulationBaselines zoneA = new PopulationBaselines(), zoneB = new PopulationBaselines(), all = new PopulationBaselines();
        java.util.Random r = new java.util.Random(7);
        for (int i = 0; i < 80; i++) {
            double v = r.nextGaussian() * 2 + 10;
            zoneA.observe("rate.test", v);
            all.observe("rate.test", v);
        }
        for (int i = 0; i < 50; i++) {
            double v = r.nextGaussian() * 3 + 12;
            zoneB.observe("rate.test", v);
            all.observe("rate.test", v);
        }
        byte[] merged = PopulationBaselines.mergeTables(java.util.List.of(zoneA.exportLocal(), zoneB.exportLocal()));
        PopulationBaselines viewer = new PopulationBaselines();
        viewer.setNetwork(merged);
        PopulationBaselines.Snapshot net = viewer.snapshot("rate.test"), pooled = all.snapshot("rate.test");
        assertEquals(pooled.n(), net.n());
        assertEquals(pooled.mean(), net.mean(), 1e-9);
        assertEquals(pooled.sd(), net.sd(), 1e-9);
        // a zone with more local data than the network view keeps using its own
        assertEquals(80, zoneA.snapshot("rate.test").n());
    }
}
