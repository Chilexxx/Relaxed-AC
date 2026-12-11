package dev.relaxedac.common.cortex;

/**
 * Aim / aimbot / killaura rotation analysis. Six sub-tests, Bonferroni-combined:
 * <ul>
 *   <li>{@code aim.lock} — windows of tracking a moving target with median error &le;
 *       {@link CortexConfig#aimLockErrorFraction} of the hitbox's angular radius (aim locked on the centre).</li>
 *   <li>{@code aim.snap} — target acquisitions that land within {@link CortexConfig#aimSnapLandDeg} of the
 *       centre in a single large rotation (humans overshoot/undershoot flicks by ~5-15% of the amplitude).</li>
 *   <li>{@code aim.flickback} — attacks bracketed by a large rotation and its exact reversal on the next tick
 *       (silent-rotation killaura).</li>
 *   <li>{@code aim.attackRotation} — while engaging, the rotation changes on attack ticks but almost never
 *       in between.</li>
 *   <li>{@code aim.switch} — switching between targets &ge; {@link CortexConfig#aimSwitchMinSeparation}° apart
 *       within {@link CortexConfig#aimSwitchMaxTicks} ticks.</li>
 *   <li>{@code aim.offgrid} (differential) — rotations off the player's own sensitivity grid while engaging,
 *       versus the same player's rate without a target.</li>
 * </ul>
 * {@code aim.zeroPitch} (yaw tracking with exactly zero pitch change, engaged vs not) is only reported: humans
 * strafe-track mostly horizontally and low-DPI mice often send no vertical counts, so it is not safe as a
 * trigger. Vehicle and server-forced ticks are never tested against the sensitivity grid.
 */
final class AimAnalyzer extends Analyzer {
    static final String LOCK = "aim.lock", SNAP = "aim.snap", FLICK = "aim.flickback", ATTACK_ROT = "aim.attackRotation",
            SWITCH = "aim.switch", OFFGRID = "aim.offgrid", ZERO_PITCH = "aim.zeroPitch", HITBOX = "aim.hitboxMiss";
    private static final int RING = 32;

    private final RotationTracker rt;
    private boolean prevHasTarget;
    private int prevTargetId = -1;
    private double prevE = Double.NaN, prevTYaw, prevTPitch, prevDy, prevDp;
    private boolean prevMoving;

    private final double[] lockNorm = new double[512], lockAbs = new double[512];
    private int lockN;

    private int segTicks, segEngaged, segTargetSeen, segGrid, segOff, segYawMoving, segZeroPitch;
    private int cvTrials, cvHits;
    private final dev.relaxedac.common.util.RunningStats jerk = new dev.relaxedac.common.util.RunningStats();

    private final long[] rTick = new long[RING];
    private final double[] rDy = new double[RING], rDp = new double[RING];
    private final boolean[] rEngaged = new boolean[RING], rAttack = new boolean[RING], rUsable = new boolean[RING],
            rFinal = new boolean[RING];
    private int ringHead;
    private long newestTick = Long.MIN_VALUE;
    private final long[] pendingAttacks = new long[8];
    private int pendingN;

    private int arTicks, arAttack, arAttackRot, arNon, arNonRot;

    private long lastAttackTick = Long.MIN_VALUE;
    private int lastAttackTarget = -1;
    private double lastAttackTYaw, lastAttackTPitch;
    private String note = "";

    AimAnalyzer(PlayerCortex owner, RotationTracker rt) {
        super(owner);
        this.rt = rt;
        java.util.Arrays.fill(rTick, Long.MIN_VALUE);
    }

    @Override
    Detector detector() {
        return Detector.AIM;
    }

    static double angle(double yaw1, double pitch1, double yaw2, double pitch2) {
        return Math.hypot(RotationTracker.wrap(yaw2 - yaw1), pitch2 - pitch1);
    }

