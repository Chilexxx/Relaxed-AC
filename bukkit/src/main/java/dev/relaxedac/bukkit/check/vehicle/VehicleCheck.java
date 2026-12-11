package dev.relaxedac.bukkit.check.vehicle;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;

/**
 * Vehicle movement. The client sends a vehicle move only for vehicles it controls; full 1:1 prediction
 * of each vehicle kind lives in {@code engine.vehicle} and is driven from {@link #onMoveVehicle}.
 */
public final class VehicleCheck extends Check {
    public VehicleCheck(RacPlayer p) {
        super(p, "vehicle", "movement");
    }

    /** Returns false to drop the packet. */
    public boolean onMoveVehicle(ServerboundMoveVehiclePacket mv) {
        double x = mv.position().x, y = mv.position().y, z = mv.position().z;
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 3.0E7 || Math.abs(z) > 3.0E7 || Math.abs(y) > 2.0E7) {
            // vanilla's own limits: beyond them block loops would overflow int coordinates
            if (active()) flag("Invalid", 1.0, "non-finite or out-of-world vehicle position");
            return false;
        }
        if (player.vehicleId() < 0 && player.vehicleConfirmedAbsent()) {
            if (active()) flag("NotRiding", 1.0, "vehicle move while not riding anything");
            return false;
        }
        return player.vehicles().onMove(mv, this);
    }
}
