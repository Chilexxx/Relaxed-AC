package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Edge-jump (auto-parkour), freecam/ESP and auto-mine bot tests. */
class MovementInteractionTest {
    private static final long NOW = 1_765_000_000_000L;

    private static PlayerCortex player(String name) {
        return new CortexEngine(new CortexConfig(), 1, () -> NOW).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
    }

    private static boolean flagged(PlayerCortex p, Detector d) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == d);
    }

    // ------------------------------------------------------------------ edge jump

    @Test
    void humanParkourTimingIsNotFlagged() {
        PlayerCortex p = player("parkour-human");
        Random r = new Random(1);
        long t = 0;
        for (int i = 0; i < 2000; i++) {
            double u = r.nextDouble();
            int walkOff = u < 0.40 ? 0 : u < 0.75 ? 1 : u < 0.93 ? 2 : 3; // skilled: 40% on the last tick
            t += 1_000_000_000L;
            p.onJump(new JumpSample(t, walkOff, 3 + r.nextInt(20), r.nextDouble() * 0.6, 0.22 + r.nextDouble() * 0.1, false));
        }
        System.out.println("[edge] human: " + p.explain(Detector.EDGE_JUMP));
        assertFalse(flagged(p, Detector.EDGE_JUMP));
        assertTrue(p.pValue(Detector.EDGE_JUMP) > 1e-3);
    }

    @Test
    void lastTickJumperIsFlagged() {
        PlayerCortex p = player("parkour-bot");
        Random r = new Random(2);
        long t = 0;
        for (int i = 0; i < 120; i++) {
            int walkOff = r.nextDouble() < 0.97 ? 0 : 1;
            t += 1_000_000_000L;
            p.onJump(new JumpSample(t, walkOff, 3 + r.nextInt(20), r.nextDouble() * 0.28, 0.28, false));
        }
        System.out.println("[edge] bot: " + p.explain(Detector.EDGE_JUMP));
        assertTrue(flagged(p, Detector.EDGE_JUMP), "p=" + p.pValue(Detector.EDGE_JUMP));
    }

    @Test
    void jumpsWithoutChoiceAreIgnored() {
        PlayerCortex p = player("neo");
        for (int i = 0; i < 500; i++) {
            // landed 1 tick ago: the player could not have jumped earlier
            p.onJump(new JumpSample(i * 1_000_000_000L, 0, 1, 0.1, 0.28, false));
        }
        assertFalse(flagged(p, Detector.EDGE_JUMP));
        assertTrue(p.pValue(Detector.EDGE_JUMP) >= 1.0);
    }

    // ------------------------------------------------------------------ freecam

    @Test
    void occasionalNoLineOfSightIsNotFlagged() {
        PlayerCortex p = player("legit-builder");
        Random r = new Random(3);
        long t = 0;
        for (int i = 0; i < 1500; i++) {
            t += (long) (r.nextDouble() * 3e9);
            boolean los = r.nextDouble() > 0.04;
            boolean burst = r.nextDouble() < 0.01; // lag spike: a few no-LOS in a row
            Interaction.Kind kind = Interaction.Kind.values()[r.nextInt(Interaction.Kind.values().length)];
            p.onInteraction(new Interaction(t, kind, los && !burst, r.nextDouble() * (los ? 15 : 40), 3, r.nextBoolean(), false));
            if (burst) {
                for (int k = 0; k < 4; k++) {
                    t += 50_000_000L;
                    p.onInteraction(new Interaction(t, Interaction.Kind.BLOCK_BREAK_START, false, 30, 3, true, false));
                }
            }
        }
        System.out.println("[freecam] legit: " + p.explain(Detector.FREECAM));
        assertFalse(flagged(p, Detector.FREECAM));
        assertTrue(p.pValue(Detector.FREECAM) > 1e-3);
    }

    @Test
    void freecamInteractionsAreFlagged() {
        PlayerCortex p = player("freecam");
        Random r = new Random(4);
        long t = 0;
        for (int i = 0; i < 90; i++) {
            t += 3_000_000_000L + (long) (r.nextDouble() * 4e9);
            boolean cam = r.nextDouble() < 0.6;
            Interaction.Kind kind = r.nextBoolean() ? Interaction.Kind.CONTAINER_OPEN : Interaction.Kind.BLOCK_BREAK_START;
            p.onInteraction(cam
                    ? new Interaction(t, kind, false, 40 + r.nextDouble() * 100, 12, true, kind == Interaction.Kind.CONTAINER_OPEN)
                    : new Interaction(t, kind, true, r.nextDouble() * 10, 3, false, false));
        }
        System.out.println("[freecam] cheater: " + p.explain(Detector.FREECAM));
        assertTrue(flagged(p, Detector.FREECAM), "p=" + p.pValue(Detector.FREECAM));
    }

    // ------------------------------------------------------------------ auto-mine bot

    @Test
    void baritoneStyleCentreAimingIsFlaggedButHumanIsNot() {
        PlayerCortex human = player("miner");
        PlayerCortex bot = player("baritone");
        Random r = new Random(5);
        long t = 0;
        for (int i = 0; i < 400; i++) {
            t += 400_000_000L;
            int[] faces = new int[]{4, 4, 4, 4, 4, 4};
            float humanErr = (float) Math.abs(r.nextGaussian() * 9);
            float botErr = (float) Math.abs(r.nextGaussian() * 0.08);
            human.onBlockBreak(new BlockBreak(t, "w", Dimension.OVERWORLD, i, -58, 0, BlockClass.STONE, faces, t - 250_000_000L, humanErr));
            bot.onBlockBreak(new BlockBreak(t, "w", Dimension.OVERWORLD, i, -58, 0, BlockClass.STONE, faces, t - 250_000_000L, botErr));
        }
        System.out.println("[bot] human: " + human.explain(Detector.BOT));
        System.out.println("[bot] bot: " + bot.explain(Detector.BOT));
        assertFalse(flagged(human, Detector.BOT));
        assertTrue(flagged(bot, Detector.BOT), "p=" + bot.pValue(Detector.BOT));
        // a straight tunnel repeats the same step: the supporting feature is reported, for both (never a trigger)
        assertTrue(bot.explain(Detector.BOT).contains("repeated path segments"), bot.explain(Detector.BOT));
    }
}
