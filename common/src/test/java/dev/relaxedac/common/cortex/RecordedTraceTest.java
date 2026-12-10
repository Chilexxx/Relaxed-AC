package dev.relaxedac.common.cortex;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replays what real clients sent to the test network (recorded by the plugin's Cortex trace):
 * the Baritone 26.2 build walking and mining, and the unmodified client doing the same by hand.
 *
 * <p>Trace lines: {@code R tick yaw pitch flags keys} (one per client tick), {@code D tick x y z canonYaw
 * canonPitch centre} (dig start), {@code F tick} (dig finished), {@code P tick x y z face} (placement).
 */
class RecordedTraceTest {
    private static final long NOW = 1_765_000_000_000L;

    private static PlayerCortex replay(String name, int times) throws IOException {
        PlayerCortex p = new CortexEngine(new CortexConfig(), 1, () -> NOW).newPlayer(UUID.nameUUIDFromBytes(name.getBytes()));
        long offset = 0;
        for (int run = 0; run < times; run++) {
            long last = 0;
            InputStream in = RecordedTraceTest.class.getResourceAsStream("/traces/" + name + ".log.gz");
            assertNotNull(in, name);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new GZIPInputStream(in), StandardCharsets.UTF_8))) {
                boolean first = true;
                for (String line; (line = r.readLine()) != null; ) {
                    String[] a = line.split(" ");
                    long tick = Long.parseLong(a[1]) + offset;
                    last = tick;
                    switch (a[0]) {
                        case "R" -> {
                            int flags = Integer.parseInt(a[4]);
                            if (first) flags |= PlayerCortex.FORCED; // a new session starts with a teleport
                            first = false;
                            p.onMovementInput(Integer.parseInt(a[5]));
                            p.onRotation(tick, Float.parseFloat(a[2]), Float.parseFloat(a[3]), flags);
                        }
                        case "D" -> p.onDigStart(tick, Integer.parseInt(a[2]), Integer.parseInt(a[3]), Integer.parseInt(a[4]),
                                Float.parseFloat(a[5]), Float.parseFloat(a[6]), Float.parseFloat(a[7]));
                        case "F" -> p.onDigFinish(tick);
                        case "P" -> p.onPlace(tick, Integer.parseInt(a[2]), Integer.parseInt(a[3]), Integer.parseInt(a[4]),
                                Integer.parseInt(a[5]));
                        default -> { }
                    }
                }
            }
            offset = last + 100;
        }
        return p;
    }

    private static String counts(PlayerCortex p) {
        StringBuilder sb = new StringBuilder();
        PlayerProfile profile = p.exportProfile();
        for (String key : new String[]{BotAnalyzer.CENTER, AutomationSignals.JITTER, AutomationSignals.AUTOWALK, AutomationSignals.LOCK,
                AutomationSignals.SNAP, AutomationSignals.ROT_REPEAT, AutomationSignals.INPUT_REPEAT, AutomationSignals.COMBINED}) {
            BernoulliEvidence b = profile.bernoulli(key);
            sb.append(' ').append(key.substring(4)).append('=').append(b == null ? "-" : b.hits() + "/" + b.trials());
        }
        return sb.toString();
    }

    private static boolean flagged(PlayerCortex p) {
        return p.drainFindings().stream().anyMatch(f -> f.detector() == Detector.BOT);
    }

    @Test
    void baritoneWalkingAndMiningIsFlagged() throws IOException {
        PlayerCortex p = replay("baritone-default", 1);
        System.out.println("[trace] baritone: " + p.explain(Detector.BOT) + " |" + counts(p));
        assertTrue(flagged(p), p.explain(Detector.BOT));
    }

    @Test
    void baritoneWithoutYawJitterIsFlagged() throws IOException {
        PlayerCortex p = replay("baritone-nojitter", 1);
        System.out.println("[trace] baritone, jitter off: " + p.explain(Detector.BOT) + " |" + counts(p));
        assertTrue(flagged(p), p.explain(Detector.BOT));
    }

    /** The unmodified client mining and building by hand, replayed three times over: no evidence builds up. */
    @Test
    void vanillaClientIsNotFlagged() throws IOException {
        for (String trace : new String[]{"vanilla-mining", "vanilla-building"}) {
            PlayerCortex p = replay(trace, 3);
            System.out.println("[trace] " + trace + ": " + p.explain(Detector.BOT) + " |" + counts(p));
            assertFalse(flagged(p), p.explain(Detector.BOT));
            assertTrue(p.pValue(Detector.BOT) > 1e-2, p.explain(Detector.BOT));
        }
    }
}
