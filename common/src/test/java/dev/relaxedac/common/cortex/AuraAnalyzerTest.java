package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kill aura that keeps every hit legal ("Modern PvP": real aim, cooldown clicking; and silent rotations with a
 * movement fix) against people fighting several mobs by hand, flicking fast, timing the cooldown and strafing.
 */
class AuraAnalyzerTest {
    private static final long NOW = 1_765_000_000_000L;
    /** Vanilla degrees per mouse count at 50% sensitivity. */
    private static final double STEP = 1.2 * Math.pow(0.6 * 0.5 + 0.2, 3);
    private static final int FIST = 5, SWORD = 12;

    private static PlayerCortex player(String name) {
        return new CortexEngine(new CortexConfig(), 1, () -> NOW).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.KILL_AURA);
    }

    private static double rate(PlayerCortex p, String key) {
        BernoulliEvidence b = p.profile().bernoulli(key);
        return b == null || b.trials() == 0 ? Double.NaN : b.rate();
    }

    /** Minimum-jerk position profile (a hand's point-to-point movement). */
    private static double minJerk(double tau) {
        if (tau <= 0) return 0;
        if (tau >= 1) return 1;
        return tau * tau * tau * (10 - 15 * tau + 6 * tau * tau);
    }

    /** One simulated fighter: the server sees yaw/pitch (silent or not), keys, swings and attacks. */
    private abstract static class Fighter {
        final PlayerCortex p;
        final Random r;
        final int charge;
        long tick;
        double yaw, pitch;
        int keys = 1;
        long lastReset = -1000;
        int target;

        Fighter(String name, long seed, int charge) {
            this.p = player(name);
            this.r = new Random(seed);
            this.charge = charge;
        }

        /** Rotation and keys the server receives this tick. */
        void send(double y, double pt) {
            tick++;
            p.onMovementInput(keys);
            p.onRotation(tick, (float) y, (float) pt, PlayerCortex.MOVING);
        }

        void attack() {
            p.onSwing(tick);
            p.onAttack(tick, target, 0f, 0f, 2.5, true, charge);
            lastReset = tick;
        }

        double quantize(double from, double to) {
            return from + Math.round((to - from) / STEP) * STEP;
        }
    }

    /** A person: sees the next mob, reacts, flicks with a bell-shaped speed profile, corrects, times the hits. */
    private static final class Human extends Fighter {
        final boolean fast;

        Human(String name, long seed, int charge, boolean fast) {
            super(name, seed, charge);
            this.fast = fast;
        }

        void idle(int ticks) {
            for (int i = 0; i < ticks; i++) {
                yaw = quantize(yaw, yaw + r.nextGaussian() * 1.2);
                pitch = quantize(pitch, pitch + r.nextGaussian() * 0.4);
                strafe();
                send(yaw, pitch);
            }
        }

        void strafe() {
            if (r.nextDouble() < 0.12) {
                int[] combos = {1, 1 | 4, 1 | 8, 4, 8, 2, 2 | 4, 2 | 8};
                keys = combos[r.nextInt(combos.length)];
            }
        }

        /** A point-to-point movement of {@code amp} degrees lasting {@code ms}, starting at a random phase of a tick. */
        void move(double dYaw, double dPitch, double ms) {
            double y0 = yaw, p0 = pitch, durTicks = ms / 50.0, phase = r.nextDouble();
            int n = (int) Math.ceil(durTicks + phase) + 1;
            for (int i = 1; i <= n; i++) {
                double s = minJerk((i - phase) / durTicks);
                yaw = quantize(yaw, y0 + dYaw * s + r.nextGaussian() * 0.15);
                pitch = quantize(pitch, p0 + dPitch * s + r.nextGaussian() * 0.05);
                strafe();
                send(yaw, pitch);
            }
        }

        void fight(int mobs) {
            for (int m = 0; m < mobs; m++) {
                target = 100 + r.nextInt(6);
                double amp = 10 + r.nextDouble() * 140, dir = r.nextBoolean() ? 1 : -1;
                idle(3 + r.nextInt(6)); // reaction time
                // Fitts: bigger turns take longer. The recorded player needed 4-6 ticks for 90-120° turns; "fast"
                // players here flick 30° in 130 ms and 120° in 220 ms (aim-trainer speed)
                double ms = fast ? 100 + 1.0 * amp + r.nextGaussian() * 20 : 110 + 2.4 * amp + r.nextGaussian() * 30;
                ms = Math.max(fast ? 100 : 110, ms);
                double err = amp * (0.06 * r.nextGaussian());
                move(dir * (amp + err), r.nextGaussian() * 4, ms);
                if (Math.abs(err) > 1.5) move(-dir * err, r.nextGaussian(), 90 + r.nextDouble() * 80);
                int hits = 1 + r.nextInt(4);
                for (int h = 0; h < hits; h++) {
                    // waits for the charge by eye or rhythm: centred a little after it, sometimes early, often late
                    long gap = Math.max(1, charge + Math.round(0.7 + r.nextGaussian() * 1.3) + (r.nextDouble() < 0.3 ? r.nextInt(6) : 0));
                    while (tick - lastReset < gap) idle(1);
                    attack();
                }
            }
        }
    }

    /**
     * Kill aura: picks the mob with the smallest angle (any side), turns with a smoothed rotation that is set each
     * tick (a share of the remaining angle), attacks on the tick the charge completes, misses 4%. Optionally silent
     * with a move fix: the server gets the aura's yaw while the camera (and the player's intended direction) stays.
     */
    private static final class Aura extends Fighter {
        final boolean silent;
        double camYaw;

        Aura(String name, long seed, int charge, boolean silent) {
            super(name, seed, charge);
            this.silent = silent;
        }

        void tickOnce(double yawTo, double pitchTo, double share) {
            double ey = RotationTracker.wrap(yawTo - yaw), ep = pitchTo - pitch;
            double k = Math.min(1, share * (0.85 + 0.3 * r.nextDouble()));
            yaw += ey * k + r.nextGaussian() * 0.3;
            pitch += ep * k + r.nextGaussian() * 0.15;
            camYaw += r.nextGaussian() * 1.0; // the person still moves the mouse a little
            if (silent) keys = moveFix(camYaw, yaw);
            else if (r.nextDouble() < 0.1) keys = r.nextBoolean() ? 1 : 1 | 4;
            send(yaw, pitch);
        }

        /** Keys whose direction from the silent yaw is closest to "forward from the camera". */
        static int moveFix(double cam, double server) {
            int[] combos = {1, 1 | 8, 8, 2 | 8, 2, 2 | 4, 4, 1 | 4};
            double want = RotationTracker.wrap(cam - server);
            int best = 1;
            double bestErr = 999;
            for (int c : combos) {
                double e = Math.abs(RotationTracker.wrap(AuraAnalyzer.keyAngle(c) - want));
                if (e < bestErr) {
                    bestErr = e;
                    best = c;
                }
            }
            return best;
        }

        void fight(int mobs) {
            for (int m = 0; m < mobs; m++) {
                target = 100 + m % 7;
                double ty = yaw + (r.nextBoolean() ? 1 : -1) * (15 + r.nextDouble() * 150), tp = r.nextGaussian() * 5;
                // sometimes the turn blends into a slow mouse movement first (no impulse then)
                if (r.nextDouble() < 0.4) {
                    for (int i = 0; i < 3; i++) tickOnce(ty, tp, 0.06 + 0.04 * i);
                }
                double share = 0.55 + 0.3 * r.nextDouble();
                int hits = 1 + r.nextInt(3);
                for (int h = 0; h < hits; h++) {
                    while (true) {
                        tickOnce(ty + r.nextGaussian() * 0.8, tp, share);
                        boolean aimed = Math.abs(RotationTracker.wrap(ty - yaw)) < 3;
                        if (aimed && tick - lastReset >= charge) break;
                    }
                    if (r.nextDouble() < 0.04) {
                        p.onSwing(tick); // miss
                        lastReset = tick;
                        h--;
                        continue;
                    }
                    attack();
                }
            }
        }
    }

    @Test
    void modernPvpAuraIsFlagged() {
        for (int seed = 1; seed <= 3; seed++) {
            Aura a = new Aura("aura" + seed, seed, FIST, false);
            boolean flagged = false;
            int mobs = 0;
            while (!flagged && mobs < 120) {
                a.fight(5);
                mobs += 5;
                flagged = flagged(a.p);
            }
            System.out.println("[aura] modern pvp " + seed + ": flagged after " + mobs + " targets, p="
                    + CortexStats.fmtP(a.p.pValue(Detector.KILL_AURA)) + " " + a.p.explain(Detector.KILL_AURA));
            assertTrue(flagged, a.p.explain(Detector.KILL_AURA));
        }
    }

    @Test
    void silentAuraWithMoveFixIsFlagged() {
        Aura a = new Aura("silent", 7, SWORD, true);
        boolean flagged = false;
        int mobs = 0;
        while (!flagged && mobs < 120) {
            a.fight(5);
            mobs += 5;
            flagged = flagged(a.p);
        }
        System.out.println("[aura] silent+movefix: flagged after " + mobs + " targets, moveFix rate "
                + CortexStats.f2(rate(a.p, AuraAnalyzer.MOVE_FIX)) + ", " + a.p.explain(Detector.KILL_AURA));
        assertTrue(flagged, a.p.explain(Detector.KILL_AURA));
        assertTrue(rate(a.p, AuraAnalyzer.MOVE_FIX) > 0.5, a.p.explain(Detector.KILL_AURA));
    }

    @Test
    void humansFightingMobsAreNotFlagged() {
        for (int seed = 1; seed <= 12; seed++) {
            boolean fast = seed % 2 == 0;
            Human h = new Human("human" + seed, seed, seed % 3 == 0 ? SWORD : FIST, fast);
            h.idle(50);
            h.fight(400);
            CortexConfig cfg = new CortexConfig();
            System.out.println("[aura] human " + seed + (fast ? " (fast flicks)" : "") + ": p="
                    + CortexStats.fmtP(h.p.pValue(Detector.KILL_AURA)) + " impulse " + CortexStats.f2(rate(h.p, AuraAnalyzer.IMPULSE))
                    + " cooldown " + CortexStats.f2(rate(h.p, AuraAnalyzer.COOLDOWN))
                    + " moveFix " + CortexStats.f2(rate(h.p, AuraAnalyzer.MOVE_FIX)));
            assertFalse(flagged(h.p), h.p.explain(Detector.KILL_AURA));
            assertTrue(h.p.pValue(Detector.KILL_AURA) > 1e-3, h.p.explain(Detector.KILL_AURA));
            // the per-trial rates stay under the null rates with margin (the nulls are not tuned to the edge)
            assertTrue(!(rate(h.p, AuraAnalyzer.IMPULSE) > cfg.auraImpulseNullRate * (fast ? 0.95 : 0.4)), h.p.explain(Detector.KILL_AURA));
            assertTrue(!(rate(h.p, AuraAnalyzer.COOLDOWN) > cfg.auraCooldownNullRate * 0.8), h.p.explain(Detector.KILL_AURA));
            assertTrue(!(rate(h.p, AuraAnalyzer.MOVE_FIX) > cfg.auraMoveFixNullRate * 0.8), h.p.explain(Detector.KILL_AURA));
        }
    }

    @Test
    void keyAngles() {
        assertTrue(AuraAnalyzer.keyAngle(1) == 0);
        assertTrue(AuraAnalyzer.keyAngle(4) == -90);
        assertTrue(AuraAnalyzer.keyAngle(8) == 90);
        assertTrue(AuraAnalyzer.keyAngle(2) == 180);
        assertTrue(AuraAnalyzer.keyAngle(1 | 4) == -45);
        assertTrue(Double.isNaN(AuraAnalyzer.keyAngle(4 | 8)));
    }

    /** Fights with smooth strafing turns in whole mouse counts; {@code noRepeat}: an equal step is moved by a count. */
    private static PlayerCortex turns(boolean noRepeat, long seed, int ticks) {
        PlayerCortex p = new CortexEngine(new CortexConfig(), 1, () -> 1_765_000_000_000L).newPlayer(new java.util.UUID(5, seed));
        java.util.Random r = new java.util.Random(seed);
        double step = 1.2 * Math.pow(0.6 * 0.5 + 0.2, 3);
        long yaw = 0, pitch = 0, last = 0;
        for (int t = 1; t <= ticks; t++) {
            boolean fight = t > 2000;
            double speed = 22 * Math.sin(t / 9.0 + Math.sin(t / 50.0)) + r.nextGaussian() * 1.2;
            long dy = Math.round(speed), dp = Math.round(r.nextGaussian() * 3);
            if (noRepeat && fight && dy == last) dy += dy > 0 ? -1 : 1;
            last = dy;
            yaw += dy;
            if (Math.abs((pitch + dp) * step) > 60) dp = -dp;
            pitch += dp;
            if (fight) p.onRotation(t, (float) (yaw * step), (float) (pitch * step), 0, 7, 4f, 2f, 8f);
            else p.onRotation(t, (float) (yaw * step), (float) (pitch * step), 0);
            if (fight && t % (9 + r.nextInt(5)) == 0) p.onAttack(t, 7, 4f, 2f, 2.5, true);
        }
        return p;
    }

    @Test
    void neverRepeatingAStepIsFlagged() {
        PlayerCortex p = turns(true, 4, 8000);
        System.out.println("[aura] no repeats: " + p.explain(Detector.KILL_AURA));
        assertTrue(flagged(p));
    }

    @Test
    void handWithRepeatsIsNotFlagged() {
        for (int seed = 1; seed <= 8; seed++) {
            PlayerCortex p = turns(false, seed, 30_000);
            System.out.println("[aura] hand: " + p.explain(Detector.KILL_AURA));
            assertFalse(flagged(p));
        }
    }

    /** Place on obsidian, look up at the crystal and hit it: in one jump, or over three ticks like a fast hand. */
    private static PlayerCortex crystals(boolean jump, long seed) {
        PlayerCortex p = new CortexEngine(new CortexConfig(), 1, () -> 1_765_000_000_000L).newPlayer(new UUID(6, seed));
        Random r = new Random(seed);
        float pitch = 40;
        long t = 0;
        for (int n = 0; n < 60; n++) {
            float up = 8 + r.nextFloat() * 10;
            double[] path = jump ? new double[]{0, 1, 0, 0} : new double[]{0.15 + r.nextDouble() * 0.1, 0.5, 0.2, 0.05};
            for (int k = 0; k < 4; k++) {
                p.onRotation(++t, 0, pitch -= (float) (up * path[k]), 0);
                if (k == 1) p.onCrystalAttack(t, 100 + n);
            }
            for (int k = 0; k < 6; k++) p.onRotation(++t, 0, pitch += (40 - pitch) / 3, 0);
            for (int k = r.nextInt(6); k >= 0; k--) p.onRotation(++t, 0, pitch, 0);
        }
        return p;
    }

    @Test
    void crystalAuraHasItsOwnName() {
        PlayerCortex p = crystals(true, 1);
        System.out.println("[aura] crystal: " + p.explain(Detector.CRYSTAL_AURA));
        java.util.List<Finding> f = p.drainFindings();
        assertTrue(f.stream().anyMatch(x -> x.type().equals("CrystalAura")));
        assertFalse(f.stream().anyMatch(x -> x.detector() == Detector.KILL_AURA));
        for (int seed = 1; seed <= 5; seed++) assertTrue(crystals(false, seed).drainFindings().isEmpty());
    }

    private static void add(PlayerProfile p, int hits, int misses) {
        for (int i = 0; i < hits; i++) p.bern("aura.moveFix").add(true);
        for (int i = 0; i < misses; i++) p.bern("aura.moveFix").add(false);
    }

    /** Caught cheating an hour ago, plays by hand now: the next finding needs new evidence, not the old total. */
    @Test
    void oldEvidenceDoesNotFlagAgain() {
        CortexEngine engine = new CortexEngine(new CortexConfig(), 1, () -> NOW);
        PlayerProfile stored = new PlayerProfile(UUID.nameUUIDFromBytes("old".getBytes()));
        add(stored, 40, 52);
        PlayerCortex first = engine.newPlayer(stored);
        first.check(first.aura);
        assertTrue(flagged(first), "enough evidence for a first finding");

        int i = Detector.KILL_AURA.ordinal();
        stored.lastFlagMillis[i] = NOW - 3_600_000L;
        stored.lastFlagP[i] = 1e-9;
        PlayerCortex later = engine.newPlayer(stored);
        add(later.profile(), 2, 0);
        later.check(later.aura);
        assertFalse(flagged(later), "two hits by hand");
        add(later.profile(), 20, 5);
        later.check(later.aura);
        assertTrue(flagged(later), "cheating again");
    }
}
