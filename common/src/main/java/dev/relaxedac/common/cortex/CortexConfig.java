package dev.relaxedac.common.cortex;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cortex settings. Plain public fields with conservative defaults; build one, optionally
 * {@link #apply(Map)} a config section to it, and hand it to {@link CortexEngine} (which takes a copy —
 * mutating the instance afterwards has no effect; use {@link CortexEngine#reload}).
 *
 * <p>Keys passed to {@link #apply} are matched against field names ignoring case, dots, dashes and
 * underscores, so {@code xray.alternatives}, {@code xray-alternatives} and {@code xrayAlternatives} all
 * set {@link #xrayAlternatives}.
 */
public final class CortexConfig implements Cloneable {
    // ---------------------------------------------------------------- general
    public boolean enabled = true;
    public boolean xrayEnabled = true;
    public boolean autoClickerEnabled = true;
    public boolean aimEnabled = true;
    public boolean autoFishEnabled = true;
    public boolean botEnabled = true;
    public boolean edgeJumpEnabled = true;
    public boolean freecamEnabled = true;
    public boolean killAuraEnabled = true;
    /** The same turn tests on end crystals only, counted apart from fights with players and mobs. */
    public boolean crystalAuraEnabled = true;

    /** A detector may only flag when its (anytime-valid) p-value is at or below this. */
    public double flagP = 1e-6;
    /** ...and the combiner's probability is at least this. */
    public double minConfidence = 0.5;
    /** Minimum time between two findings of the same detector for one player. */
    public long findingCooldownMillis = 120_000;
    /** A repeated finding additionally needs the p-value to have dropped by this factor. */
    public double reflagFactor = 0.1;
    /** Players at/above this suspicion (or with any detector p &le; {@link #suspectedP}) never feed baselines. */
    public double suspectedThreshold = 0.2;
    public double suspectedP = 1e-3;
    /** Population null-rate adaptation needs this many contributing players. */
    public int populationMinPlayers = 50;
    /** Adapted null rate = max(prior, population mean + this × sd). Only ever raises the prior. */
    public double populationSdMult = 4.0;
    /** Online combiner: SGD learning rate, per-update per-weight step cap, pull toward prior weights. */
    public double learningRate = 0.02;
    public double maxWeightStep = 0.05;
    public double weightPull = 0.01;

    public double vlXray = 10;
    public double vlAutoClicker = 5;
    public double vlAim = 5;
    public double vlAutoFish = 5;
    public double vlBot = 5;
    public double vlEdgeJump = 5;
    public double vlFreecam = 5;
    public double vlKillAura = 5;
    public double vlCrystalAura = 5;

    // ---------------------------------------------------------------- x-ray
    /** Alternative locations per session (N). p resolution is 1/(N+1). */
    public int xrayAlternatives = 199;
    /** Fewer valid alternatives than this → session inconclusive (no evidence either way). */
    public int xrayMinAlternatives = 49;
    /** Candidates generated = alternatives × oversample: deep digs moved sideways often meet caves, so most get rejected. */
    public double xrayOversample = 4.0;
    public int xrayMinRadius = 24;
    public int xrayMaxRadius = 96;
    public int xrayMaxPlanPositions = 400_000;
    /** Blind-dig path blocks needed for a session to be tested. */
    public int xrayMinPathBlocks = 40;
    /** Session is closed and tested once its blind path reaches this length. */
    public int xrayMaxPathBlocks = 256;
    public long xraySessionGapMillis = 180_000;
    /** A break farther than this (Chebyshev) from the previous break starts a new session. */
    public int xraySessionMaxJump = 24;
    /** Breaks within this Chebyshev distance of an already seen ore are "reactive" and masked. */
    public int xrayMaskRadius = 2;
    /** Alternatives may be at most this much more open (air/fluid in the shell) than the real path. */
    public double xrayOpenTolerance = 0.10;
    /**
     * Share of an alternative's dig path that may hit something other than natural stone/ore (a cave, water,
     * dirt) before the alternative is dropped. Those blocks count as open space for the open-space test. At 0 a
     * long shaft down from the surface crosses some cave in nearly every alternative and no session is judged.
     */
    public double xrayPathTolerance = 0.05;
    /** Only the lowest this many layers of a session's dig are tested (0 = the whole dig). */
    public int xrayPathBand = 24;
    public int xrayMaxPendingPlans = 4;
    /** Fisher combined p-value needed to flag. */
    public double xrayFlagP = 1e-6;
    /** Alternative trigger: e-CUSUM wealth (e-values calibrated from session p-values) reaching this. */
    public double xrayEThreshold = 1e8;
    public int xrayMinSessions = 3;
    /** Sessions with p &le; 0.01 needed. */
    public int xrayMinSignificantSessions = 2;
    /** Blind veins needed across all sessions, each ore counted by its worth against {@link #xrayValuableWeight} (20 iron veins = 4 diamond veins). */
    public int xrayMinValuableVeins = 4;
    public double xrayValuableWeight = 0.25;
    public double xrayWeightCoal = 0.01;
    public double xrayWeightCopper = 0.02;
    public double xrayWeightIron = 0.05;
    public double xrayWeightGold = 0.3;
    public double xrayWeightRedstone = 0.1;
    public double xrayWeightLapis = 0.2;
    public double xrayWeightEmerald = 0.6;
    public double xrayWeightDiamond = 1.0;
    public double xrayWeightDebris = 1.0;
    public double xrayWeightNetherGold = 0.05;
    public double xrayWeightQuartz = 0.01;
    public double xrayWeightContainer = 0.0;
    public double xrayWeightSpawner = 0.0;

    // ---------------------------------------------------------------- auto clicker
    public int clickWindow = 100;
    /** A gap longer than this (client ticks) ends a click burst; the gap itself is not used. */
    public int clickBurstGapTicks = 8;
    /** Windows below this CPS are ignored (not combat clicking). */
    public double clickMinCps = 7;
    /** Tell 1: delay standard deviation at or below this (ticks) = constant clicker. */
    public double clickConstSd = 0.3;
    /** Tell 2: phase-locked (cumulative tick residual band &le; this) with no pauses. */
    public double clickLockBand = 1.25;
    /**
     * Tell 3, even tempo: no double click, no pause and a tempo dispersion index at or below this in a window.
     * Steady humans can match it too, so it is a separate sub-test that stays silent until the server's own
     * players have set how often they produce it (see {@link #clickEvenMinPlayers}).
     */
    public double clickDispersionMax = 1.25;
    /** Players (each with 30+ judged windows) the even-tempo population rate needs before that test may flag. */
    public int clickEvenMinPlayers = 30;
    /** Floor of the even-tempo null rate; the server's players raise it to their mean + populationSdMult·sd. */
    public double clickEvenNullRate = 0.35;
    public int clickEvenMinWindows = 30;
    public int clickEvenMinHits = 20;
    /** Composite null: a human's long-run rate of machine-like windows is at most this. */
    public double clickNullRate = 0.25;
    public int clickMinWindows = 8;
    public int clickMinHits = 6;
    /** Clock-timed attacks: gaps of this many client ticks (inclusive) count, shorter ones are spam clicking. */
    public int cadenceMinGap = 9;
    public int cadenceMaxGap = 40;
    /** Gaps in one run; a run is a hit when they are all identical. */
    public int cadenceRun = 8;
    public double cadenceNullRate = 0.05;
    public int cadenceMinRuns = 6;
    /** A gap this much longer or shorter than the one before starts a new run (a new engagement). */
    public int cadenceRestartDiff = 4;

    // ---------------------------------------------------------------- aim
    public int aimGridSamples = 256;
    /** Fraction of pitch deltas on the sensitivity grid needed to trust the grid. */
    public double aimGridCoherence = 0.9;
    /** A delta is off-grid when |Δ/step − round(Δ/step)| exceeds this (in mouse counts). */
    public double aimGridTolerance = 0.1;
    public int aimSegmentTicks = 10;
    public int aimMinBaselineSegments = 50;
    public double aimOffGridFloor = 0.10;
    public double aimZeroPitchFloor = 0.25;
    public int aimLockWindow = 40;
    public double aimLockMinTargetSpeed = 1.0;
    public double aimLockErrorFraction = 0.08;
    public double aimLockAbsoluteDeg = 0.6;
    public double aimLockNullRate = 0.15;
    public double aimSnapFromDeg = 15;
    public double aimSnapLandDeg = 0.35;
    public double aimSnapMinRotation = 10;
    public double aimSnapNullRate = 0.10;
    public double aimFlickMinDeg = 10;
    public double aimFlickReturnTolerance = 0.15;
    public double aimFlickNullRate = 0.05;
    public int aimAttackRotWindow = 60;
    public double aimAttackRotNullRate = 0.10;
    public double aimSwitchMinSeparation = 40;
    public int aimSwitchMaxTicks = 2;
    public double aimSwitchNullRate = 0.20;
    public int aimMinHits = 8;

    // ---------------------------------------------------------------- kill aura (turn shape, timing, move fix)
    /**
     * Impulse turn onto a new target: within {@code auraImpulseWindowTicks} before an attack on a newly chosen
     * target, one tick turns at least {@code auraImpulseMinDeg}, the tick before it turned at most
     * {@code auraImpulseOnsetShare} of that, and the tick after it turns no faster (the turn starts at full speed).
     * A hand needs at least one tick to accelerate a flick; a rotation that is set, not moved, does not.
     */
    public int auraImpulseWindowTicks = 10;
    public double auraImpulseMinDeg = 10;
    public double auraImpulseOnsetShare = 0.25;
    /** A target counts as newly chosen when it differs from the last one attacked, or after this many ticks. */
    public int auraReacquireTicks = 40;
    /**
     * The recorded player turned 0 of 58 big turns and 0 of 7 acquisitions this way (fastest turns 4-6 ticks), but
     * a flick of 2-3 ticks (aim-trainer speed, 30° in 130 ms) starts with a short first tick too: simulated, 18%
     * to 22% of such acquisitions pass. The null covers that; servers can lower it after calibration.
     */
    public double auraImpulseNullRate = 0.25;
    public int auraImpulseMinTrials = 10;
    public int auraImpulseMinHits = 6;
    /**
     * Cooldown lock: of the attacks that come within -2..+3 ticks of the first tick the attack is fully charged
     * (counted from the last attack or swing), the share on exactly that tick. Rhythmic humans aiming for the
     * charge land on it about half the time at best, spam clickers rarely.
     */
    public double auraCooldownNullRate = 0.55;
    public int auraCooldownMinTrials = 30;
    public int auraCooldownMinHits = 20;
    /**
     * Move fix (silent rotations): over {@code auraMoveFixTicks} ticks the yaw turns at least
     * {@code auraMoveFixMinTurn}° while movement keys are held, the keys change, and at every tick of it the
     * direction the keys push in the world stays within {@code auraMoveFixToleranceDeg}° of where it pointed
     * before — the keys were re-mapped to the new yaw in the very ticks it turned. (A move fix keeps that direction
     * within ±22.5° of the camera's, so it never drifts more than 45° plus the camera's own turn.)
     */
    public int auraMoveFixTicks = 5;
    public double auraMoveFixMinTurn = 60;
    public double auraMoveFixToleranceDeg = 50;
    public double auraMoveFixNullRate = 0.10;
    public int auraMoveFixMinTrials = 15;
    public int auraMoveFixMinHits = 6;
    /** Move-fix windows are judged only this many ticks after an attack. */
    public int auraMoveFixCombatTicks = 60;
    /**
     * No repeats: windows of this many pairs of turns in a row that are at most one mouse count apart, with none
     * exactly equal. For a hand the pairs are equal 1 in 3 times or more (recorded: about half), so a window passes
     * with at most 0.67^10 = 2%.
     */
    public int auraRepeatWindow = 10;
    public double auraRepeatMinDeg = 1.25;
    public int auraRepeatMinCounts = 6;
    public double auraRepeatNullRate = 0.05;
    public int auraRepeatMinTrials = 5;
    public int auraRepeatMinHits = 5;
    /**
     * Crystals: of the hits with a turn of at least this many degrees in the ticks around them, the share where all
     * of it happens in one tick, out of a still view and back into a still view (each at most 5% of it). Recorded:
     * a crystal aura 34 of 51, the player's own mouse in fights 0 of 42.
     */
    public double crystalJumpMinDeg = 5;
    public double crystalJumpStillShare = 0.05;
    public double crystalJumpNullRate = 0.15;
    public int crystalJumpMinTrials = 8;
    public int crystalJumpMinHits = 7;

    // ---------------------------------------------------------------- auto fish
    /**
     * RTT-corrected bite→reel reaction below this is "superhuman". Vanilla shows the fish trail approaching
     * the bobber before the bite, so skilled players can anticipate — hence the generous null rate.
     */
    public double fishFastMs = 80;
    public double fishFastNullRate = 0.25;
    public int fishWindow = 12;
    /** Window robust SD of reaction below this = machine-constant. */
    public double fishConstSdMs = 15;
    public double fishConstNullRate = 0.08;
    /** Window robust SD of recast delay below this = machine-constant. */
    public double fishRecastSdMs = 30;
    public double fishRecastNullRate = 0.10;
    public double fishMaxReactionMs = 2000;
    public double fishMaxRecastMs = 5000;
    public int fishMinCatches = 30;
    public int fishMinHits = 6;
    /** fish.flatTurn: the view must have been still for this many client ticks before the turn ... */
    public int fishTurnStillTicks = 20;
    /** ... which ends after more than this many still ticks ... */
    public int fishTurnGapTicks = 3;
    /** ... and turned at least this many degrees sideways. */
    public double fishTurnMinDeg = 3.0;
    /** Turns count while the hook is out and this many ticks after a reel. */
    public int fishTurnAfterReelTicks = 100;
    /** Generous: share of a human's sideways mouse moves that end at the exact pitch they started from. */
    public double fishTurnNullRate = 0.12;
    public int fishTurnMinTrials = 8;
    public int fishTurnMinHits = 7;

    // ---------------------------------------------------------------- bot / auto-mine
    public double botCenterDeg = 0.5;
    public double botCenterNullRate = 0.08;
    public int botMinDigs = 60;
    public int botMinHits = 15;
    /** Yaw jitter: window length, yaw-change ticks a window needs, largest delta that counts as jitter. */
    public int botJitterWindowTicks = 100;
    public int botJitterMinYawTicks = 40;
    public double botJitterMaxDeg = 2.5;
    /** Share of consecutive yaw changes that reverse direction (random noise: 2/3, tracking a target: under 0.2). */
    public double botJitterMinFlipShare = 0.4;
    /** While mining: share of ticks with a yaw change, and share of those changes that reverse direction. */
    public double botJitterBusyShare = 0.85;
    public double botJitterBusyFlipShare = 0.3;
    public double botJitterNullRate = 0.01;
    public int botJitterMinWindows = 20;
    public int botJitterMinHits = 10;
    /** Auto-walk: moving ticks per window and the turning it must contain to be a trial. */
    public int botWalkWindowTicks = 200;
    public int botWalkMinYawTicks = 6;
    public double botWalkMinYawDeg = 20;
    public double botWalkNullRate = 0.03;
    public int botWalkMinWindows = 30;
    public int botWalkMinHits = 12;
    /** Target lock: pitch/yaw error to the block centre or a face centre when digging starts. */
    public double botLockPitchDeg = 0.1;
    public double botLockYawDeg = 1.25;
    public double botLockNullRate = 0.03;
    public int botLockMinDigs = 40;
    public int botLockMinHits = 12;
    /** Snap: smallest re-aim between two targets that is tested. */
    public double botSnapMinDeg = 15;
    public double botSnapNullRate = 0.08;
    public int botSnapMinTrials = 40;
    public int botSnapMinHits = 15;
    /** Repeated rotation: ticks with rotation a 256-tick window needs. */
    public int botRepeatMinActiveTicks = 48;
    public double botRepeatNullRate = 0.002;
    public int botRepeatMinWindows = 6;
    public int botRepeatMinHits = 4;
    /** Repeated input: ticks four cycles must span and the longest key hold in a cycle. */
    public int botInputMinTicks = 160;
    public int botInputMinRunTicks = 6;
    public double botInputNullRate = 0.003;
    public int botInputMinTrials = 10;
    public int botInputMinHits = 5;
    /**
     * The same route again (farm macros): a stretch of key presses, as long as it takes to be no coincidence, that
     * was pressed before in the same order and for the same time to a tick. How far a hand is off for a key held L
     * ticks: {@code botRouteSpread} of L, at most {@code botRouteMaxSpreadTicks} (very good: 0.09 s after minutes).
     */
    public double botRouteSpread = 0.07;
    public double botRouteMaxSpreadTicks = 1.8;
    /** Surprise (natural log) a stretch needs before it is compared. */
    public double botRouteSurprise = 14;
    public double botRouteNullRate = 0.005;
    public int botRouteMinHits = 4;
    /**
     * Timed use of one block (lever / button scripts). Only pauses of at least {@code botUseMinGapTicks} count;
     * a hit is two pauses in a row that are equal within the tolerance. The expected rate is set for a person
     * who answers a regular signal on the server as fast as a person can (reaction times vary by 40 ms or more,
     * which matches under half of the pauses); a plain clicker stays near zero and a timer near all of them.
     */
    public int botUseMinGapTicks = 400;
    public int botUseTickTolerance = 1;
    public int botUseMillisTolerance = 60;
    public double botUseTimerNullRate = 0.5;
    public int botUseTimerMinHits = 16;
    /**
     * Blocks placed to stand on. A step counts when it follows the step before within the gap (walking pace for a
     * bridge, one jump for a tower), is stood on within {@code botStepMaxLandTicks}, and the sneak key was not
     * touched in between. Bridge hit: it was the only right click since the step before. Tower hit: that, and
     * clicked at the same height of the jump as the step before.
     */
    public int botStepMaxLandTicks = 10;
    public int botBridgeMaxGapTicks = 6;
    public double botBridgeNullRate = 0.25;
    public int botBridgeMinHits = 16;
    public int botTowerMaxGapTicks = 14;
    public double botTowerNullRate = 0.5;
    public int botTowerMinHits = 24;
    /** Combined: epoch length, weak signs needed in one epoch, share of identical intervals, centred-dig angle. */
    public int botEpochTicks = 1200;
    public int botEpochMinSigns = 3;
    public double botEpochTimingShare = 0.7;
    public double botEpochCenterDeg = 1.5;
    public double botCombinedNullRate = 0.01;
    public int botCombinedMinEpochs = 15;
    public int botCombinedMinHits = 8;

    // ---------------------------------------------------------------- edge jump
    /** Composite null: a human jumps at the very last tick in at most this fraction of edge jumps. */
    public double edgeNullRate = 0.70;
    public int edgeMinGroundTicks = 3;
    public double edgeMinSpeed = 0.15;
    public int edgeMinJumps = 30;
    public int edgeMinHits = 20;
    /** A jump whose only yaw change around take-off is one step of at least this many degrees, view still around it. */
    public double edgeSnapMinDeg = 2.0;
    /** Composite null for such snap-steered jumps (a human steers over several ticks). */
    public double edgeSnapNullRate = 0.15;
    public int edgeSnapMinJumps = 20;
    public int edgeSnapMinHits = 10;
    /** Composite null: share of a human's jumps whose turning is mostly off their own sensitivity grid. */
    public double edgeGridNullRate = 0.20;
    public int edgeGridMinJumps = 15;
    public int edgeGridMinHits = 10;

    // ---------------------------------------------------------------- freecam / ESP
    public double freecamAngleDeg = 20;
    public double freecamOffAngleDeg = 60;
    public double freecamNullRate = 0.08;
    /** Suspicious interactions closer than this to the previous counted one are not counted again. */
    public long freecamThinMillis = 2000;
    public int freecamMinInteractions = 30;
    public int freecamMinHits = 10;

    public CortexConfig copy() {
        try {
            return (CortexConfig) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    public boolean enabled(Detector d) {
        if (!enabled) return false;
        return switch (d) {
            case XRAY -> xrayEnabled;
            case AUTO_CLICKER -> autoClickerEnabled;
            case AIM -> aimEnabled;
            case AUTO_FISH -> autoFishEnabled;
            case BOT -> botEnabled;
            case EDGE_JUMP -> edgeJumpEnabled;
            case FREECAM -> freecamEnabled;
            case KILL_AURA -> killAuraEnabled;
            case CRYSTAL_AURA -> crystalAuraEnabled;
        };
    }

    public double vl(Detector d) {
        return switch (d) {
            case XRAY -> vlXray;
            case AUTO_CLICKER -> vlAutoClicker;
            case AIM -> vlAim;
            case AUTO_FISH -> vlAutoFish;
            case BOT -> vlBot;
            case EDGE_JUMP -> vlEdgeJump;
            case FREECAM -> vlFreecam;
            case KILL_AURA -> vlKillAura;
            case CRYSTAL_AURA -> vlCrystalAura;
        };
    }

    public double flagP(Detector d) {
        return d == Detector.XRAY ? xrayFlagP : flagP;
    }

    /** X-ray weight of a block class (0 for non-ores). */
    public double weight(int blockClass) {
        return switch (blockClass & BlockClass.CLASS_MASK) {
            case BlockClass.COAL -> xrayWeightCoal;
            case BlockClass.COPPER -> xrayWeightCopper;
            case BlockClass.IRON -> xrayWeightIron;
            case BlockClass.GOLD -> xrayWeightGold;
            case BlockClass.REDSTONE -> xrayWeightRedstone;
            case BlockClass.LAPIS -> xrayWeightLapis;
            case BlockClass.EMERALD -> xrayWeightEmerald;
            case BlockClass.DIAMOND -> xrayWeightDiamond;
            case BlockClass.ANCIENT_DEBRIS -> xrayWeightDebris;
            case BlockClass.NETHER_GOLD -> xrayWeightNetherGold;
            case BlockClass.NETHER_QUARTZ -> xrayWeightQuartz;
            case BlockClass.CONTAINER -> xrayWeightContainer;
            case BlockClass.SPAWNER -> xrayWeightSpawner;
            default -> 0;
        };
    }

    /**
     * Sets fields from a flat map (e.g. a YAML section flattened with dots). Values may be numbers,
     * booleans or strings. Returns the keys that matched no field or had an unusable value.
     */
    public List<String> apply(Map<String, ?> values) {
        Map<String, Field> fields = new HashMap<>();
        for (Field f : CortexConfig.class.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (Modifier.isStatic(mod) || !Modifier.isPublic(mod)) continue;
            fields.put(normalize(f.getName()), f);
        }
        List<String> rejected = new ArrayList<>();
        for (Map.Entry<String, ?> e : values.entrySet()) {
            Field f = fields.get(normalize(e.getKey()));
            if (f == null || e.getValue() == null) {
                rejected.add(e.getKey());
                continue;
            }
            try {
                set(f, e.getValue());
            } catch (RuntimeException | IllegalAccessException ex) {
                rejected.add(e.getKey());
            }
        }
        return rejected;
    }

    private void set(Field f, Object v) throws IllegalAccessException {
        Class<?> t = f.getType();
        String s = v.toString().trim();
        if (t == boolean.class) {
            if (v instanceof Boolean b) f.setBoolean(this, b);
            else if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")) f.setBoolean(this, Boolean.parseBoolean(s));
            else throw new IllegalArgumentException(s);
        } else if (t == int.class) {
            double d = v instanceof Number n ? n.doubleValue() : Double.parseDouble(s);
            if (!Double.isFinite(d) || d < 0 || d > Integer.MAX_VALUE) throw new IllegalArgumentException(s);
            f.setInt(this, (int) d);
        } else if (t == long.class) {
            double d = v instanceof Number n ? n.doubleValue() : Double.parseDouble(s);
            if (!Double.isFinite(d) || d < 0 || d > Long.MAX_VALUE) throw new IllegalArgumentException(s);
            f.setLong(this, v instanceof Number n && !(v instanceof Double || v instanceof Float) ? n.longValue() : (long) d);
        } else if (t == double.class) {
            double d = v instanceof Number n ? n.doubleValue() : Double.parseDouble(s);
            // every tunable is a non-negative amount; rates, shares and p-values are also at most 1
            if (!Double.isFinite(d) || d < 0 || (isFraction(f.getName()) && d > 1)) throw new IllegalArgumentException(s);
            f.setDouble(this, d);
        } else {
            throw new IllegalArgumentException("unsupported type " + t);
        }
    }

    private static boolean isFraction(String name) {
        return name.endsWith("NullRate") || name.endsWith("Share") || name.equals("flagP") || name.endsWith("FlagP");
    }

    private static String normalize(String key) {
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c != '.' && c != '-' && c != '_') sb.append(c);
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
