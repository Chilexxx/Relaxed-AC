package dev.relaxedac.common.cortex;

/**
 * Kill aura that keeps every single hit legal (ray on the box, normal reach, normal click rate). Four trigger
 * sub-tests, combined by averaging their e-values ({@link Analyzer#averageE}):
 * <ul>
 *   <li>{@code aura.impulse} — the turn onto a newly chosen target starts at full speed. Per acquisition (an attack
 *       on another target than the last one, or the first after {@link CortexConfig#auraReacquireTicks}), a hit when
 *       within {@link CortexConfig#auraImpulseWindowTicks} before the attack one tick turns &ge;
 *       {@link CortexConfig#auraImpulseMinDeg}°, the tick before it at most {@link CortexConfig#auraImpulseOnsetShare}
 *       of that, and the tick after it no faster. A wrist or arm has to accelerate: a human flick of that size
 *       spreads its speed over a rise and a fall, so its fastest tick follows a tick of a sizeable share of it.
 *       A rotation that is computed and set, smoothed or not, jumps to its top speed at once.</li>
 *   <li>{@code aura.cooldown} — attacks on exactly the first tick the attack is fully charged again (counted from
 *       the last attack or swing, the client's own reset), out of those within -2..+3 ticks of it.</li>
 *   <li>{@code aura.moveFix} — silent rotations with a movement fix: within a few ticks the yaw turns a lot while
 *       keys are held, and the keys change so that the direction they push in the world stays the same.</li>
 *   <li>{@code aura.noRepeat} — in a fight, two turns in a row on one axis that are within one mouse count of each
 *       other: a hand makes them exactly equal about as often as one count apart on either side (a third of them or
 *       more; the recorded player half). Auras that are written to never send the same step twice have none. A hit
 *       is {@link CortexConfig#auraRepeatWindow} such pairs in a row without one equal pair.</li>
 * </ul>
 * {@code aura.stall} (an exact zero rotation between two fast ticks of one turn, as rotation code that skips ticks
 * produces) is only reported: a client below 20 fps has ticks without a frame and produces it too.
 */
final class AuraAnalyzer extends Analyzer {
    static final String IMPULSE = "aura.impulse", COOLDOWN = "aura.cooldown", MOVE_FIX = "aura.moveFix",
            STALL = "aura.stall", NO_REPEAT = "aura.noRepeat";
    static final String JUMP = "crystal.jump";
    /** Counts for end crystals are kept apart ("crystal." instead of "aura."). */
    private final String kImpulse, kCooldown, kMoveFix, kStall, kNoRepeat;
    private final boolean crystals;
    private static final int RING = 64;

    private final RotationTracker rt;
    private final long[] rTick = new long[RING];
    private final double[] rMag = new double[RING], rYaw = new double[RING];
    private final boolean[] rUsable = new boolean[RING];
    private final int[] rKeys = new int[RING];
    private int head;

    private final long[] pending = new long[8];
    private int pendingN;

    /** Latest attack-strength reset (attack or swing) and the one before it (the swing of an attack may come first). */
    private long lastAttackTick = Long.MIN_VALUE, lastResetTick = Long.MIN_VALUE, prevResetTick = Long.MIN_VALUE;
    private int lastAttackTarget = -1;
    private long moveFixNext = Long.MIN_VALUE;
    private String note = "";
    /** aura.noRepeat: the last tick's turn in mouse counts (yaw, pitch; 0: not usable) and the open window. */
    private final long[] lastCounts = new long[2];
    private int repeatPairs, repeatEqual;

    AuraAnalyzer(PlayerCortex owner, RotationTracker rt, boolean crystals) {
        super(owner);
        this.crystals = crystals;
        String prefix = crystals ? "crystal." : "aura.";
        kImpulse = prefix + "impulse";
        kCooldown = prefix + "cooldown";
        kMoveFix = prefix + "moveFix";
        kStall = prefix + "stall";
        kNoRepeat = prefix + "noRepeat";
        this.rt = rt;
        java.util.Arrays.fill(rTick, Long.MIN_VALUE);
    }

    @Override
    Detector detector() {
        return crystals ? Detector.CRYSTAL_AURA : Detector.KILL_AURA;
    }

    void onTick(long tick, int flags, int keys) {
        boolean usable = rt.consecutive && !rt.forced && (flags & PlayerCortex.VEHICLE) == 0;
        int i = head;
        rTick[i] = tick;
        rMag[i] = rt.magnitude();
        rYaw[i] = rt.yawDelta();
        rUsable[i] = usable;
        rKeys[i] = keys;
        head = (head + 1) % RING;

        stall(tick);
        moveFix(tick);
        noRepeat(tick, usable);
        // an acquisition is judged once the tick after the attack is known (the impulse may be on the attack tick)
        int keep = 0;
        for (int k = 0; k < pendingN; k++) {
            long a = pending[k];
            if (tick < a + (crystals ? 2 : 1)) {
                pending[keep++] = a;
                continue;
            }
            judgeImpulse(a);
            if (crystals) judgeJump(a);
        }
        pendingN = keep;
    }

