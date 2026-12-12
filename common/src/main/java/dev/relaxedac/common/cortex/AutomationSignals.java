package dev.relaxedac.common.cortex;

/**
 * Signatures of pathing / macro clients (Baritone and anything that plays for the player). Every signal is a
 * Bernoulli sub-test of the {@link Detector#BOT} detector: a trial is only counted in a situation where a
 * human had the chance to behave differently, and a hit is something a hand on a mouse does not produce.
 *
 * <ul>
 *   <li>{@link #JITTER} — the camera yaw twitches back and forth nearly every tick while the pitch never moves
 *       (Baritone's per-tick random yaw offset; a mouse cannot move sideways that often without a single
 *       vertical count, and a controller stick does not alternate direction tick by tick). While mining, where
 *       people hold the camera still, the same twitching counts even though the pitch follows the targets.</li>
 *   <li>{@link #AUTOWALK} — walking and turning for ten seconds without one pitch change (mouse players only:
 *       needs a coherent sensitivity grid, so controllers are never tested).</li>
 *   <li>{@link #LOCK} — digging starts with the crosshair exactly on the block centre or a face centre.</li>
 *   <li>{@link #SNAP} — the whole re-aim between two different targets happens in a single tick.</li>
 *   <li>{@link #ROT_REPEAT} — the rotation deltas repeat as an exact periodic sequence (macros, replays).</li>
 *   <li>{@link #INPUT_REPEAT} — the movement keys repeat with tick-identical hold times (farm macros).</li>
 *   <li>{@link #ROUTE} — a long stretch of key presses comes back later with the same hold times: the same farm
 *       walked twice in exactly the same way. A person walks the same rows too, but never releases every key on
 *       the same tick.</li>
 *   <li>{@link #USE_TIMER} — the same block (a lever, a button) is used again and again with the same pause
 *       in between, to the tick: a timer. Pauses under 20 seconds are somebody clicking and never count, and
 *       neither does a press that repeats at the held-button rate. A person does not hit the same pause to
 *       the tick; one who answers a regular signal on the server does so some of the time, which is why the
 *       test expects half of the pauses to match before it counts anything as unusual.</li>
 *   <li>{@link #USE_IDLE} — not a test, a number for staff: how often such a press came without the camera or
 *       a movement key being touched since the last one. A script with a randomised timer looks exactly like
 *       a person who clicks by hand and never touches the mouse, so this alone never flags.</li>
 *   <li>{@link #COMBINED} — several individually weak signs in the same minute: identical break or placement
 *       intervals, a busy yaw with a frozen pitch, mostly centred digs, mostly one-tick re-aims.</li>
 * </ul>
 */
final class AutomationSignals {
    static final String JITTER = "bot.yawJitter", AUTOWALK = "bot.autoWalk", LOCK = "bot.targetLock",
            SNAP = "bot.snap", ROT_REPEAT = "bot.rotationRepeat", INPUT_REPEAT = "bot.inputRepeat", ROUTE = "bot.sameRoute",
            COMBINED = "bot.combined", USE_TIMER = "bot.useTimer", USE_IDLE = "bot.useIdle";

    private static final int HISTORY = 64, REPEAT = 256, RUNS = 64;

    private final PlayerCortex owner;
    private final RotationTracker rt;

