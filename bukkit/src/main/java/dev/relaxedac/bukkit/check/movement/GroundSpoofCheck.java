package dev.relaxedac.bukkit.check.movement;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;

import java.util.Locale;

/**
 * NoFall / Criticals / ground spoofing. The server trusts the client's onGround flag for fall damage
 * and critical hits; the predictor knows the real value, so the packet is always rewritten to it and
 * repeated mismatches are flagged.
 */
public final class GroundSpoofCheck extends Check {
    public GroundSpoofCheck(RacPlayer p) {
        super(p, "groundspoof", "movement");
    }

    /** Returns true if the packet's onGround should be replaced by the predicted value. */
    public boolean handle(boolean reported, boolean predicted, double fallDistance) {
        if (!active()) return false;
        buffer += 1.0;
        if (!reported) {
            lastAirClaim = player.clientTicks();
            var m = player.movement();
            if (m.kForward ^ m.kBackward || m.kLeft ^ m.kRight) walkedInAir = Math.min(40, walkedInAir + 1);
        }
        if (buffer > config().num("buffer", 2.0)) {
            // claiming air while standing earns crits only with a hit around it; without one it is a frozen /
            // air-stuck client or a ground-state exploit
            String type = reported ? "NoFall" : player.clientTicks() - player.lastAttackTick <= 10 ? "Criticals"
                    : walkedInAir >= 5 ? "AntiHunger" : "AirSpoof";
            flag(type, 1.0, String.format(Locale.ROOT, "reported=%s predicted=%s fall=%.2f", reported, predicted, fallDistance));
        }
        return true;
    }

    /** Walking on the ground while claiming to be in the air costs no hunger: the AntiHunger cheat. */
    private int walkedInAir;
    private int lastAirClaim = Integer.MIN_VALUE / 2;

    /** The client lied about being in the air moments ago: its missing ground updates come from the same lie. */
    public boolean claimedAirRecently() { return player.clientTicks() - lastAirClaim <= 25; }

    public void afterTick() {
        if (walkedInAir > 0 && player.clientTicks() - lastAirClaim > 200) walkedInAir = 0;
        buffer = Math.max(0, buffer - 0.05);
    }
}