    /** The last attack was on the other kind of target: what the view does now is not evidence about this one. */
    void disengage() {
        lastAttackTick = Long.MIN_VALUE;
    }

    /** A hit on a crystal: did the view stand still, jump onto it in a single tick, and stand still again? */
    private void judgeJump(long attack) {
        CortexConfig cfg = cfg();
        long peak = -1;
        double most = 0;
        for (long k = attack - 2; k <= attack + 1; k++) {
            double m = mag(k);
            if (Double.isNaN(m)) return;
            if (m > most) {
                most = m;
                peak = k;
            }
        }
        if (most < cfg.crystalJumpMinDeg) return;
        double before = mag(peak - 1), after = mag(peak + 1);
        if (Double.isNaN(before) || Double.isNaN(after)) return;
        double still = cfg.crystalJumpStillShare * most;
        profile().bern(JUMP).add(before <= still && after <= still);
        owner.check(this);
    }

    void onSwing(long tick) {
        reset(tick);
    }

    private void reset(long tick) {
        if (tick > lastResetTick) {
            prevResetTick = lastResetTick;
            lastResetTick = tick;
        }
    }

    void onAttack(long tick, int targetId, int chargeTicks) {
        CortexConfig cfg = cfg();
        long ref = lastResetTick < tick ? lastResetTick : prevResetTick;
        if (!crystals && chargeTicks >= 3 && ref != Long.MIN_VALUE) {
            long g = tick - ref;
            if (g >= chargeTicks - 2 && g <= chargeTicks + 3) {
                profile().bern(kCooldown).add(g == chargeTicks);
                owner.check(this);
            }
        }
        reset(tick);
        if (targetId < 0) return;
        boolean acquisition = targetId != lastAttackTarget || lastAttackTick == Long.MIN_VALUE
                || tick - lastAttackTick > cfg.auraReacquireTicks;
        if (acquisition && pendingN < pending.length && (pendingN == 0 || pending[pendingN - 1] != tick)) {
            pending[pendingN++] = tick;
        }
        lastAttackTick = tick;
        lastAttackTarget = targetId;
    }

    private int find(long tick) {
        for (int back = 1; back <= RING; back++) {
            int idx = Math.floorMod(head - back, RING);
            if (rTick[idx] == tick) return idx;
            if (rTick[idx] < tick) return -1;
        }
        return -1;
    }

    /** Rotation magnitude of a tick usable as evidence, or NaN. */
    private double mag(long tick) {
        int i = find(tick);
        return i >= 0 && rUsable[i] ? rMag[i] : Double.NaN;
    }

    private void judgeImpulse(long attack) {
        CortexConfig cfg = cfg();
        int window = Math.max(2, cfg.auraImpulseWindowTicks);
        int judged = 0;
        boolean hit = false;
        double best = 0;
        for (long k = attack - window; k <= attack; k++) {
            double before = mag(k - 1), at = mag(k), after = mag(k + 1);
            if (Double.isNaN(before) || Double.isNaN(at) || Double.isNaN(after)) continue;
            judged++;
            if (at >= cfg.auraImpulseMinDeg && before <= cfg.auraImpulseOnsetShare * at && after <= at) {
                hit = true;
                best = Math.max(best, at);
            }
        }
        if (judged * 2 < window) return; // too few clean ticks to say anything about this turn
        profile().bern(kImpulse).add(hit);
        if (hit) note = "last impulse " + CortexStats.f1(best) + "°/tick from rest";
        owner.check(this);
    }

    private void stall(long tick) {
        double a = mag(tick - 2), b = mag(tick - 1), c = mag(tick);
        if (Double.isNaN(a) || Double.isNaN(b) || Double.isNaN(c) || a < 5 || c < 5) return;
        profile().bern(kStall).add(b == 0);
    }