    // ---- yaw jitter window
    private int jTicks, jYaw, jSmallYaw, jPitch, jPairs, jFlips, jNear26, jClamped, jDig, jTarget;
    private double jLastYawDelta;
    // ---- auto-walk window
    private int wTicks, wYaw, wPitch;
    private double wAbsYaw;
    // ---- rotation history (snaps)
    private final float[] hYaw = new float[HISTORY], hPitch = new float[HISTORY];
    private final boolean[] hBad = new boolean[HISTORY];
    private long hTick = -1;
    private long lastEventTick = Long.MIN_VALUE;
    private long lastDigKey = Long.MIN_VALUE, lastPlaceKey = Long.MIN_VALUE;
    private float lockYaw = Float.NaN, lockPitch = Float.NaN;
    // ---- rotation repeat
    private final float[] rYaw = new float[REPEAT], rPitch = new float[REPEAT];
    private int rN;
    // ---- input repeat
    private final int[] runKeys = new int[RUNS], runLen = new int[RUNS];
    private static final int ROUTE_RUNS = 2048;
    private final int[] routeKeys = new int[ROUTE_RUNS], routeLen = new int[ROUTE_RUNS];
    private int routeN, routeFrom, routeCur = -1, routeCurLen;
    private double routeSurprise;
    private int runN, runsSinceCheck, curKeys = -1, curLen;
    // ---- epoch (combined)
    private int eTicks, eMoving, eYaw, ePitch, eDigs, eCentered, eSnapTrials, eSnapHits, eLockTrials, eLockHits;
    private final int[] eBreakGaps = new int[64], ePlaceGaps = new int[64];
    private int eBreakN, ePlaceN;
    private long lastBreakTick = Long.MIN_VALUE, lastPlaceTick = Long.MIN_VALUE;

    // ---- blocks placed to stand on (bridging, towering)
    static final String BRIDGE = "bot.bridge", TOWER = "bot.tower";
    private static final int STEP_SLOTS = 4;
    private final long[] sCell = new long[STEP_SLOTS], sTick = {Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE};
    private final int[] sClicks = new int[STEP_SLOTS];
    private final float[] sPhase = new float[STEP_SLOTS];
    /** Whether a step's click came exactly one held-button repeat after the previous block-face click. */
    private final boolean[] sHeld = new boolean[STEP_SLOTS];
    private long lastCellTick = Long.MIN_VALUE;
    private int sNext, useClicks, stepClicks;
    private long stepTick = Long.MIN_VALUE, sneakTick = Long.MIN_VALUE;
    private float stepPhase = Float.NaN;

    // ---- timed use of one block
    private static final int USE_SLOTS = 8;
    private final long[] uKey = new long[USE_SLOTS], uTick = new long[USE_SLOTS], uMillis = new long[USE_SLOTS],
            uGapTicks = new long[USE_SLOTS], uGapMillis = new long[USE_SLOTS], uActivity = new long[USE_SLOTS];
    /** A long pause waiting to be counted: 0 none, 1 differed from the pause before, 2 the same. */
    private final byte[] uPending = new byte[USE_SLOTS];
    /** A held use button repeats every 4 ticks (Minecraft.rightClickDelay). */
    private static final int HELD_USE_TICKS = 4;
    private int uN;
    /** Ticks on which the player turned the camera or held a movement key. */
    private long activity;

    AutomationSignals(PlayerCortex owner, RotationTracker rt) {
        this.owner = owner;
        this.rt = rt;
    }

    private CortexConfig cfg() {
        return owner.cfg();
    }

    private PlayerProfile profile() {
        return owner.profile();
    }

    // ================================================================== per tick

    /** After {@link RotationTracker#update} of this tick. Returns true if a trial was added. */
    boolean onTick(long tick, int flags, boolean hasTarget) {
        boolean vehicle = (flags & PlayerCortex.VEHICLE) != 0;
        boolean eligible = rt.has && !rt.forced && rt.consecutive && !vehicle;
        double dYaw = rt.yawDelta(), dPitch = rt.dPitch;
        boolean moving = (flags & PlayerCortex.MOVING) != 0;
        boolean added = false;
        if (rt.has && !rt.forced && (dYaw != 0 || dPitch != 0)) activity++;

        int slot = (int) Math.floorMod(tick, (long) HISTORY);
        if (hTick >= 0 && tick - hTick > 1) {
            // ticks without a rotation update are unknown: never part of a snap window
            for (long t = Math.max(hTick + 1, tick - HISTORY + 1); t < tick; t++) hBad[(int) Math.floorMod(t, (long) HISTORY)] = true;
        }
        hYaw[slot] = (float) dYaw;
        hPitch[slot] = (float) dPitch;
        hBad[slot] = !eligible;
        hTick = tick;

        if (!eligible) {
            jTicks = jYaw = jSmallYaw = jPitch = jPairs = jFlips = jNear26 = jClamped = jDig = jTarget = 0;
            jLastYawDelta = 0;
            rN = 0;
        } else {
            added |= jitterTick(dYaw, dPitch, (flags & PlayerCortex.DIGGING) != 0, hasTarget);
            added |= walkTick(dYaw, dPitch, moving);
            added |= repeatTick(dYaw, dPitch);
            eTicks++;
            if (moving) eMoving++;
            if (dYaw != 0) eYaw++;
            if (dPitch != 0) ePitch++;
        }
        if (eTicks >= cfg().botEpochTicks) added |= closeEpoch();
        return added;
    }