    void onTick(long tick, int flags, int targetId, float yawErr, float pitchErr, float radius) {
        CortexConfig cfg = cfg();
        boolean hasTarget = targetId >= 0 && !Float.isNaN(yawErr) && !Float.isNaN(pitchErr);
        double e = hasTarget ? Math.hypot(yawErr, pitchErr) : Double.NaN;
        boolean engaged = hasTarget && e <= 30;
        double dy = rt.yawDelta(), dp = rt.dPitch, mag = Math.hypot(dy, dp);
        boolean usable = rt.consecutive && !rt.forced;
        double tYaw = rt.lastYaw + (hasTarget ? yawErr : 0), tPitch = rt.lastPitch + (hasTarget ? pitchErr : 0);
        boolean sameTarget = hasTarget && prevHasTarget && prevTargetId == targetId && usable;
        double tSpeed = sameTarget ? angle(prevTYaw, prevTPitch, tYaw, tPitch) : Double.NaN;

        // lock-on while the target moves across the view
        if (engaged && usable && tSpeed >= cfg.aimLockMinTargetSpeed) {
            double r = radius > 0 ? radius : 7.5;
            lockNorm[lockN] = e / r;
            lockAbs[lockN] = e;
            lockN++;
            if (lockN >= Math.min(lockNorm.length, Math.max(10, cfg.aimLockWindow))) {
                double medN = CortexStats.medianOf(lockNorm, lockN), medA = CortexStats.medianOf(lockAbs, lockN);
                boolean tell = medN <= cfg.aimLockErrorFraction && medA <= cfg.aimLockAbsoluteDeg;
                profile().bern(LOCK).add(tell);
                owner.observeFeature("aim.lockMedian", medN);
                note = "last tracking window median error " + CortexStats.f2(medA) + "° (" + pct(medN) + " of hitbox)";
                lockN = 0;
                owner.check(this);
            }
        }
        // snap: acquisition landing dead-centre in one big rotation
        if (sameTarget && prevE >= cfg.aimSnapFromDeg && e < cfg.aimSnapFromDeg) {
            double land = Math.max(cfg.aimSnapLandDeg, radius > 0 ? 0.05 * radius : 0);
            profile().bern(SNAP).add(mag >= cfg.aimSnapMinRotation && e <= land);
            owner.check(this);
        }
        // constant angular velocity (interpolating aimbots) and the angular-acceleration distribution
        // while engaging (human corrections are heavy-tailed) — supporting features only
        if (usable && prevMoving && mag >= 1) {
            cvTrials++;
            double acc = Math.hypot(dy - prevDy, dp - prevDp);
            if (acc < 0.01) cvHits++;
            if (engaged) jerk.add(acc);
            if (cvTrials >= 200) {
                double frac = (double) cvHits / cvTrials;
                PopulationBaselines.Snapshot s = owner.engine().baselines().snapshot("aim.constVel");
                if (s.n() >= 30) owner.observePlayer("aim.constVelZ", s.z(frac));
                owner.observeFeature("aim.constVel", frac);
                if (jerk.count() >= 50) owner.observeFeature("aim.accelKurtosis", jerk.kurtosis());
                jerk.reset();
                cvTrials = cvHits = 0;
            }
        }
        // 10-tick segments for the differential tests
        segTicks++;
        if (engaged) segEngaged++;
        if (hasTarget) segTargetSeen++;
        int g = (flags & PlayerCortex.VEHICLE) != 0 ? -1 : rt.offGridState(cfg);
        if (g >= 0) {
            segGrid++;
            if (g == 1) segOff++;
        }
        if (usable && Math.abs(dy) >= 2 && Math.abs(rt.lastPitch) < 80) {
            segYawMoving++;
            if (dp == 0) segZeroPitch++;
        }
        if (segTicks >= Math.max(4, cfg.aimSegmentTicks)) closeSegment();

        push(tick, dy, dp, engaged, usable);

        prevHasTarget = hasTarget;
        prevTargetId = targetId;
        prevE = e;
        prevTYaw = tYaw;
        prevTPitch = tPitch;
        prevDy = dy;
        prevDp = dp;
        prevMoving = usable && mag >= 1;
    }

