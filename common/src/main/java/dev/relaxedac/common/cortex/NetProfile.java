package dev.relaxedac.common.cortex;

import java.util.Map;

/**
 * The Cortex part of {@code NetMessage.ProfileSync}: copy these into the message fields of the same name.
 * All values are cumulative totals (the proxy replaces, it does not add).
 *
 * @param suspicion     combiner probability 0..1
 * @param checkVl       Cortex VLs keyed {@code Cortex.<Type>} — merge into the zone's checkVl map
 * @param xrayChiSquare Fisher statistic Σ −2 ln p over tested mining sessions
 * @param xrayTrials    number of tested mining sessions (Fisher k; df = 2k)
 * @param combatScore   combat evidence in "bits": −log10 of the Bonferroni-combined AutoClicker/Aim p-value
 */
public record NetProfile(double suspicion, Map<String, Double> checkVl, double xrayChiSquare, int xrayTrials,
                         double combatScore) {
}
