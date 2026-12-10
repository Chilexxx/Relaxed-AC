package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAnalyzerTest {
    private static final long NOW = 1_765_000_000_000L;
    /** Vanilla degrees per mouse count at 50% sensitivity: 1.2·(0.6·0.5 + 0.2)³. */
    private static final double STEP = 1.2 * Math.pow(0.6 * 0.5 + 0.2, 3);

    private static float turn(float angle, int counts) {
        return angle + (float) (counts * STEP);
    }

    private static PlayerCortex simulate(String name, boolean aimbot, long seed, int ticks) {
        PlayerCortex p = new CortexEngine(new CortexConfig(), 1, () -> NOW).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        Random r = new Random(seed);
        float yaw = 0, pitch = 0;
        boolean combat = false;
        int phase = 0, targetId = 0, cooldown = 0;
        double base = 0;
        for (int i = 0; i < ticks; i++) {
            long tick = i + 1;
            if (phase-- <= 0) {
                combat = !combat;
                phase = 100 + r.nextInt(200);
                if (combat) {
                    targetId++;
                    base = yaw + r.nextDouble() * 40 - 20;
                }
            }
            if (!combat) {
                yaw = turn(yaw, (int) Math.round(r.nextGaussian() * 15));
                pitch = Math.max(-80, Math.min(80, turn(pitch, (int) Math.round(r.nextGaussian() * 4))));
                p.onRotation(tick, yaw, pitch, 0);
                continue;
            }
            double tYaw = base + 30 * Math.sin(i / 12.0), tPitch = -5 + 4 * Math.sin(i / 17.0);
            if (aimbot) {
                yaw = (float) (tYaw + r.nextGaussian() * 0.05);
                pitch = (float) (tPitch + r.nextGaussian() * 0.05);
            } else {
                double dy = RotationTracker.wrap(tYaw - yaw) * 0.45 + r.nextGaussian() * 1.5;
                double dp = (tPitch - pitch) * 0.4 + r.nextGaussian() * 0.6;
                yaw = turn(yaw, (int) Math.round(dy / STEP));
                pitch = turn(pitch, (int) Math.round(dp / STEP));
            }
            float yawErr = (float) RotationTracker.wrap(tYaw - yaw), pitchErr = (float) (tPitch - pitch);
            p.onRotation(tick, yaw, pitch, 0, targetId, yawErr, pitchErr, 6f);
            double err = Math.hypot(yawErr, pitchErr);
            if (cooldown-- <= 0 && err < 10) {
                p.onAttack(tick, targetId, yawErr, pitchErr, 3.0, err < 6);
                cooldown = 8 + r.nextInt(6);
            }
        }
        return p;
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.AIM);
    }

    @Test
    void humanTrackingIsNotFlagged() {
        for (int seed = 1; seed <= 3; seed++) {
            PlayerCortex p = simulate("human" + seed, false, seed, 20_000);
            System.out.println("[aim] human: p=" + CortexStats.fmtP(p.pValue(Detector.AIM)) + " " + p.explain(Detector.AIM));
            assertFalse(flagged(p));
            assertTrue(p.pValue(Detector.AIM) > 1e-3);
        }
    }

    @Test
    void lockOnAimbotIsFlagged() {
        PlayerCortex p = simulate("aimbot", true, 9, 20_000);
        System.out.println("[aim] aimbot: " + p.explain(Detector.AIM));
        assertTrue(flagged(p), "p=" + p.pValue(Detector.AIM));
    }

    @Test
    void sensitivityGridIsRecovered() {
        CortexConfig cfg = new CortexConfig();
        RotationTracker rt = new RotationTracker(256);
        Random r = new Random(3);
        float yaw = 0, pitch = 0;
        for (int i = 0; i < 400; i++) {
            yaw = turn(yaw, (int) Math.round(r.nextGaussian() * 10));
            pitch = Math.max(-80, Math.min(80, turn(pitch, (int) Math.round(r.nextGaussian() * 5))));
            rt.update(i, yaw, pitch, false, true, cfg);
        }
        assertTrue(rt.coherent, "grid should be coherent");
        assertEquals(STEP, rt.step, STEP * 0.01);
    }
}
