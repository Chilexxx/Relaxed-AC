package dev.relaxedac.common.cortex;

/**
 * Outcome of one mining session's counterfactual replay test.
 *
 * @param session              per-player session index
 * @param conclusive           false if too few valid alternative locations (no evidence recorded)
 * @param pValue               (1 + #alternatives scoring &ge; actual) / (1 + #alternatives)
 * @param actualScore          weighted count of hidden veins the real blind path exposed
 * @param meanAlternativeScore mean score of the same path replayed elsewhere
 * @param alternatives         valid alternative locations used
 * @param valuableVeins        blind veins with weight &ge; {@link CortexConfig#xrayValuableWeight}
 * @param details              explanation
 */
public record XrayResult(int session, boolean conclusive, double pValue, double actualScore,
                         double meanAlternativeScore, int alternatives, int valuableVeins, String details) {
}
