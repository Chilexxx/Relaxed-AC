package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pathing-bot and macro signatures: what must flag, and the human habits that look similar and must not. */
class AutomationSignalsTest {
    private static final long NOW = 1_765_000_000_000L;
    /** Mouse step at sensitivity 0.5. */
    private static final double STEP = 0.15;

    private static PlayerCortex player(String name) {
        return new CortexEngine(new CortexConfig(), 1, () -> NOW).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.BOT);
    }

    /** A hand on a mouse: bursts of movement in both axes, on the sensitivity grid, with pauses. */
    private static final class Mouse {
        final Random r;
        float yaw, pitch;
        double vy, vp;
        int burst;

        Mouse(long seed) {
            r = new Random(seed);
        }

        void tick() {
            if (burst > 0) {
                burst--;
                yaw += (float) (Math.rint(vy + r.nextGaussian() * 1.5) * STEP);
                pitch += (float) (Math.rint(vp + r.nextGaussian() * 0.8) * STEP);
                pitch = Math.max(-89f, Math.min(89f, pitch));
            } else if (r.nextDouble() < 0.12) {
                burst = 2 + r.nextInt(8);
                vy = r.nextGaussian() * 12;
                vp = r.nextGaussian() * 4;
            }
        }
    }

    private static void learnGrid(PlayerCortex p, Mouse m, long[] tick, int ticks) {
        for (int i = 0; i < ticks; i++) {
            m.tick();
            p.onMovementInput(1);
            p.onRotation(++tick[0], m.yaw, m.pitch, PlayerCortex.MOVING);
        }
    }

    // ------------------------------------------------------------------ yaw jitter / auto-walk

    @Test
    void yawJitterWithFrozenPitchIsFlagged() {
        PlayerCortex p = player("baritone-walk");
        Random r = new Random(3);
        long tick = 0;
        float yaw = 90, pitch = 10.05f;
        double prevOffset = 0;
        for (int i = 0; i < 6000; i++) {
            double offset = (r.nextDouble() - 0.5) * 2;
            yaw += (float) (Math.rint((offset - prevOffset) / STEP) * STEP);
            prevOffset = offset;
            p.onMovementInput(65);
            p.onRotation(++tick, yaw, pitch, PlayerCortex.MOVING);
        }
        System.out.println("[auto] jitter bot: " + p.explain(Detector.BOT));
        assertTrue(flagged(p), p.explain(Detector.BOT));
        assertTrue(p.explain(Detector.BOT).startsWith("AutoWalk"), p.explain(Detector.BOT));
    }

    @Test
    void mouseWalkingIsNotFlagged() {
        PlayerCortex p = player("human-walk");
        Mouse m = new Mouse(4);
        long[] tick = {0};
        learnGrid(p, m, tick, 60_000);
        System.out.println("[auto] human walk: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
        assertTrue(p.pValue(Detector.BOT) > 1e-2, p.explain(Detector.BOT));
    }

    /** A controller stick pushed sideways turns the camera without ever touching the pitch. No grid, no test. */
    @Test
    void controllerTurningWithoutPitchIsNotFlagged() {
        PlayerCortex p = player("controller");
        Random r = new Random(5);
        long tick = 0;
        float yaw = 0, pitch = 12.3456f;
        for (int i = 0; i < 60_000; i++) {
            int phase = (i / 40) % 6;
            if (phase == 1 || phase == 4) yaw += (float) ((phase == 1 ? 1 : -1) * (3.1 + r.nextDouble() * 2.7));
            if (i % 4000 == 0) pitch += (float) (r.nextGaussian() * 3.3333);
            p.onMovementInput(1);
            p.onRotation(++tick, yaw, pitch, PlayerCortex.MOVING);
        }
        System.out.println("[auto] controller: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    /** Mouse player whose pathing client has the yaw jitter turned off: turns, never a pitch change. */
    @Test
    void walkingWithoutEverMovingPitchIsFlaggedForMousePlayers() {
        PlayerCortex p = player("no-jitter-walk");
        Mouse m = new Mouse(6);
        long[] tick = {0};
        learnGrid(p, m, tick, 6000);
        assertFalse(flagged(p));
        Random r = new Random(7);
        float yaw = m.yaw, pitch = m.pitch;
        for (int i = 0; i < 12_000; i++) {
            if (i % 25 == 0) yaw += (float) (Math.rint((r.nextDouble() - 0.5) * 90 / STEP) * STEP);
            else if (i % 3 == 0) yaw += (float) ((r.nextBoolean() ? 1 : -1) * STEP);
            p.onMovementInput(65);
            p.onRotation(++tick[0], yaw, pitch, PlayerCortex.MOVING);
        }
        System.out.println("[auto] no-jitter walk: " + p.explain(Detector.BOT));
        assertTrue(flagged(p), p.explain(Detector.BOT));
    }

    // ------------------------------------------------------------------ target lock / snaps

    @Test
    void exactAimPointsAndOneTickSnapsAreFlagged() {
        PlayerCortex p = player("baritone-mine");
        Random r = new Random(8);
        long tick = 0;
        float yaw = 0, pitch = 30;
        for (int dig = 0; dig < 200; dig++) {
            // one tick: the whole re-aim; then the dig starts and the camera rests
            yaw += (float) (Math.rint((20 + r.nextDouble() * 60) * (r.nextBoolean() ? 1 : -1) / STEP) * STEP);
            pitch = (float) (Math.rint((10 + r.nextDouble() * 50) / STEP) * STEP);
            p.onRotation(++tick, yaw, pitch, 0);
            p.onDigStart(tick, dig, 60, 0, (float) ((r.nextDouble() - 0.5) * 0.1), (float) ((r.nextDouble() - 0.5) * 0.1), 0.05f);
            for (int i = 0; i < 8; i++) p.onRotation(++tick, yaw, pitch, PlayerCortex.DIGGING);
            p.onDigFinish(tick);
        }
        System.out.println("[auto] lock+snap bot: " + p.explain(Detector.BOT));
        assertTrue(flagged(p), p.explain(Detector.BOT));
        assertTrue(p.explain(Detector.BOT).startsWith("TargetLock"), p.explain(Detector.BOT));
    }

    /** Holding the button and strip-mining: identical break intervals, a still camera, but human aim. */
    @Test
    void stripMiningHumanIsNotFlagged() {
        PlayerCortex p = player("strip-miner");
        Mouse m = new Mouse(9);
        Random r = new Random(10);
        long[] tick = {0};
        learnGrid(p, m, tick, 3000);
        for (int dig = 0; dig < 3000; dig++) {
            // re-aim over a few ticks every now and then, otherwise the camera rests on the tunnel face
            if (dig % 7 == 0) for (int i = 0; i < 6; i++) {
                m.burst = 1;
                m.vy = r.nextGaussian() * 20;
                m.vp = r.nextGaussian() * 8;
                m.tick();
                p.onRotation(++tick[0], m.yaw, m.pitch, PlayerCortex.MOVING);
            }
            float canonYaw = (float) (r.nextGaussian() * 6), canonPitch = (float) (r.nextGaussian() * 5);
            p.onDigStart(tick[0], dig, 11, 0, canonYaw, canonPitch, (float) Math.hypot(canonYaw, canonPitch));
            for (int i = 0; i < 12; i++) {
                p.onMovementInput(1);
                p.onRotation(++tick[0], m.yaw, m.pitch, PlayerCortex.DIGGING | (i < 4 ? PlayerCortex.MOVING : 0));
            }
            p.onDigFinish(tick[0]);
        }
        System.out.println("[auto] strip miner: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    /** Fast flicks between targets that happen to fit in a tick now and then are human. */
    @Test
    void occasionalOneTickFlicksAreNotFlagged() {
        PlayerCortex p = player("flicker");
        Random r = new Random(11);
        long tick = 0;
        float yaw = 0, pitch = 20;
        for (int dig = 0; dig < 2000; dig++) {
            int ticks = r.nextDouble() < 0.04 ? 1 : 2 + r.nextInt(4);
            double dy = (20 + r.nextDouble() * 40) * (r.nextBoolean() ? 1 : -1), dp = r.nextGaussian() * 10;
            for (int i = 0; i < ticks; i++) {
                yaw += (float) (Math.rint(dy / ticks / STEP) * STEP);
                pitch += (float) (Math.rint(dp / ticks / STEP + r.nextGaussian()) * STEP);
                pitch = Math.max(-80f, Math.min(80f, pitch));
                p.onRotation(++tick, yaw, pitch, 0);
            }
            float cy = (float) (r.nextGaussian() * 5), cp = (float) (r.nextGaussian() * 4);
            p.onDigStart(tick, dig, 30, 5, cy, cp, (float) Math.hypot(cy, cp));
            for (int i = 0; i < 6; i++) {
                if (r.nextDouble() < 0.3) pitch += (float) ((r.nextBoolean() ? 1 : -1) * STEP);
                p.onRotation(++tick, yaw, pitch, PlayerCortex.DIGGING);
            }
            p.onDigFinish(tick);
        }
        System.out.println("[auto] flicker: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    // ------------------------------------------------------------------ repeated sequences

    @Test
    void replayedRotationLoopIsFlagged() {
        PlayerCortex p = player("rotation-macro");
        float[] loopYaw = {0, 4.5f, 4.5f, 0, -3.0f, -6.0f, 0, 0, 1.5f, -1.5f, 0, 0};
        float[] loopPitch = {0, 0, 1.5f, 0, 0, -1.5f, 0, 0, 0, 0, 0, 0};
        long tick = 0;
        float yaw = 0, pitch = 0;
        for (int i = 0; i < 6000; i++) {
            yaw += loopYaw[i % loopYaw.length];
            pitch += loopPitch[i % loopPitch.length];
            p.onRotation(++tick, yaw, pitch, 0);
        }
        System.out.println("[auto] rotation macro: " + p.explain(Detector.BOT));
        assertTrue(flagged(p), p.explain(Detector.BOT));
        assertTrue(p.explain(Detector.BOT).startsWith("Repeated rotation"), p.explain(Detector.BOT));
    }

    /** A held stick or keyboard-look mod turns at a constant rate: periodic, but never back and forth. */
    @Test
    void constantSpinIsNotARepeatedSequence() {
        PlayerCortex p = player("spinner");
        long tick = 0;
        float yaw = 0;
        for (int i = 0; i < 20_000; i++) {
            yaw += i % 2 == 0 ? 6.0f : 9.0f; // 2 and 3 frames per tick at a steady frame rate
            p.onRotation(++tick, yaw, 5.5f, 0);
        }
        System.out.println("[auto] spinner: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void farmMacroInputLoopIsFlagged() {
        PlayerCortex p = player("farm-macro");
        long tick = 0;
        for (int cycle = 0; cycle < 60; cycle++) {
            for (int i = 0; i < 96; i++, tick++) p.onMovementInput(4);
            for (int i = 0; i < 3; i++, tick++) p.onMovementInput(1);
            for (int i = 0; i < 96; i++, tick++) p.onMovementInput(8);
            for (int i = 0; i < 3; i++, tick++) p.onMovementInput(1);
        }
        System.out.println("[auto] farm macro: " + p.explain(Detector.BOT));
        assertTrue(flagged(p), p.explain(Detector.BOT));
        assertTrue(p.explain(Detector.BOT).startsWith("Repeated movement"), p.explain(Detector.BOT));
    }

    /** A person walking the same rows by hand never holds a key for the same number of ticks four times over. */
    @Test
    void handFarmingAndStrafeTappingAreNotFlagged() {
        PlayerCortex p = player("hand-farmer");
        Random r = new Random(12);
        for (int cycle = 0; cycle < 4000; cycle++) {
            int a = 90 + r.nextInt(9), b = 2 + r.nextInt(3);
            for (int i = 0; i < a; i++) p.onMovementInput(4);
            for (int i = 0; i < b; i++) p.onMovementInput(1);
            for (int i = 0; i < a + r.nextInt(5) - 2; i++) p.onMovementInput(8);
            for (int i = 0; i < b; i++) p.onMovementInput(1);
        }
        // sprint-reset tapping in a fight: very short holds repeat by chance, but never for long
        for (int i = 0; i < 40_000; i++) {
            int hold = 1 + r.nextInt(3);
            for (int k = 0; k < hold; k++) p.onMovementInput(65);
            for (int k = 0; k < 1 + r.nextInt(2); k++) p.onMovementInput(0);
        }
        System.out.println("[auto] hand farmer: " + p.explain(Detector.BOT));
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void periodDetectionNeedsBackAndForth() {
        float[] yaw = new float[256], pitch = new float[256];
        for (int i = 0; i < 256; i++) yaw[i] = i % 3 == 0 ? 2f : 0f;
        assertFalse(AutomationSignals.periodic(yaw, pitch, 256));
        for (int i = 0; i < 256; i++) yaw[i] = i % 4 == 0 ? 2f : i % 4 == 2 ? -2f : 0f;
        assertTrue(AutomationSignals.periodic(yaw, pitch, 256));
        Random r = new Random(13);
        for (int i = 0; i < 256; i++) yaw[i] = (float) (Math.rint(r.nextGaussian() * 3) * STEP);
        assertFalse(AutomationSignals.periodic(yaw, pitch, 256));
    }

    // ------------------------------------------------------------------ timed clicks on one block

    private static PlayerCortex clocked(String name, long[] clock) {
        return new CortexEngine(new CortexConfig(), 1, () -> clock[0]).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
    }

    /** A script presses the farm button every five minutes; its timer and the client tick drift by a tick. */
    @Test
    void buttonOnAFixedTimerIsFlagged() {
        long[] clock = {NOW};
        PlayerCortex p = clocked("button-script", clock);
        Random r = new Random(11);
        long tick = 0;
        int presses = 0;
        boolean flagged = false;
        for (; presses < 40 && !flagged; presses++) {
            long gap = 6000 + r.nextInt(2);
            tick += gap;
            clock[0] += gap * 50 + r.nextInt(30);
            p.onBlockUse(tick, 10, 64, -3);
            flagged = flagged(p);
        }
        System.out.println("[auto] fixed timer: flagged after " + presses + " presses: " + p.explain(Detector.BOT));
        assertTrue(flagged, p.explain(Detector.BOT));
        assertTrue(p.explain(Detector.BOT).startsWith("Timed clicks"), p.explain(Detector.BOT));
        assertTrue(presses <= 35, "took " + presses + " presses");
    }

    /** The same script that flicks a lever on and off again half a second later. */
    @Test
    void leverPulseOnAFixedTimerIsFlagged() {
        long[] clock = {NOW};
        PlayerCortex p = clocked("lever-script", clock);
        long tick = 0;
        boolean flagged = false;
        for (int i = 0; i < 40 && !flagged; i++) {
            tick += 2400;
            clock[0] += 2400 * 50;
            p.onBlockUse(tick, 10, 64, -3);
            tick += 10;
            clock[0] += 500;
            p.onBlockUse(tick, 10, 64, -3);
            flagged = flagged(p);
        }
        assertTrue(flagged, p.explain(Detector.BOT));
    }

    /** A person who comes back to the button every few minutes, give or take some seconds, and never moves the mouse. */
    @Test
    void handPressedButtonIsNotFlagged() {
        long[] clock = {NOW};
        PlayerCortex p = clocked("button-hand", clock);
        Random r = new Random(12);
        long tick = 0;
        for (int i = 0; i < 3000; i++) {
            long gap = 6000 + (long) (r.nextGaussian() * 60);
            tick += gap;
            clock[0] += gap * 50;
            p.onBlockUse(tick, 10, 64, -3);
            assertFalse(flagged(p), i + ": " + p.explain(Detector.BOT));
        }
        System.out.println("[auto] hand button: " + p.explain(Detector.BOT));
    }

    /** A person who presses the button the moment a signal that comes every 30 seconds shows up: reaction time varies. */
    @Test
    void reactingToARegularSignalIsNotFlagged() {
        for (int seed = 0; seed < 20; seed++) {
            long[] clock = {NOW};
            PlayerCortex p = clocked("button-cue-" + seed, clock);
            Random r = new Random(100 + seed);
            for (int i = 1; i <= 1500; i++) {
                double reactMs = 260 + r.nextGaussian() * (seed < 10 ? 80 : 45);
                long atMs = i * 30_000L + (long) reactMs;
                clock[0] = NOW + atMs;
                p.onBlockUse(atMs / 50, 10, 64, -3);
                assertFalse(flagged(p), seed + "/" + i + ": " + p.explain(Detector.BOT));
            }
            if (seed == 0) System.out.println("[auto] cue reaction: " + p.explain(Detector.BOT));
        }
    }

    /** A weight on the mouse button in front of a block a piston brings back every 30 seconds: the world's timer. */
    @Test
    void heldButtonOnABlockThatComesAndGoesIsNotFlagged() {
        long[] clock = {NOW};
        PlayerCortex p = clocked("mouse-weight", clock);
        long tick = 0;
        for (int i = 0; i < 400; i++) {
            tick += 600;
            for (int k = 0; k < 5; k++) {
                clock[0] = NOW + (tick + k * 4L) * 50;
                p.onBlockUse(tick + k * 4L, 10, 64, -3);
            }
            tick += 16;
            assertFalse(flagged(p), i + ": " + p.explain(Detector.BOT));
        }
    }

    /** Somebody clicking a lever over and over never reaches the pause that counts. */
    @Test
    void spamClickingIsNotATimer() {
        long[] clock = {NOW};
        PlayerCortex p = clocked("lever-spam", clock);
        long tick = 0;
        for (int i = 0; i < 5000; i++) {
            tick += 5;
            clock[0] += 250;
            p.onBlockUse(tick, 10, 64, -3);
        }
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    /** Walks a bridge along +z: every {@code gap} ticks a block goes in, and {@code land} ticks later it is stood on. */
    private static long bridge(PlayerCortex p, long tick, int blocks, int[] gaps, int clicksPerBlock, boolean sneak) {
        int z = 0;
        for (int i = 0; i < blocks; i++) {
            int gap = gaps[i % gaps.length];
            for (int t = 1; t <= gap; t++) {
                tick++;
                if (t == gap) {
                    for (int c = 1; c < clicksPerBlock; c++) p.onUseClick(); // clicks that place nothing
                    p.onUseClick();
                    z++;
                    p.onPlacedCell(tick, 0, 63, z, Float.NaN);
                }
                // stands on the block placed two ticks ago
                int under = t >= 2 ? z : z - 1;
                p.onStanding(tick, true, 0, 63, Math.max(under, 0), sneak && t == 1);
            }
        }
        return tick;
    }

    @Test
    void bridgingWithOneComputedClickPerBlockIsFlagged() {
        PlayerCortex p = player("scaffold-fast");
        bridge(p, 0, 40, new int[]{4, 5, 4, 5, 5}, 1, false);
        assertTrue(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void spamClickedBridgeIsNotFlagged() {
        PlayerCortex p = player("god-bridger");
        long tick = 0;
        for (int run = 0; run < 200; run++) tick = bridge(p, tick + 100, 30, new int[]{4, 5, 4, 5, 5}, 3, false);
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void sneakBridgingIsNotFlagged() {
        PlayerCortex p = player("sneak-bridger");
        long tick = 0;
        // one click per block, as slow or as fast as the sneak key allows
        for (int run = 0; run < 200; run++) tick = bridge(p, tick + 100, 30, new int[]{5, 6, 5}, 1, true);
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void stopAndGoBridgingWithoutSneakIsNotFlagged() {
        PlayerCortex p = player("careful-builder");
        long tick = 0;
        for (int run = 0; run < 200; run++) tick = bridge(p, tick + 100, 30, new int[]{8, 9, 11}, 1, false);
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void buildingAFloorFromSolidGroundIsNotFlagged() {
        PlayerCortex p = player("floor-builder");
        long tick = 0;
        for (int i = 0; i < 5000; i++) {
            tick += 4; // held button
            p.onUseClick();
            p.onPlacedCell(tick, 1, 63, i, Float.NaN);
            p.onStanding(tick, true, 0, 63, i, false); // stands on the old floor next to it
        }
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    /** Pillars up: a jump every {@code period} ticks, the block clicked {@code offset} ticks into it. */
    private static long tower(PlayerCortex p, long tick, int blocks, int period, java.util.function.IntUnaryOperator offset,
                              int clicksPerJump) {
        float[] height = {0.42F, 0.7532F, 1.0013F, 1.1661F, 1.2492F, 1.1708F, 1.0156F};
        for (int i = 0; i < blocks; i++) {
            int at = offset.applyAsInt(i);
            for (int t = 0; t < period; t++) {
                tick++;
                if (t == at) {
                    for (int c = 1; c < clicksPerJump; c++) p.onUseClick();
                    p.onUseClick();
                    p.onPlacedCell(tick, 0, 64 + i, 0, height[at]);
                }
                boolean landed = t >= 8;
                p.onStanding(tick, landed, 0, 64 + i, 0, false);
            }
        }
        return tick;
    }

    @Test
    void towerClickedOnTheSameTickOfEveryJumpIsFlagged() {
        PlayerCortex p = player("scaffold-tower");
        tower(p, 0, 60, 10, i -> 3, 1);
        assertTrue(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void towerClickedByHandIsNotFlagged() {
        PlayerCortex p = player("pillar-by-hand");
        Random r = new Random(11);
        long tick = 0;
        // one click per jump, around the top of the jump, half a tick of spread
        for (int run = 0; run < 100; run++) {
            tick = tower(p, tick + 200, 40, 10, i -> Math.max(2, Math.min(6, (int) Math.round(4 + r.nextGaussian() * 0.5))), 1);
        }
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void towerWithAHeldButtonIsNotFlagged() {
        PlayerCortex p = player("pillar-held");
        long tick = 0;
        // the held button repeats every 4 ticks against a 10 tick jump: the click lands on tick 4, then 6, and one is wasted
        for (int run = 0; run < 100; run++) tick = tower(p, tick + 200, 40, 10, i -> i % 2 == 0 ? 4 : 6, 2);
        assertFalse(flagged(p), p.explain(Detector.BOT));
    }

    /** One lap of a farm: rows of different length with a step sideways; {@code off} is how far a key is held too long. */
    private static void lap(PlayerCortex p, int rows, java.util.function.IntUnaryOperator off) {
        for (int row = 0; row < rows; row++) {
            int length = 60 + row * 37 % 80;
            press(p, row % 2 == 0 ? 4 : 8, length, off);
            press(p, 1, 5, off);
        }
        press(p, 2, 200, off);
    }

    private static void press(PlayerCortex p, int keys, int ticks, java.util.function.IntUnaryOperator off) {
        int n = Math.max(1, ticks + off.applyAsInt(ticks));
        for (int i = 0; i < n; i++) p.onMovementInput(keys);
    }

    @Test
    void sameFarmTwiceIsFlagged() {
        PlayerCortex p = player("farmTwice");
        Random r = new Random(5);
        lap(p, 90, t -> 0);
        assertFalse(flagged(p), "one lap");
        lap(p, 90, t -> r.nextInt(8) == 0 ? 1 : 0); // a late tick now and then
        java.util.List<Finding> found = p.drainFindings();
        assertTrue(found.stream().anyMatch(f -> f.type().equals("Macro")), "the same farm twice");
    }

    @Test
    void handFarmingTheSameRowsIsNotFlagged() {
        for (int seed = 0; seed < 60; seed++) {
            Random r = new Random(seed);
            PlayerCortex p = player("hand" + seed);
            // a very steady hand: 0.1 s off at most of the time, however long the row
            for (int lap = 0; lap < 25; lap++) lap(p, 40, t -> (int) Math.rint(r.nextGaussian() * Math.min(2.0, 0.08 * t)));
            assertFalse(flagged(p), "seed " + seed);
        }
    }
}