    private void noRepeat(long tick, boolean usable) {
        CortexConfig cfg = cfg();
        boolean fight = lastAttackTick != Long.MIN_VALUE && tick - lastAttackTick <= cfg.auraMoveFixCombatTicks;
        for (int axis = 0; axis < 2; axis++) {
            double d = axis == 0 ? rt.yawDelta() : rt.dPitch;
            long now = 0;
            if (usable && fight && rt.coherent && Math.abs(d) >= cfg.auraRepeatMinDeg) {
                long n = Math.round(d / rt.step);
                if (Math.abs(n) >= cfg.auraRepeatMinCounts && Math.abs(d / rt.step - n) < 0.25) now = n;
            }
            long before = lastCounts[axis];
            lastCounts[axis] = now;
            if (now == 0 || before == 0 || Math.abs(now - before) > 1) continue;
            repeatPairs++;
            if (now == before) repeatEqual++;
            if (repeatPairs < Math.max(4, cfg.auraRepeatWindow)) continue;
            profile().bern(kNoRepeat).add(repeatEqual == 0);
            repeatPairs = repeatEqual = 0;
            owner.check(this);
        }
    }

    private void moveFix(long tick) {
        CortexConfig cfg = cfg();
        int n = Math.max(1, cfg.auraMoveFixTicks);
        if (tick < moveFixNext) return;
        // only in a fight: a schematic builder or pathfinder with its own move fix is not a kill aura
        if (lastAttackTick == Long.MIN_VALUE || tick - lastAttackTick > cfg.auraMoveFixCombatTicks) return;
        int start = find(tick - n);
        if (start < 0 || !rUsable[start]) return;
        double turned = 0;
        for (long k = tick - n + 1; k <= tick; k++) {
            int i = find(k);
            if (i < 0 || !rUsable[i]) return;
            turned += rYaw[i];
        }
        if (Math.abs(turned) < cfg.auraMoveFixMinTurn) return;
        double from = keyAngle(rKeys[start]);
        if (Double.isNaN(from)) return;
        // the direction the keys push in the world, tick by tick, relative to the window's start
        double yawSoFar = 0, worst = 0;
        boolean changed = false;
        for (long k = tick - n + 1; k <= tick; k++) {
            int i = find(k);
            double a = keyAngle(rKeys[i]);
            if (Double.isNaN(a)) return; // keys released: not a trial
            changed |= (rKeys[i] & 15) != (rKeys[start] & 15);
            yawSoFar += rYaw[i];
            worst = Math.max(worst, Math.abs(RotationTracker.wrap(yawSoFar + a - from)));
        }
        moveFixNext = tick + n; // windows do not overlap: one turn is one trial
        profile().bern(kMoveFix).add(changed && worst <= cfg.auraMoveFixToleranceDeg);
        owner.check(this);
    }

    /** Direction the movement keys push in, relative to the yaw (forward 0, left -90, right 90); NaN for none. */
    static double keyAngle(int keys) {
        int f = ((keys & 1) != 0 ? 1 : 0) - ((keys & 2) != 0 ? 1 : 0);
        int s = ((keys & 4) != 0 ? 1 : 0) - ((keys & 8) != 0 ? 1 : 0);
        if (f == 0 && s == 0) return Double.NaN;
        return Math.toDegrees(Math.atan2(-s, f));
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest impulse = owner.bernTest(kImpulse, cfg.auraImpulseNullRate, cfg.auraImpulseMinTrials, cfg.auraImpulseMinHits);
        SubTest cooldown = owner.bernTest(kCooldown, cfg.auraCooldownNullRate, cfg.auraCooldownMinTrials, cfg.auraCooldownMinHits);
        SubTest moveFix = owner.bernTest(kMoveFix, cfg.auraMoveFixNullRate, cfg.auraMoveFixMinTrials, cfg.auraMoveFixMinHits);
        SubTest repeat = owner.bernTest(kNoRepeat, cfg.auraRepeatNullRate, cfg.auraRepeatMinTrials, cfg.auraRepeatMinHits);
        // (a crystal needs no charged attack: the jump takes the place of the cooldown)
        if (crystals) cooldown = owner.bernTest(JUMP, cfg.crystalJumpNullRate, cfg.crystalJumpMinTrials, cfg.crystalJumpMinHits);
        double p = averageE(impulse, cooldown, moveFix, repeat);
        SubTest best = strongest(impulse, cooldown, moveFix, repeat);
        BernoulliEvidence st = profile().bernoulli(kStall);
        StringBuilder d = new StringBuilder("strongest ").append(best.describe());
        for (SubTest t : new SubTest[]{impulse, cooldown, moveFix, repeat}) {
            if (t != best && t.trials() > 0) d.append("; ").append(t.key()).append(' ').append(t.hits()).append('/').append(t.trials());
        }
        if (st != null && st.trials() > 0) d.append("; [info] ").append(kStall).append(' ').append(st.hits()).append('/').append(st.trials());
        if (!note.isEmpty()) d.append("; ").append(note);
        return new Evaluation(p, true, d.toString());
    }
}
