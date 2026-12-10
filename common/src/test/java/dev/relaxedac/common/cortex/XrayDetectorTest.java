package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XrayDetectorTest {
    private static final long NOW = 1_765_000_000_000L;

    private static List<Finding> collect(PlayerCortex p, List<Finding> sink) {
        sink.addAll(p.drainFindings());
        return sink;
    }

    private static String summary(MinerSim sim) {
        int conclusive = 0, le05 = 0, le01 = 0;
        double minP = 1;
        for (XrayResult r : sim.results) {
            if (!r.conclusive()) continue;
            conclusive++;
            if (r.pValue() <= 0.05) le05++;
            if (r.pValue() <= 0.01) le01++;
            minP = Math.min(minP, r.pValue());
        }
        return "sessions=" + sim.results.size() + " conclusive=" + conclusive + " p<=0.05:" + le05 + " p<=0.01:" + le01
                + " minP=" + CortexStats.fmtP(minP) + " diamonds=" + sim.diamondsMined + " breaks=" + sim.breaks;
    }

    @Test
    void humanBranchMinerWithHundredDiamondsIsNotFlagged() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 42, () -> NOW);
        FakeWorld world = new FakeWorld(7);
        PlayerCortex player = engine.newPlayer(UUID.nameUUIDFromBytes("human".getBytes()));
        MinerSim sim = new MinerSim(world, player, 99);
        List<Finding> findings = new ArrayList<>();
        int trip = 0;
        while ((sim.diamondsMined < 120 || trip < 25) && trip < 300) {
            int sx = (trip % 10) * 400, sz = (trip / 10) * 400;
            sim.humanBranchMine(sx, -58, sz, 48, 12, 0.3);
            player.endMiningSession();
            sim.drainPlans();
            collect(player, findings);
            sim.pause(900);
            trip++;
        }
        System.out.println("[human] " + summary(sim));
        System.out.println("[human] " + player.explain(Detector.XRAY));
        assertTrue(sim.diamondsMined >= 100, "simulation should mine 100+ diamonds, got " + sim.diamondsMined);
        long conclusive = sim.results.stream().filter(XrayResult::conclusive).count();
        assertTrue(conclusive >= 20, "expected many tested sessions, got " + conclusive);
        assertTrue(findings.stream().noneMatch(f -> f.detector() == Detector.XRAY), "human flagged: " + findings);
        assertTrue(player.pValue(Detector.XRAY) > 1e-3, "combined p too small: " + player.pValue(Detector.XRAY));
        long low = sim.results.stream().filter(r -> r.conclusive() && r.pValue() <= 0.05).count();
        assertTrue(low <= Math.max(3, conclusive * 0.15), "session p-values not calibrated: " + low + "/" + conclusive);
    }

    @Test
    void xrayMinerIsFlagged() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 42, () -> NOW);
        FakeWorld world = new FakeWorld(11);
        PlayerCortex player = engine.newPlayer(UUID.nameUUIDFromBytes("xray".getBytes()));
        MinerSim sim = new MinerSim(world, player, 5);
        List<Finding> findings = new ArrayList<>();
        for (int trip = 0; trip < 12; trip++) {
            sim.xrayMine((trip % 4) * 500, -58, (trip / 4) * 500, 320, 24);
            player.endMiningSession();
            sim.drainPlans();
            collect(player, findings);
            sim.pause(900);
        }
        System.out.println("[xray] " + summary(sim));
        for (XrayResult r : sim.results) System.out.println("[xray]   " + r.details());
        System.out.println("[xray] " + player.explain(Detector.XRAY));
        List<Finding> xray = findings.stream().filter(f -> f.detector() == Detector.XRAY).toList();
        assertFalse(xray.isEmpty(), "x-ray miner not flagged; p=" + player.pValue(Detector.XRAY));
        Finding f = xray.get(0);
        System.out.println("[xray] FINDING " + f.type() + " conf=" + f.confidence() + " vl=" + f.vl() + " " + f.details());
        assertEquals("Cortex", f.check());
        assertEquals("Xray", f.type());
        assertTrue(f.pValue() <= 1e-6);
        assertTrue(player.suspicion() > 0.5);
    }

    @Test
    void probePlanIsBoundedAndManualFillWorks() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        FakeWorld world = new FakeWorld(3);
        PlayerCortex player = engine.newPlayer(UUID.randomUUID());
        MinerSim sim = new MinerSim(world, player, 1);
        sim.humanBranchMine(0, -58, 0, 30, 10, 0);
        player.endMiningSession();
        XrayTrialPlan plan = player.pollXrayPlan();
        assertTrue(plan != null, "plan expected");
        assertTrue(plan.size() <= engine.config().xrayMaxPlanPositions);
        // fill manually, as a platform without BlockProbe would
        while (!plan.complete()) {
            int i = plan.nextIndex();
            plan.set(i, BlockClass.classifyWithExposure(world, plan.x(i), plan.y(i), plan.z(i)));
        }
        XrayResult r = player.evaluateXray(plan);
        assertTrue(r.alternatives() >= engine.config().xrayMinAlternatives, r.details());
    }

    @Test
    void idleSessionIsClosedByTimedPoll() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerCortex player = engine.newPlayer(UUID.randomUUID());
        MinerSim sim = new MinerSim(new FakeWorld(3), player, 1);
        sim.humanBranchMine(0, -58, 0, 30, 10, 0);
        long gap = engine.config().xraySessionGapMillis * 1_000_000L;
        assertTrue(player.pollXrayPlan(sim.nanos + gap / 2) == null, "session closed too early");
        assertEquals(0, player.pendingXrayPlans());
        XrayTrialPlan plan = player.pollXrayPlan(sim.nanos + gap + 1);
        assertTrue(plan != null, "stale session should have been closed and planned");
    }
}