    private boolean jitterTick(double dYaw, double dPitch, boolean digging, boolean hasTarget) {
        CortexConfig cfg = cfg();
        jTicks++;
        if (digging) jDig++;
        if (hasTarget) jTarget++;
        if (dPitch != 0) jPitch++;
        if (Math.abs(rt.lastPitch) >= 89.9f) jClamped++;
        if (Math.abs(rt.lastPitch - 26.0f) <= 0.35f) jNear26++;
        if (dYaw != 0) {
            jYaw++;
            if (Math.abs(dYaw) <= cfg.botJitterMaxDeg) jSmallYaw++;
            if (jLastYawDelta != 0) {
                jPairs++;
                if ((dYaw > 0) != (jLastYawDelta > 0)) jFlips++;
            }
        }
        jLastYawDelta = dYaw;
        if (jTicks < cfg.botJitterWindowTicks) return false;
        boolean trial = jSmallYaw >= cfg.botJitterMinYawTicks && jClamped == 0;
        if (trial) {
            boolean frozen = jPitch <= 2 && jPairs >= cfg.botJitterMinYawTicks / 2 && jFlips >= cfg.botJitterMinFlipShare * jPairs;
            // mining, no entity anywhere near the crosshair: the yaw changes in nearly every tick and keeps reversing
            boolean mining = jTarget == 0 && jDig >= jTicks / 5 && jYaw >= cfg.botJitterBusyShare * jTicks
                    && jFlips >= cfg.botJitterBusyFlipShare * jPairs && jPitch <= 0.45 * jYaw;
            profile().bern(JITTER).add(frozen || mining);
            if (frozen) owner.observePlayer("bot.traversePitch", jNear26 >= jTicks * 0.8 ? 1 : 0);
        }
        jTicks = jYaw = jSmallYaw = jPitch = jPairs = jFlips = jNear26 = jClamped = jDig = jTarget = 0;
        return trial;
    }

    private boolean walkTick(double dYaw, double dPitch, boolean moving) {
        if (!moving || Math.abs(rt.lastPitch) >= 89.9f) return false;
        CortexConfig cfg = cfg();
        wTicks++;
        if (dYaw != 0) {
            wYaw++;
            wAbsYaw += Math.abs(dYaw);
        }
        if (dPitch != 0) wPitch++;
        if (wTicks < cfg.botWalkWindowTicks) return false;
        // mouse players only: a controller stick moved sideways leaves the pitch untouched by design
        boolean trial = rt.coherent && wYaw >= cfg.botWalkMinYawTicks && wAbsYaw >= cfg.botWalkMinYawDeg;
        if (trial) profile().bern(AUTOWALK).add(wPitch == 0);
        wTicks = wYaw = wPitch = 0;
        wAbsYaw = 0;
        return trial;
    }

    // ================================================================== repeated rotation

    private boolean repeatTick(double dYaw, double dPitch) {
        rYaw[rN] = (float) dYaw;
        rPitch[rN] = (float) dPitch;
        if (++rN < REPEAT) return false;
        rN = 0;
        int active = 0;
        for (int i = 0; i < REPEAT; i++) if (rYaw[i] != 0 || rPitch[i] != 0) active++;
        if (active < cfg().botRepeatMinActiveTicks) return false;
        profile().bern(ROT_REPEAT).add(periodic(rYaw, rPitch, REPEAT));
        return true;
    }