    private void closeSegment() {
        boolean engagedSeg = segEngaged * 2 >= segTicks;
        boolean baselineSeg = segTargetSeen == 0;
        if (segGrid >= 3) {
            if (engagedSeg) profile().diff(OFFGRID).addExposed(segOff > 0);
            else if (baselineSeg) profile().diff(OFFGRID).addBaseline(segOff > 0);
        }
        if (segYawMoving >= 3) {
            boolean hit = segZeroPitch * 2 >= segYawMoving;
            if (engagedSeg) profile().diff(ZERO_PITCH).addExposed(hit);
            else if (baselineSeg) profile().diff(ZERO_PITCH).addBaseline(hit);
        }
        segTicks = segEngaged = segTargetSeen = segGrid = segOff = segYawMoving = segZeroPitch = 0;
        if (engagedSeg) owner.check(this);
    }

    void onAttack(long tick, int targetId, float yawErr, float pitchErr, boolean hitboxHit) {
        CortexConfig cfg = cfg();
        profile().bern(HITBOX).add(!hitboxHit);
        boolean dir = !Float.isNaN(yawErr) && !Float.isNaN(pitchErr);
        double tYaw = rt.lastYaw + (dir ? yawErr : 0), tPitch = rt.lastPitch + (dir ? pitchErr : 0);
        if (dir && lastAttackTick != Long.MIN_VALUE && targetId >= 0 && lastAttackTarget >= 0
                && targetId != lastAttackTarget && tick - lastAttackTick <= 20 && tick >= lastAttackTick) {
            double sep = angle(lastAttackTYaw, lastAttackTPitch, tYaw, tPitch);
            if (sep >= cfg.aimSwitchMinSeparation) {
                profile().bern(SWITCH).add(tick - lastAttackTick <= cfg.aimSwitchMaxTicks);
            }
        }
        if (dir) {
            lastAttackTick = tick;
            lastAttackTarget = targetId;
            lastAttackTYaw = tYaw;
            lastAttackTPitch = tPitch;
        }
        int idx = find(tick);
        if (idx >= 0) {
            rAttack[idx] = true;
        } else if (tick > newestTick && pendingN < pendingAttacks.length) {
            pendingAttacks[pendingN++] = tick;
        }
        owner.check(this);
    }

    private int find(long tick) {
        for (int back = 1; back <= RING; back++) {
            int idx = Math.floorMod(ringHead - back, RING);
            if (rTick[idx] == tick) return idx;
            if (rTick[idx] < tick) return -1;
        }
        return -1;
    }

    private void push(long tick, double dy, double dp, boolean engaged, boolean usable) {
        int idx = ringHead;
        rTick[idx] = tick;
        rDy[idx] = dy;
        rDp[idx] = dp;
        rEngaged[idx] = engaged;
        rUsable[idx] = usable;
        rFinal[idx] = false;
        rAttack[idx] = false;
        for (int i = 0; i < pendingN; i++) {
            if (pendingAttacks[i] == tick) rAttack[idx] = true;
        }
        int keep = 0;
        for (int i = 0; i < pendingN; i++) if (pendingAttacks[i] > tick) pendingAttacks[keep++] = pendingAttacks[i];
        pendingN = keep;
        ringHead = (ringHead + 1) % RING;
        newestTick = tick;
        int f = find(tick - 2);
        if (f >= 0 && !rFinal[f]) {
            rFinal[f] = true;
            finalizeTick(f);
        }
    }

