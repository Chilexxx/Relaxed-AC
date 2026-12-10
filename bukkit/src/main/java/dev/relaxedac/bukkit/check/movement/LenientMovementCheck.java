package dev.relaxedac.bukkit.check.movement;

import dev.relaxedac.bukkit.check.Check;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;

import java.util.Locale;

/**
 * Movement envelope for clients that cannot be predicted 1:1: Bedrock players (Geyser translates their
 * movement, so tick structure and physics differ) and older Java clients behind a protocol translator.
 * Only physically impossible movement is flagged, with generous margins, so these players are never
 * false-flagged; full prediction covers native 26.2 clients.
 */
public final class LenientMovementCheck extends Check {
    private double lastX, lastY, lastZ;
    private boolean has;
    private int airTicks;
    private double lastDy;
    private int risingAirTicks;

    public LenientMovementCheck(RacPlayer p) {
        super(p, "envelope", "movement");
    }

    public void onTick(TickData t) {
        if (!active() || !t.hasPos || player.exempt() || player.vehicleId() >= 0 || player.dead()) {
            reset(t);
            return;
        }
        if (!has || player.movement().hasPendingTeleport()) {
            reset(t);
            return;
        }
        PlayerEnv env = player.compensated().env();
        if (env.mayfly || env.spectator || env.creative) {
            reset(t);
            return;
        }
        double dx = t.x - lastX, dy = t.y - lastY, dz = t.z - lastZ;
        double h = Math.hypot(dx, dz);
        double mult = player.bedrock() ? 1.6 : 1.25;
        // sprint-jump on ice under a speed effect with a soul speed / velocity margin
        double speedFactor = Math.max(1.0, env.movementSpeed / 0.1);
        double maxH = (0.62 * speedFactor + 0.35) * mult;
        boolean exemptMotion = player.recentlyKnockedBack() || player.movement().body.fallFlying
                || player.fireworkBoosts() > 0 || env.riptideStrength > 0 || player.movement().graceTicks > 0;
        if (!exemptMotion && h > maxH) {
            flag("Speed", Math.min(5, (h - maxH) * 4 + 1), String.format(Locale.ROOT, "moved %.2f b/t (max %.2f)", h, maxH));
            if (config().bool("setback", !player.bedrock())) player.movement().requestSetback();
        }
        double maxUp = (0.42 + Math.max(0, env.jumpBoost + 1) * 0.1 + 0.6) * mult; // jump + step
        if (!exemptMotion && dy > maxUp && env.levitation < 0) {
            flag("Vertical", Math.min(5, (dy - maxUp) * 4 + 1), String.format(Locale.ROOT, "rose %.2f blocks in a tick", dy));
            if (config().bool("setback", !player.bedrock())) player.movement().requestSetback();
        }
        // sustained flight: rising or hovering in the air without anything that allows it
        boolean ground = t.onGround;
        if (ground) {
            airTicks = 0;
            risingAirTicks = 0;
        } else {
            airTicks++;
            if (dy >= -0.01 && lastDy >= -0.01 && env.levitation < 0 && !env.slowFalling && !exemptMotion) risingAirTicks++;
            else risingAirTicks = Math.max(0, risingAirTicks - 1);
            int limit = player.bedrock() ? 40 : 20;
            if (risingAirTicks > limit && !nearClimbableOrFluid()) {
                flag("Fly", 1.0, "hovered/rose for " + risingAirTicks + " ticks in the air");
                risingAirTicks = limit / 2;
            }
        }
        lastDy = dy;
        lastX = t.x;
        lastY = t.y;
        lastZ = t.z;
    }

    private boolean nearClimbableOrFluid() {
        var w = player.world();
        int bx = (int) Math.floor(lastX), by = (int) Math.floor(lastY), bz = (int) Math.floor(lastZ);
        var table = player.plugin().blockTable();
        for (int x = bx - 1; x <= bx + 1; x++) for (int y = by - 1; y <= by + 2; y++) for (int z = bz - 1; z <= bz + 1; z++) {
            int s = w.state(x, y, z);
            if (s < 0) return true;
            int f = table.flags(s);
            if ((f & (dev.relaxedac.bukkit.engine.block.BlockTable.F_CLIMBABLE | dev.relaxedac.bukkit.engine.block.BlockTable.F_WATER
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_LAVA | dev.relaxedac.bukkit.engine.block.BlockTable.F_BUBBLE_COLUMN
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_SCAFFOLDING | dev.relaxedac.bukkit.engine.block.BlockTable.F_COBWEB
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_POWDER_SNOW | dev.relaxedac.bukkit.engine.block.BlockTable.F_HONEY
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_SLIME)) != 0) return true;
            if (!table.has(s, dev.relaxedac.bukkit.engine.block.BlockTable.F_AIR) && y <= by) return true; // standing on something
        }
        return false;
    }

    private void reset(TickData t) {
        if (t.hasPos) {
            lastX = t.x;
            lastY = t.y;
            lastZ = t.z;
            has = true;
        }
        airTicks = 0;
        risingAirTicks = 0;
    }
}
