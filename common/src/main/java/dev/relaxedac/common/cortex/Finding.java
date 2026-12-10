package dev.relaxedac.common.cortex;

/**
 * A Cortex detection, drained by the platform with {@link PlayerCortex#drainFindings()} and turned into
 * a normal alert ({@code check}/{@code type}/{@code category} match the alert pipeline).
 *
 * @param check      always "Cortex"
 * @param type       detector name, e.g. "Xray", "AutoFish" (see {@link Detector#type})
 * @param category   always "cortex" (alert colour category)
 * @param detector   detector enum
 * @param confidence model probability the player cheats, 0..1 (already &ge; the configured minimum)
 * @param vl         violation level to add
 * @param pValue     statistical p-value (or p-equivalent) behind the decision
 * @param details    human-readable explanation: features, values, baselines, p-values
 * @param timeMillis wall-clock time of the finding
 */
public record Finding(String check, String type, String category, Detector detector, double confidence, double vl,
                      double pValue, String details, long timeMillis) {
}