    private void finalizeTick(int idx) {
        CortexConfig cfg = cfg();
        long a = rTick[idx];
        if (rEngaged[idx] && rUsable[idx]) {
            boolean rot = Math.hypot(rDy[idx], rDp[idx]) >= 0.5;
            int prev = find(a - 1);
            boolean afterAttack = prev >= 0 && rAttack[prev];
            arTicks++;
            if (rAttack[idx]) {
                arAttack++;
                if (rot) arAttackRot++;
            } else if (!afterAttack) {
                arNon++;
                if (rot) arNonRot++;
            }
            if (arTicks >= Math.max(20, cfg.aimAttackRotWindow)) {
                if (arAttack >= 6 && arNon >= 20) {
                    boolean tell = arNonRot <= 0.1 * arNon && arAttackRot >= 0.8 * arAttack;
                    profile().bern(ATTACK_ROT).add(tell);
                    owner.check(this);
                }
                arTicks = arAttack = arAttackRot = arNon = arNonRot = 0;
            }
        }
        if (rAttack[idx]) {
            int i1 = find(a + 1), i2 = find(a + 2);
            if (i1 < 0 || !rUsable[idx] || !rUsable[i1]) return;
            double m0 = Math.hypot(rDy[idx], rDp[idx]), m1 = Math.hypot(rDy[i1], rDp[i1]);
            double min = cfg.aimFlickMinDeg;
            if (m0 < min && m1 < min) return;
            boolean hit = flickBack(idx, i1, min, cfg.aimFlickReturnTolerance)
                    || (i2 >= 0 && rUsable[i2] && flickBack(i1, i2, min, cfg.aimFlickReturnTolerance));
            profile().bern(FLICK).add(hit);
            owner.check(this);
        }
    }

    private boolean flickBack(int p, int q, double min, double tol) {
        double mp = Math.hypot(rDy[p], rDp[p]), mq = Math.hypot(rDy[q], rDp[q]);
        if (mp < min || mq < min) return false;
        return Math.hypot(rDy[p] + rDy[q], rDp[p] + rDp[q]) <= tol * mp;
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest lock = owner.bernTest(LOCK, cfg.aimLockNullRate, 8, 6);
        // anytime-valid: a short run that is all hits is already beyond chance (10/10 at 5%: p < 1e-11)
        SubTest snap = owner.bernTest(SNAP, cfg.aimSnapNullRate, 10, cfg.aimMinHits);
        SubTest flick = owner.bernTest(FLICK, cfg.aimFlickNullRate, 10, cfg.aimMinHits);
        SubTest attackRot = owner.bernTest(ATTACK_ROT, cfg.aimAttackRotNullRate, 8, 6);
        SubTest sw = owner.bernTest(SWITCH, cfg.aimSwitchNullRate, 20, cfg.aimMinHits);
        SubTest off = owner.diffTest(OFFGRID, cfg.aimOffGridFloor, cfg.aimMinBaselineSegments, 20, cfg.aimMinHits);
        SubTest zero = owner.diffTest(ZERO_PITCH, cfg.aimZeroPitchFloor, cfg.aimMinBaselineSegments, 20, cfg.aimMinHits);
        double p = bonferroni(lock, snap, flick, attackRot, sw, off);
        SubTest best = strongest(lock, snap, flick, attackRot, sw, off);
        BernoulliEvidence hb = profile().bernoulli(HITBOX);
        String grid = rt.coherent ? "sensitivity step " + CortexStats.f2(rt.step * 1000) + "m° (" + pct(rt.gridFraction) + " on grid)"
                : "no stable sensitivity grid";
        double cv = profile().featureMean("aim.constVel"), ak = profile().featureMean("aim.accelKurtosis");
        String details = "strongest " + best.describe() + "; " + grid
                + (Double.isNaN(cv) ? "" : "; constant-velocity ticks " + pct(cv))
                + (Double.isNaN(ak) ? "" : "; engaged accel. kurtosis " + CortexStats.f1(ak))
                + (zero.trials() > 0 ? "; [info] " + zero.describe() : "")
                + (hb != null && hb.trials() > 0 ? "; hitbox misses " + hb.hits() + "/" + hb.trials() : "")
                + (note.isEmpty() ? "" : "; " + note);
        return new Evaluation(p, true, details);
    }
}