    /**
     * True if the delta sequence is an exact repetition of a period of 2..64 ticks in which the camera goes back
     * and forth (a constant pan or spin is not counted: held sticks and keyboard-look mods do that).
     */
    static boolean periodic(float[] yaw, float[] pitch, int n) {
        final float tol = 2.0e-3f;
        for (int p = 2; p <= 64; p++) {
            int mismatches = 0;
            for (int i = p; i < n && mismatches <= 4; i++) {
                if (Math.abs(yaw[i] - yaw[i - p]) > tol || Math.abs(pitch[i] - pitch[i - p]) > tol) mismatches++;
            }
            if (mismatches > 4) continue;
            boolean yawPos = false, yawNeg = false, pitchPos = false, pitchNeg = false;
            for (int i = n - p; i < n; i++) {
                if (yaw[i] > tol) yawPos = true;
                else if (yaw[i] < -tol) yawNeg = true;
                if (pitch[i] > tol) pitchPos = true;
                else if (pitch[i] < -tol) pitchNeg = true;
            }
            if ((yawPos && yawNeg) || (pitchPos && pitchNeg)) return true;
        }
        return false;
    }

    // ================================================================== repeated input

    /** Movement keys held this tick (bit set; any stable encoding). Returns true if a trial was added. */
    boolean onInput(int keys) {
        if (keys != 0) activity++;
        boolean added = routeTick(keys & 31); // sprint and sneak toggles are partly the game's own doing
        if (keys == curKeys) {
            curLen++;
            return added;
        }
        if (curKeys >= 0) {
            if (runN == RUNS) {
                System.arraycopy(runKeys, 1, runKeys, 0, RUNS - 1);
                System.arraycopy(runLen, 1, runLen, 0, RUNS - 1);
                runN--;
            }
            runKeys[runN] = curKeys;
            runLen[runN] = curLen;
            runN++;
            if (++runsSinceCheck >= 8 && runN >= 16) {
                runsSinceCheck = 0;
                profile().bern(INPUT_REPEAT).add(inputPeriodic());
                added = true;
            }
        }
        curKeys = keys;
        curLen = 1;
        return added;
    }

    private boolean routeTick(int keys) {
        if (keys == routeCur) {
            routeCurLen++;
            return false;
        }
        int held = routeCur, length = routeCurLen;
        routeCur = keys;
        routeCurLen = 1;
        if (held < 0) return false;
        CortexConfig cfg = cfg();
        if (routeN == ROUTE_RUNS) { // forget the older half
            int half = ROUTE_RUNS / 2;
            System.arraycopy(routeKeys, half, routeKeys, 0, half);
            System.arraycopy(routeLen, half, routeLen, 0, half);
            routeN = half;
            routeFrom = Math.max(0, routeFrom - half);
        }
        routeKeys[routeN] = held;
        routeLen[routeN] = length;
        routeN++;
        // chance that a hand holds a key this long again within a tick: 3 ticks of a bell curve sqrt(2) times as wide
        double spread = Math.min(cfg.botRouteMaxSpreadTicks, cfg.botRouteSpread * length);
        double again = 3.0 / (Math.sqrt(2 * Math.PI) * Math.sqrt(2) * spread);
        if (again < 1) routeSurprise -= Math.log(again);
        if (routeSurprise < cfg.botRouteSurprise) return false;
        // only a route that was walked before says anything: exactly as before, or about as before like a person
        boolean exact = walkedBefore(routeFrom, routeN - routeFrom, true);
        boolean sameRoute = exact || walkedBefore(routeFrom, routeN - routeFrom, false);
        routeFrom = routeN;
        routeSurprise = 0;
        if (sameRoute) profile().bern(ROUTE).add(exact);
        return sameRoute;
    }

