package dev.relaxedac.common.cortex;

/**
 * Freecam / ESP-guided interactions. Two sub-tests (Bonferroni):
 * <ul>
 *   <li>{@code freecam.noLos} — interactions with no line of sight from the server-side eye, while the body is
 *       stationary or the sent rotation is &ge; {@link CortexConfig#freecamAngleDeg} off the target (entity
 *       attacks need both: combat around corners with latency is noisy).</li>
 *   <li>{@code freecam.offAngle} — interactions in line of sight but &ge; {@link CortexConfig#freecamOffAngleDeg}
 *       away from where the player is looking.</li>
 * </ul>
 * Hits closer than {@link CortexConfig#freecamThinMillis} to the previous counted hit are not counted again
 * (one lag spike must not produce a burst of evidence); every interaction still counts as a trial.
 * Opening containers that were hidden from every recent position is reported as a supporting feature.
 */
final class FreecamAnalyzer extends Analyzer {
    static final String NO_LOS = "freecam.noLos", OFF_ANGLE = "freecam.offAngle", HIDDEN = "freecam.hiddenContainer";
    private long lastNoLos = Long.MIN_VALUE / 2, lastOff = Long.MIN_VALUE / 2;

    FreecamAnalyzer(PlayerCortex owner) {
        super(owner);
    }

    @Override
    Detector detector() {
        return Detector.FREECAM;
    }

    void onInteraction(Interaction i) {
        CortexConfig cfg = cfg();
        long thin = cfg.freecamThinMillis * 1_000_000L;
        boolean angled = i.angleError() >= cfg.freecamAngleDeg;
        boolean noLos = i.kind() == Interaction.Kind.ENTITY_ATTACK
                ? !i.lineOfSight() && i.bodyStationary() && angled
                : !i.lineOfSight() && (i.bodyStationary() || angled);
        boolean countNoLos = noLos && i.nanoTime() - lastNoLos >= thin;
        if (countNoLos) lastNoLos = i.nanoTime();
        profile().bern(NO_LOS).add(countNoLos);
        boolean off = i.lineOfSight() && i.angleError() >= cfg.freecamOffAngleDeg;
        boolean countOff = off && i.nanoTime() - lastOff >= thin;
        if (countOff) lastOff = i.nanoTime();
        profile().bern(OFF_ANGLE).add(countOff);
        if (i.kind() == Interaction.Kind.CONTAINER_OPEN) profile().bern(HIDDEN).add(i.targetHidden());
        owner.check(this);
    }

    @Override
    Evaluation evaluate() {
        CortexConfig cfg = cfg();
        SubTest noLos = owner.bernTest(NO_LOS, cfg.freecamNullRate, cfg.freecamMinInteractions, cfg.freecamMinHits);
        SubTest off = owner.bernTest(OFF_ANGLE, cfg.freecamNullRate, cfg.freecamMinInteractions, cfg.freecamMinHits);
        if (noLos.trials() == 0) return Evaluation.NONE;
        BernoulliEvidence hidden = profile().bernoulli(HIDDEN);
        String details = noLos.describe() + "; " + off.describe()
                + (hidden != null && hidden.trials() > 0 ? "; hidden containers opened " + hidden.hits() + "/" + hidden.trials() : "");
        return new Evaluation(bonferroni(noLos, off), true, details);
    }
}
