package dev.relaxedac.bukkit.check;

import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.common.cortex.Finding;

import java.util.Locale;

/** Findings of the Cortex behavioural engine (x-ray, aim, kill aura, autoclicker, auto-fish, bots, edge jump, freecam). */
public final class CortexCheck extends Check {
    public CortexCheck(RacPlayer p) {
        super(p, "cortex", "behaviour");
    }

    public void onFinding(Finding f) {
        if (!active()) return;
        if (player.plugin().calibrating()) {
            player.plugin().alerts().silent(player, name, f.type(), f.details());
            return;
        }
        flag(f.type(), f.vl(), String.format(Locale.ROOT, "%s (p=%.1e, confidence %.0f%%)", f.details(), f.pValue(), f.confidence() * 100));
    }
}