    private boolean walkedBefore(int from, int n, boolean exact) {
        for (int at = from - n; at >= 0; at--) {
            int k = 0;
            while (k < n && routeKeys[at + k] == routeKeys[from + k]
                    && Math.abs(routeLen[at + k] - routeLen[from + k]) <= (exact ? 1 : 4 + routeLen[from + k] / 5)) k++;
            if (k == n) return true;
        }
        return false;
    }

    /** The newest runs are four exact repetitions of a 2..12-run cycle that lasts long enough to be deliberate. */
    private boolean inputPeriodic() {
        CortexConfig cfg = cfg();
        for (int p = 2; p <= 12 && 4 * p <= runN; p++) {
            boolean same = true;
            int ticks = 0, longest = 0;
            for (int i = runN - 3 * p; i < runN && same; i++) {
                same = runKeys[i] == runKeys[i - p] && runLen[i] == runLen[i - p];
            }
            if (!same) continue;
            for (int i = runN - 4 * p; i < runN; i++) {
                ticks += runLen[i];
                longest = Math.max(longest, runLen[i]);
            }
            if (ticks >= cfg.botInputMinTicks && longest >= cfg.botInputMinRunTicks) return true;
        }
        return false;
    }

    // ================================================================== interactions

    /**
     * Digging started. {@code canonYawError}/{@code canonPitchError}: rotation error to the nearest canonical aim
     * point (block centre or a face centre), NaN if unknown; {@code centerError}: angle to the block centre.
     */
    boolean onDigStart(long tick, int x, int y, int z, float canonYawError, float canonPitchError, float centerError) {
        CortexConfig cfg = cfg();
        boolean added = false;
        long key = key(x, y, z);
        if (!Float.isNaN(centerError)) {
            eDigs++;
            if (centerError <= cfg.botEpochCenterDeg) eCentered++;
        }
        boolean newRotation = rt.lastYaw != lockYaw || rt.lastPitch != lockPitch;
        if (!Float.isNaN(canonPitchError) && !Float.isNaN(canonYawError) && newRotation && Math.abs(rt.lastPitch) < 85f) {
            double tol = Math.max(cfg.botLockPitchDeg, rt.coherent ? rt.step * 0.55 : 0);
            boolean hit = Math.abs(canonPitchError) <= tol && Math.abs(canonYawError) <= cfg.botLockYawDeg;
            profile().bern(LOCK).add(hit);
            eLockTrials++;
            if (hit) eLockHits++;
            lockYaw = rt.lastYaw;
            lockPitch = rt.lastPitch;
            added = true;
        }
        if (key != lastDigKey) added |= snapTrial(tick);
        lastDigKey = key;
        lastEventTick = tick;
        return added;
    }

    boolean onDigFinish(long tick) {
        if (lastBreakTick != Long.MIN_VALUE) {
            long gap = tick - lastBreakTick;
            if (gap > 0 && gap <= 200 && eBreakN < eBreakGaps.length) eBreakGaps[eBreakN++] = (int) gap;
        }
        lastBreakTick = tick;
        lastEventTick = tick;
        return false;
    }

