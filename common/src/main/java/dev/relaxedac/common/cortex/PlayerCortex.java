package dev.relaxedac.common.cortex;

import dev.relaxedac.common.util.StatMath;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Cortex for one player. <b>Not thread-safe:</b> the platform must serialise all calls for a player
 * (e.g. run them on that player's Netty/event thread or a per-player serial executor). Different players
 * may run on different threads; shared state lives in {@link CortexEngine} and is thread-safe.
 *
 * <p>Units: client ticks for {@link #onRotation}, {@link #onSwing}, {@link #onAttack}; {@link System#nanoTime()}
 * for everything else; angles in degrees; distances in blocks. See {@code common/CORTEX.md}.
 */
public final class PlayerCortex {
    /** {@link #onRotation} flag: server-forced rotation (teleport, look-at, respawn) — never evidence. */
    public static final int FORCED = 1;
    /** {@link #onRotation} flag: the player is digging a block this tick (START_DESTROY until STOP/ABORT). */
    public static final int DIGGING = 2;
    /** {@link #onRotation} flag: the player is riding a vehicle. */
    public static final int VEHICLE = 4;
    /** {@link #onRotation} flag: the player's horizontal position changed this tick. */
    public static final int MOVING = 8;

    private final CortexEngine engine;
    private final PlayerProfile profile;
    private final RotationTracker rotation;
    private final XrayAnalyzer xray;
    private final ClickAnalyzer clicks;
    private final AimAnalyzer aim;
    private final FishAnalyzer fish;
    private final BotAnalyzer bot;
    private final EdgeJumpAnalyzer edge;
    private final FreecamAnalyzer freecam;
    final AuraAnalyzer aura, crystal;
    private int keys;
    private final Analyzer[] analyzers = new Analyzer[Detector.COUNT];
    private final double[] pCache = new double[Detector.COUNT];
    private final String[] detailCache = new String[Detector.COUNT];
    private final List<Finding> findings = new ArrayList<>();
    private boolean bedrock;
    private int ticksSinceActivity;

    PlayerCortex(CortexEngine engine, PlayerProfile profile) {
        this.engine = engine;
        this.profile = profile;
        this.joinedWith = counters();
        if (profile.createdMillis == 0) profile.createdMillis = engine.wallMillis();
        CortexConfig cfg = engine.config();
        this.rotation = new RotationTracker(cfg.aimGridSamples);
        this.xray = new XrayAnalyzer(this);
        this.clicks = new ClickAnalyzer(this);
        this.aim = new AimAnalyzer(this, rotation);
        this.fish = new FishAnalyzer(this);
        this.bot = new BotAnalyzer(this, rotation);
        this.edge = new EdgeJumpAnalyzer(this);
        this.freecam = new FreecamAnalyzer(this);
        this.aura = new AuraAnalyzer(this, rotation, false);
        this.crystal = new AuraAnalyzer(this, rotation, true);
        for (Analyzer a : List.of(xray, clicks, aim, fish, bot, edge, freecam, aura, crystal)) analyzers[a.detector().ordinal()] = a;
        Arrays.fill(pCache, 1.0);
        refreshAll();
    }

    // ================================================================== events

    /** Bedrock (Geyser) players: input-device dependent detectors (clicks, aim, bot rotations, edge) are off. */
    public void setBedrock(boolean bedrock) {
        this.bedrock = bedrock;
    }

    /** Call when the player joins (wall clock millis); used for activity patterns. */
    public void onJoin(long wallMillis) {
        profile.markActive(wallMillis);
    }

    /** Call when the player leaves: closes the mining session (its plan may still be probed/evaluated). */
    public void onQuit() {
        xray.closeSession();
        fish.flushStillness();
        bot.flushStillness();
        contributePopulationRates();
        profile.updatedMillis = engine.wallMillis();
    }

    /** One call per client tick without a combat target. See the full overload. */
    public void onRotation(long clientTick, float yaw, float pitch, int flags) {
        onRotation(clientTick, yaw, pitch, flags, -1, Float.NaN, Float.NaN, Float.NaN);
    }

    /**
     * One call per client tick (movement packet / tick-end), with the rotation the client sent.
     *
     * @param clientTick   monotonically increasing client tick counter (count of tick-end packets)
     * @param yaw          raw yaw as sent (unwrapped float, degrees)
     * @param pitch        pitch as sent (degrees)
     * @param flags        {@link #FORCED} | {@link #DIGGING} | {@link #VEHICLE}
     * @param targetId     entity id of the current combat target, or -1 (last attacked entity within 6 blocks
     *                     for 3 s, else the entity nearest the crosshair within 4.5 blocks and 30°)
     * @param yawError     wrapped target-centre yaw minus player yaw (degrees), NaN without target
     * @param pitchError   target-centre pitch minus player pitch (degrees), NaN without target
     * @param hitboxRadius angular radius of the target hitbox (degrees, ≈ atan(0.3 / distance)), NaN if unknown
     */
    public void onRotation(long clientTick, float yaw, float pitch, int flags, int targetId, float yawError,
                           float pitchError, float hitboxRadius) {
        CortexConfig cfg = engine.config();
        if (!cfg.enabled) return;
        boolean learnGrid = targetId < 0 && (flags & (DIGGING | VEHICLE)) == 0;
        rotation.update(clientTick, yaw, pitch, (flags & FORCED) != 0, learnGrid, cfg);
        fish.onRotationTick(rotation);
        if (!bedrock) {
            if (cfg.aimEnabled) aim.onTick(clientTick, flags, targetId, yawError, pitchError, hitboxRadius);
            if (cfg.botEnabled) bot.onTick(clientTick, flags, targetId >= 0);
            if (cfg.killAuraEnabled) aura.onTick(clientTick, flags, keys);
            if (cfg.crystalAuraEnabled) crystal.onTick(clientTick, flags, keys);
            if (cfg.edgeJumpEnabled) edge.onRotation(clientTick, (flags & (FORCED | VEHICLE)) != 0 ? Float.NaN : yaw,
                    (flags & VEHICLE) != 0 ? -1 : rotation.offGridState(cfg));
        }
        if (++ticksSinceActivity >= 1200) {
            ticksSinceActivity = 0;
            profile.markActive(engine.wallMillis());
        }
    }

    /** An arm swing that is a click (not one of the repeated swings while digging a block). */
    public void onSwing(long clientTick) {
        CortexConfig cfg = engine.config();
        if (!cfg.enabled || bedrock) return;
        if (cfg.killAuraEnabled) aura.onSwing(clientTick);
        if (cfg.crystalAuraEnabled) crystal.onSwing(clientTick);
        if (cfg.autoClickerEnabled) clicks.onSwing(clientTick);
    }

    /**
     * An entity attack.
     *
     * @param yawError   target-centre yaw minus player yaw at the attack (degrees), NaN if unknown
     * @param pitchError target-centre pitch minus player pitch (degrees), NaN if unknown
     * @param reach      eye→hitbox distance (blocks); informational
     * @param hitboxHit  the ray from the sent rotation intersects the (lag-compensated, expanded) hitbox
     */
    public void onAttack(long clientTick, int targetId, float yawError, float pitchError, double reach,
                         boolean hitboxHit) {
        onAttack(clientTick, targetId, yawError, pitchError, reach, hitboxHit, 0);
    }

    /** A hit on an end crystal: judged on its own, not as a fight (every crystal is a new target that never moves). */
    public void onCrystalAttack(long clientTick, int targetId) {
        CortexConfig cfg = engine.config();
        if (!cfg.enabled || bedrock) return;
        aura.disengage();
        if (cfg.crystalAuraEnabled) crystal.onAttack(clientTick, targetId, 0);
        if (cfg.autoClickerEnabled) clicks.onAttack(clientTick);
    }

    /**
     * An entity attack, with the attack cooldown of the held item.
     *
     * @param chargeTicks ticks after an attack or swing until the next attack is fully charged: the smallest gap g
     *                    with {@code g + 0.5 >= 20 / attackSpeed} (vanilla fist 5, sword 12); 0 if unknown
     */
    public void onAttack(long clientTick, int targetId, float yawError, float pitchError, double reach,
                         boolean hitboxHit, int chargeTicks) {
        CortexConfig cfg = engine.config();
        if (!cfg.enabled || bedrock) return;
        if (cfg.killAuraEnabled) aura.onAttack(clientTick, targetId, chargeTicks);
        crystal.disengage();
        if (cfg.autoClickerEnabled) clicks.onAttack(clientTick);
        if (!cfg.aimEnabled) return;
        aim.onAttack(clientTick, targetId, yawError, pitchError, hitboxHit);
    }

    public void onBlockBreak(BlockBreak b) {
        CortexConfig cfg = engine.config();
        if (!cfg.enabled) return;
        profile.markActive(engine.wallMillis());
        if (cfg.xrayEnabled) xray.onBreak(b);
        if (cfg.botEnabled && !bedrock) bot.onBreak(b);
    }

    /**
     * Digging started (START_DESTROY), before the rotation of this tick arrives.
     *
     * @param canonYawError   yaw error (degrees) to the nearest "canonical" aim point of the block: its centre or
     *                        the centre of one of its faces; NaN if unknown
     * @param canonPitchError pitch error to the same point; NaN if unknown
     * @param centerError     angle between the look vector and the eye→block-centre vector; NaN if unknown
     */
    public void onDigStart(long clientTick, int x, int y, int z, float canonYawError, float canonPitchError,
                           float centerError) {
        if (botOn()) bot.onDigStart(clientTick, x, y, z, canonYawError, canonPitchError, centerError);
    }

    /** The player finished breaking a block (STOP_DESTROY), in client ticks. */
    public void onDigFinish(long clientTick) {
        if (botOn()) bot.onDigFinish(clientTick);
    }

    /** A block was placed against {@code face} (0..5) of the block at x, y, z. */
    public void onPlace(long clientTick, int x, int y, int z, int face) {
        if (botOn()) bot.onPlace(clientTick, x, y, z, face);
    }

    /** The player used (right-clicked) the block at x, y, z, whether or not something was placed. */
    public void onBlockUse(long clientTick, int x, int y, int z) {
        if (botOn()) bot.onBlockUse(clientTick, engine.wallMillis(), x, y, z);
    }

    /** A right click was sent, on a block or in the air. Call before {@link #onPlacedCell} for the same click. */
    public void onUseClick() {
        if (botOn()) bot.onUseClick();
    }

    /**
     * A block face was clicked: the cell behind it. {@code towerPhase}: height of the feet above the bottom of
     * that cell while it is straight below the player in the air, else NaN.
     */
    public void onPlacedCell(long clientTick, int x, int y, int z, float towerPhase) {
        if (botOn()) bot.onPlacedCell(clientTick, x, y, z, towerPhase);
    }

    /** Once per client tick: the block the player stands on ({@code standing} false in the air) and the sneak key. */
    public void onStanding(long clientTick, boolean standing, int x, int y, int z, boolean sneaking) {
        if (botOn()) bot.onStanding(clientTick, standing, x, y, z, sneaking);
    }

    /**
     * Once per client tick, before {@link #onRotation}: the movement keys held. Bits 1 forward, 2 back, 4 left,
     * 8 right (the kill-aura move-fix test reads these four); higher bits (jump, sneak, sprint) in any stable encoding.
     */
    public void onMovementInput(int keys) {
        this.keys = keys;
        if (botOn()) bot.onInput(keys);
    }

    private boolean botOn() {
        CortexConfig cfg = engine.config();
        return cfg.enabled && cfg.botEnabled && !bedrock;
    }

    public void onFishCast(long nanoTime) {
        if (enabled(Detector.AUTO_FISH)) fish.onCast(nanoTime);
    }

    /** Server-side bite: the moment the fish is hooked (bobber pulled under). */
    public void onFishBite(long nanoTime) {
        if (enabled(Detector.AUTO_FISH)) fish.onBite(nanoTime);
    }

    /** Reel-in packet received. {@code rttMillis}: latest measured round-trip time, or -1. */
    public void onFishReel(long nanoTime, int rttMillis) {
        if (!enabled(Detector.AUTO_FISH)) return;
        profile.markActive(engine.wallMillis());
        fish.onReel(nanoTime, rttMillis);
    }

    public void onJump(JumpSample j) {
        if (enabled(Detector.EDGE_JUMP) && !bedrock) edge.onJump(j);
    }

    public void onInteraction(Interaction i) {
        if (enabled(Detector.FREECAM)) freecam.onInteraction(i);
    }

    private boolean enabled(Detector d) {
        return engine.config().enabled(d);
    }

    // ================================================================== x-ray plans

    /** Next probe plan for a closed mining session, or null. Call on the player's thread. */
    public XrayTrialPlan pollXrayPlan() {
        return xray.poll();
    }

    /**
     * Like {@link #pollXrayPlan()}, but first closes the current mining session if the player has not broken a
     * block for {@link CortexConfig#xraySessionGapMillis} — call this periodically (e.g. every few seconds).
     */
    public XrayTrialPlan pollXrayPlan(long nanoNow) {
        xray.closeIfStale(nanoNow);
        return xray.poll();
    }

    /** Why the last closed mining session was not tested, once; null if it was or nothing closed. */
    public String drainXrayNote() {
        return xray.drainNote();
    }

    public int pendingXrayPlans() {
        return xray.pendingCount();
    }

    /** Force-closes the current mining session (world change, quit, long idle). */
    public void endMiningSession() {
        xray.closeSession();
    }

    /** Evaluates a fully filled plan. Call on the player's thread. */
    public XrayResult evaluateXray(XrayTrialPlan plan) {
        return xray.evaluatePlan(plan);
    }

    public XrayResult lastXrayResult() {
        return xray.lastResult();
    }

    // ================================================================== outputs

    /** Findings since the last call (oldest first). */
    public List<Finding> drainFindings() {
        if (findings.isEmpty()) return List.of();
        List<Finding> out = List.copyOf(findings);
        findings.clear();
        return out;
    }

    /** Combiner probability that the player cheats (0..1), at least the imported network suspicion. */
    public double suspicion() {
        decayExternal();
        return Math.max(engine.model().predict(features()), profile.externalSuspicion);
    }

    /** Current p-value (or p-equivalent) of a detector; 1 when there is no evidence. */
    public double pValue(Detector d) {
        return pCache[d.ordinal()];
    }

    public String explain(Detector d) {
        String s = detailCache[d.ordinal()];
        return s == null ? "no data" : s;
    }

    /** Multi-line staff report. */
    public String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("Cortex ").append(profile.player()).append(" suspicion ").append(CortexStats.f2(suspicion()))
                .append(profile.confirmedCheater ? " [confirmed]" : "").append('\n');
        for (Detector d : Detector.values()) {
            sb.append("  ").append(d.type).append(": p=").append(CortexStats.fmtP(pCache[d.ordinal()]))
                    .append(" vl=").append(CortexStats.f1(profile.vl[d.ordinal()])).append(" — ")
                    .append(explain(d)).append('\n');
        }
        return sb.toString();
    }

    public UUID id() {
        return profile.player;
    }

    /** Detached deep copy, safe to hand to an async thread for saving. */
    public PlayerProfile exportProfile() {
        profile.updatedMillis = engine.wallMillis();
        return profile.copy();
    }

    /**
     * Imports the Cortex-relevant fields of a {@code NetMessage.ProfileLoad}. The x-ray Fisher statistic is
     * adopted when the network has seen more sessions than this profile (it is cumulative across zones).
     * Imported values alone never satisfy the x-ray flag gates (those need locally verified sessions).
     */
    public void importNetwork(double suspicion, Map<String, Double> checkVl, double xrayChiSquare, int xrayTrials,
                              double combatScore) {
        // a session adds at most -2·ln(1/(N+1)) (≈ 10.6 for N = 199) to the Fisher sum: anything beyond that
        // or an absurd session count is a corrupt or forged message
        if (xrayTrials > profile.xrayTrials && xrayTrials <= PlayerProfile.MAX_XRAY_TRIALS
                && Double.isFinite(xrayChiSquare) && xrayChiSquare >= 0 && xrayChiSquare <= 16.0 * xrayTrials) {
            profile.xrayFisherSum = xrayChiSquare;
            profile.xrayTrials = xrayTrials;
        }
        if (checkVl != null) {
            for (Detector d : Detector.values()) {
                Double v = checkVl.get(d.vlKey());
                if (v != null && Double.isFinite(v)) profile.vl[d.ordinal()] = Math.max(profile.vl[d.ordinal()], v);
            }
        }
        decayExternal();
        if (Double.isFinite(suspicion)) profile.externalSuspicion = StatMath.clamp(suspicion, 0, 1);
        if (Double.isFinite(combatScore)) profile.externalCombatScore = Math.max(0, combatScore);
        refresh(xray);
    }

    /**
     * What other zones said fades here too (the proxy's default half-life): this zone re-exports it every minute,
     * and without decay one old false positive would follow the player at full strength while they stay online.
     */
    private static final double EXTERNAL_HALF_LIFE_MILLIS = 30 * 60_000.0;
    private long externalAt = System.currentTimeMillis();

    private void decayExternal() {
        long now = System.currentTimeMillis();
        long dt = now - externalAt;
        if (dt <= 0) return;
        double f = Math.pow(0.5, dt / EXTERNAL_HALF_LIFE_MILLIS);
        profile.externalSuspicion *= f;
        profile.externalCombatScore *= f;
        externalAt = now;
    }

    /** Values for {@code NetMessage.ProfileSync} (cumulative). */
    public NetProfile networkSnapshot() {
        decayExternal();
        Map<String, Double> vls = new LinkedHashMap<>();
        for (Detector d : Detector.values()) {
            double v = profile.vl[d.ordinal()];
            if (v > 0) vls.put(d.vlKey(), v);
        }
        double combatP = Math.min(1, 4 * Math.min(Math.min(pCache[Detector.AUTO_CLICKER.ordinal()], pCache[Detector.CRYSTAL_AURA.ordinal()]),
                Math.min(pCache[Detector.AIM.ordinal()], pCache[Detector.KILL_AURA.ordinal()])));
        double combat = Math.max(CortexStats.evidence(combatP, 30), profile.externalCombatScore);
        return new NetProfile(suspicion(), vls, profile.xrayFisherSum, profile.xrayTrials, combat);
    }

    /**
     * Staff verdict. Trains the combiner (bounded step) on this player's current evidence. {@code true} marks
     * the player confirmed (never feeds baselines again); {@code false} clears accumulated evidence.
     */
    public void verdict(boolean cheating) {
        refreshAll();
        engine.model().train(features(), cheating, engine.config());
        if (cheating) {
            profile.confirmedCheater = true;
        } else {
            profile.confirmedCheater = false;
            profile.clears++;
            profile.clearEvidence();
            Arrays.fill(pCache, 1.0);
            refreshAll();
        }
    }

    // ================================================================== internals used by analyzers

    CortexEngine engine() {
        return engine;
    }

    CortexConfig cfg() {
        return engine.config();
    }

    PlayerProfile profile() {
        return profile;
    }

    /** Model input vector (see {@link CortexModel#FEATURES}). */
    double[] features() {
        double[] x = new double[CortexModel.SIZE];
        x[0] = 1;
        for (Detector d : Detector.values()) x[CortexModel.evIndex(d)] = CortexStats.evidence(pCache[d.ordinal()], 12) / 6;
        x[8] = clampOrZero(profile.featureMean("xray.rateZ") / 4, -1, 1);
        x[9] = profile.xrayTrials > 0 ? clampOrZero(profile.featureMean("xray.regularity"), 0, 1) : 0;
        x[10] = clampOrZero(profile.featureMean("xray.beeline"), -1, 1);
        x[11] = StatMath.clamp((profile.maxActiveHours24(engine.wallMillis()) - 16) / 8.0, 0, 1);
        x[12] = clampOrZero(profile.featureMean("aim.constVelZ") / 4, -1, 1);
        BernoulliEvidence hb = profile.bernoulli(AimAnalyzer.HITBOX);
        x[13] = hb != null && hb.trials() >= 20 ? hb.rate() : 0;
        return x;
    }

    private static double clampOrZero(double v, double lo, double hi) {
        return Double.isNaN(v) ? 0 : StatMath.clamp(v, lo, hi);
    }

    boolean suspected() {
        if (profile.confirmedCheater) return true;
        for (double p : pCache) if (p <= engine.config().suspectedP) return true;
        return suspicion() >= engine.config().suspectedThreshold;
    }

    /** Per-player aggregate + population baseline (population only while not suspected). */
    void observeFeature(String key, double value) {
        if (!Double.isFinite(value)) return;
        profile.feature(key).add(value);
        if (!suspected()) engine.baselines().observe(key, value);
    }

    void observePlayer(String key, double value) {
        if (Double.isFinite(value)) profile.feature(key).add(value);
    }

    void observePopulation(String key, double value) {
        if (Double.isFinite(value) && !suspected()) engine.baselines().observe(key, value);
    }

    Analyzer.SubTest bernTest(String key, double prior, long minTrials, long minHits) {
        return bernTest(key, prior, minTrials, minHits, engine.config().populationMinPlayers);
    }

    Analyzer.SubTest bernTest(String key, double prior, long minTrials, long minHits, int minPlayers) {
        CortexConfig cfg = engine.config();
        BernoulliEvidence b = profile.bernoulli(key);
        BernoulliEvidence old = b == null || freshSince == null ? null : freshSince.get(key);
        if (old != null) b = b.since(old);
        double r0 = engine.baselines().adaptiveNullRate(key, prior, minPlayers, cfg.populationSdMult);
        if (b == null) return new Analyzer.SubTest(key, 1, 0, 0, r0);
        return new Analyzer.SubTest(key, b.p(r0, minTrials, minHits), b.hits(), b.trials(), r0);
    }

    /** Players whose long-run rate of a Bernoulli sub-test has been measured (this zone or the network). */
    long populationPlayers(String key) {
        return engine.baselines().snapshot("rate." + key).n();
    }

    Analyzer.SubTest diffTest(String key, double floor, long minBaseline, long minExposed, long minHits) {
        DiffEvidence d = profile.differential(key);
        if (d == null) return new Analyzer.SubTest(key, 1, 0, 0, floor);
        String k = key + " (baseline " + d.baselineHits() + "/" + d.baselineTrials() + ")";
        return new Analyzer.SubTest(k, d.p(floor, minBaseline, minExposed, minHits), d.exposedHits(),
                d.exposedTrials(), d.nullRate(floor));
    }

    private void refresh(Analyzer a) {
        Analyzer.Evaluation ev = a.evaluate();
        int i = a.detector().ordinal();
        pCache[i] = ev.p();
        detailCache[i] = ev.details();
    }

    private void refreshAll() {
        for (Analyzer a : analyzers) refresh(a);
    }

    /** Counters at the last finding of each detector, and at the start of this session. */
    private final Map<Detector, Map<String, BernoulliEvidence>> spent = new java.util.EnumMap<>(Detector.class);
    private final Map<String, BernoulliEvidence> joinedWith;
    /** While set, {@link #bernTest} only counts what came after these counters. */
    private Map<String, BernoulliEvidence> freshSince;

    private Map<String, BernoulliEvidence> counters() {
        Map<String, BernoulliEvidence> m = new java.util.HashMap<>();
        profile.bernoulli.forEach((k, v) -> m.put(k, v.copy()));
        return m;
    }

    /** Re-evaluates a detector and emits a finding if every gate passes. */
    void check(Analyzer a) {
        Analyzer.Evaluation ev = a.evaluate();
        Detector d = a.detector();
        int i = d.ordinal();
        pCache[i] = ev.p();
        detailCache[i] = ev.details();
        CortexConfig cfg = engine.config();
        if (!cfg.enabled(d) || !ev.eligible() || !(ev.p() <= cfg.flagP(d))) return;
        double confidence = engine.model().predict(features());
        if (confidence < cfg.minConfidence) return;
        long now = engine.wallMillis();
        if (profile.lastFlagMillis[i] > 0) {
            if (now - profile.lastFlagMillis[i] < cfg.findingCooldownMillis) return;
            if (ev.p() > profile.lastFlagP[i] * cfg.reflagFactor) return;
            // Evidence is kept for good, so after one finding any normal hit could set off the next one. What
            // happened since the last finding (or since joining) has to be enough by itself.
            freshSince = spent.computeIfAbsent(d, k -> joinedWith);
            double fresh;
            try {
                fresh = a.evaluate().p();
            } finally {
                freshSince = null;
            }
            if (!(fresh <= cfg.flagP(d))) return;
        }
        spent.put(d, counters());
        double vl = cfg.vl(d) * confidence;
        profile.vl[i] += vl;
        profile.lastFlagMillis[i] = now;
        profile.lastFlagP[i] = ev.p();
        profile.updatedMillis = now;
        String details = "p=" + CortexStats.fmtP(ev.p()) + " conf=" + CortexStats.f2(confidence) + " | " + ev.details();
        String type = d == Detector.BOT && ev.details().startsWith("Repeated") ? "Macro" : d.type;
        findings.add(new Finding("Cortex", type, "cortex", d, confidence, vl, ev.p(), details, now));
    }

    /** Per-player long-run hit rates feed the population null-rate adaptation (only raises null rates). */
    private void contributePopulationRates() {
        if (suspected()) return;
        for (Map.Entry<String, BernoulliEvidence> e : profile.bernoulli.entrySet()) {
            if (e.getValue().trials() >= 30) engine.baselines().observe("rate." + e.getKey(), e.getValue().rate());
        }
    }
}