    /**
     * The player used (right-clicked) the block at x, y, z. Returns true if a trial was added.
     *
     * <p>A trial is decided when a long pause ends, but only counted at the next use of that block: if that one
     * follows at the held-button rate, the button was being held down (a weight on the mouse in front of a
     * block that comes and goes), and the pause was the world's timing, not the player's.
     *
     * @param wallMillis server wall clock, for timers that run on real time instead of game ticks
     */
    boolean onBlockUse(long tick, long wallMillis, int x, int y, int z) {
        CortexConfig cfg = cfg();
        long key = key(x, y, z);
        int i = -1;
        for (int k = 0; k < uN; k++) if (uKey[k] == key) { i = k; break; }
        if (i < 0) {
            if (uN < USE_SLOTS) i = uN++;
            else {
                i = 0;
                for (int k = 1; k < USE_SLOTS; k++) if (uTick[k] < uTick[i]) i = k;
            }
            uKey[i] = key;
            uTick[i] = tick;
            uMillis[i] = wallMillis;
            uGapTicks[i] = uGapMillis[i] = 0;
            uActivity[i] = activity;
            uPending[i] = 0;
            return false;
        }
        boolean added = false;
        long gapTicks = tick - uTick[i], gapMillis = wallMillis - uMillis[i];
        if (uPending[i] != 0) {
            if (gapTicks != HELD_USE_TICKS) {
                profile().bern(USE_TIMER).add(uPending[i] == 2);
                added = true;
            }
            uPending[i] = 0;
        }
        if (gapTicks >= cfg.botUseMinGapTicks) {
            profile().bern(USE_IDLE).add(activity == uActivity[i]);
            if (uGapTicks[i] > 0) {
                boolean same = Math.abs(gapTicks - uGapTicks[i]) <= cfg.botUseTickTolerance
                        || Math.abs(gapMillis - uGapMillis[i]) <= cfg.botUseMillisTolerance;
                uPending[i] = (byte) (same ? 2 : 1);
            }
            uGapTicks[i] = gapTicks;
            uGapMillis[i] = gapMillis;
        }
        uTick[i] = tick;
        uMillis[i] = wallMillis;
        uActivity[i] = activity;
        return added;
    }

    /** A right click was sent (on a block or in the air), whether or not it did anything. */
    void onUseClick() {
        useClicks++;
    }

    /**
     * A click against a block face: the cell behind that face, which a held block would fill.
     * {@code towerPhase}: how far the feet were above the bottom of that cell while it was straight below the
     * player in the air (pillaring up), else NaN.
     */
    void onPlacedCell(long tick, int x, int y, int z, float towerPhase) {
        int i = sNext++ & (STEP_SLOTS - 1);
        sCell[i] = key(x, y, z);
        sTick[i] = tick;
        sClicks[i] = useClicks;
        sPhase[i] = towerPhase;
        sHeld[i] = lastCellTick != Long.MIN_VALUE && tick - lastCellTick == HELD_USE_TICKS;
        lastCellTick = tick;
    }

    /**
     * Once a tick: the block the player stands on, and the sneak key. A block that was clicked into place and
     * stood on right after is a step of a bridge or tower. Somebody who builds one at walking speed without
     * sneaking has about a tick and a half per block to click: people do that by clicking many times a second,
     * and most of those clicks place nothing. A step whose block was the only click since the step before, time
     * after time, is a click that was computed. Going straight up, one click per jump is something people do,
     * but not on the very same tick of every jump.
     */
    boolean onStanding(long tick, boolean standing, int x, int y, int z, boolean sneaking) {
        if (sneaking) sneakTick = tick;
        if (!standing) return false;
        CortexConfig cfg = cfg();
        long k = key(x, y, z);
        for (int i = 0; i < STEP_SLOTS; i++) {
            if (sTick[i] == Long.MIN_VALUE || sCell[i] != k) continue;
            long placed = sTick[i];
            int clicks = sClicks[i];
            float phase = sPhase[i];
            boolean held = sHeld[i];
            sTick[i] = Long.MIN_VALUE;
            if (tick - placed > cfg.botStepMaxLandTicks) continue;
            boolean tower = !Float.isNaN(phase);
            int maxGap = tower ? cfg.botTowerMaxGapTicks : cfg.botBridgeMaxGapTicks;
            boolean added = false;
            // a held use button repeats every 4 ticks by itself: one click per step is then no evidence
            if (!held && stepTick != Long.MIN_VALUE && placed > stepTick && placed - stepTick <= maxGap
                    && sneakTick < stepTick) {
                boolean single = clicks - stepClicks == 1;
                if (!tower) {
                    profile().bern(BRIDGE).add(single);
                    added = true;
                } else if (!Float.isNaN(stepPhase)) {
                    profile().bern(TOWER).add(single && Math.abs(phase - stepPhase) < 1.0E-3F);
                    added = true;
                }
            }
            stepTick = placed;
            stepClicks = clicks;
            stepPhase = phase;
            return added;
        }
        return false;
    }

    boolean onPlace(long tick, int x, int y, int z, int face) {
        if (lastPlaceTick != Long.MIN_VALUE) {
            long gap = tick - lastPlaceTick;
            if (gap > 0 && gap <= 100 && ePlaceN < ePlaceGaps.length) ePlaceGaps[ePlaceN++] = (int) gap;
        }
        lastPlaceTick = tick;
        long key = key(x, y, z) * 6 + face;
        boolean added = key != lastPlaceKey && snapTrial(tick);
        lastPlaceKey = key;
        lastEventTick = tick;
        return added;
    }

    /**
     * The re-aim since the previous interaction (at most 20 ticks ago). A trial needs a real change of aim; a hit
     * is a change that took exactly one tick, with nothing but sub-jitter yaw noise around it.
     */
    private boolean snapTrial(long tick) {
        CortexConfig cfg = cfg();
        if (lastEventTick == Long.MIN_VALUE || hTick < 0) return false;
        long from = Math.max(lastEventTick, tick - 20);
        // rotation of the current tick has not arrived yet: the window ends at the last known tick
        long to = Math.min(hTick, tick);
        if (to - from < 1 || to - from > 20) return false;
        double sumYaw = 0, sumPitch = 0;
        int moves = 0;
        for (long t = from + 1; t <= to; t++) {
            int i = (int) Math.floorMod(t, (long) HISTORY);
            if (hBad[i]) return false;
            sumYaw += hYaw[i];
            sumPitch += hPitch[i];
            if (hPitch[i] != 0 || Math.abs(hYaw[i]) > cfg.botJitterMaxDeg) moves++;
        }
        if (Math.hypot(RotationTracker.wrap(sumYaw), sumPitch) < cfg.botSnapMinDeg) return false;
        boolean hit = moves <= 1;
        profile().bern(SNAP).add(hit);
        eSnapTrials++;
        if (hit) eSnapHits++;
        return true;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    // ================================================================== combined

    private boolean closeEpoch() {
        CortexConfig cfg = cfg();
        double breakMode = modeShare(eBreakGaps, eBreakN), placeMode = modeShare(ePlaceGaps, ePlaceN);
        if (eBreakN >= 10) owner.observePlayer("bot.breakTiming", breakMode);
        if (ePlaceN >= 10) owner.observePlayer("bot.placeTiming", placeMode);
        boolean active = eBreakN + ePlaceN + eDigs >= 10 || eMoving >= eTicks / 2;
        if (active) {
            int signs = 0;
            if (eBreakN >= 10 && breakMode >= cfg.botEpochTimingShare) signs++;
            if (ePlaceN >= 10 && placeMode >= cfg.botEpochTimingShare) signs++;
            if (eYaw >= 100 && (ePitch <= eYaw / 10 || (eYaw >= eTicks / 2 && ePitch <= 0.45 * eYaw))) signs++;
            if (eDigs >= 8 && eCentered * 2 >= eDigs) signs++;
            if (eSnapTrials >= 6 && eSnapHits * 2 >= eSnapTrials) signs++;
            if (eLockTrials >= 8 && eLockHits * 10 >= eLockTrials) signs++;
            profile().bern(COMBINED).add(signs >= cfg.botEpochMinSigns);
        }
        eTicks = eMoving = eYaw = ePitch = eDigs = eCentered = eSnapTrials = eSnapHits = eLockTrials = eLockHits = 0;
        eBreakN = ePlaceN = 0;
        return active;
    }

    /** Share of the most common value. */
    private static double modeShare(int[] v, int n) {
        if (n == 0) return 0;
        int best = 0;
        for (int i = 0; i < n; i++) {
            int c = 0;
            for (int k = 0; k < n; k++) if (v[k] == v[i]) c++;
            best = Math.max(best, c);
        }
        return (double) best / n;
    }
}
