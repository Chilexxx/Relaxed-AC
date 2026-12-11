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
    private int noGravityTicks;
    private double safeX, safeY, safeZ;
    private boolean safeKnown;
    private int fakeGround;
    /** Per tick: 0 = rewrite the movement packet's onGround to false (impossible ground claim), -1 = keep. */
    public int groundOverride = -1;

    public LenientMovementCheck(RacPlayer p) {
        super(p, "envelope", "movement");
    }

    public void onTick(TickData t) {
        groundOverride = -1;
        if (!active() || !t.hasPos || player.exempt() || player.vehicleId() >= 0 || player.dead()) {
            reset(t);
            return;
        }
        if (!has || player.movement().hasPendingTeleport() || player.movement().ticksSinceTeleport() < 3) {
            reset(t);
            return;
        }
        PlayerEnv env = player.compensated().env();
        if (env.mayfly || env.spectator || env.creative || player.allows(dev.relaxedac.bukkit.perm.Behaviour.FLY)) {
            reset(t);
            return;
        }
        double dx = t.x - lastX, dy = t.y - lastY, dz = t.z - lastZ;
        double h = Math.hypot(dx, dz);
        double mult = player.bedrock() ? 1.6 : 1.25;
        // sprint-jump on ice under a speed effect with a soul speed / velocity margin
        double speedFactor = Math.max(1.0, env.movementSpeed / 0.1);
        double maxH = (0.62 * speedFactor + 0.35) * mult;
        double maxUp = (0.42 + Math.max(0, env.jumpBoost + 1) * 0.1 + 0.6) * mult; // jump + step
        if ((h > maxH || Math.abs(dy) > Math.max(maxUp, 4.0)) && player.movement().arrivedAtTeleport(t.x, t.y, t.z)) {
            reset(t); // the server's own teleport, arriving late
            return;
        }
        boolean exemptMotion = player.recentlyKnockedBack() || player.movement().body.fallFlying
                || player.fireworkBoosts() > 0 || env.riptideStrength > 0;
        if (!exemptMotion && h > maxH) {
            flag("Speed", Math.min(5, (h - maxH) * 4 + 1), String.format(Locale.ROOT, "moved %.2f b/t (max %.2f)", h, maxH));
            if (config().bool("setback", !player.bedrock())) setback();
        }
        if (!exemptMotion && dy > maxUp && env.levitation < 0) {
            flag("Vertical", Math.min(5, (dy - maxUp) * 4 + 1), String.format(Locale.ROOT, "rose %.2f blocks in a tick", dy));
            if (config().bool("setback", !player.bedrock())) setback();
        }
        // NoFall: onGround claimed with nothing to stand on (exact collision shapes of the replica)
        if (t.onGround && !nothingBelowIsUncertain(t) && nothingBelow(t)) {
            fakeGround++;
            groundOverride = 0; // the server applies fall damage as it should
            if (fakeGround >= (player.bedrock() ? 4 : 2)) {
                flag("NoFall", 1.0, String.format(Locale.ROOT, "claimed ground %.2f blocks above anything solid (fall %.1f)",
                        gapBelow(t), Math.max(0, safeY - t.y)));
            }
        } else if (t.onGround) {
            fakeGround = 0;
        }
        // sustained flight: rising or hovering in the air without anything that allows it
        boolean ground = t.onGround && fakeGround == 0;
        if (ground) {
            airTicks = 0;
            risingAirTicks = 0;
        } else {
            airTicks++;
            if (dy >= -0.01 && lastDy >= -0.01 && env.levitation < 0 && !env.slowFalling && !exemptMotion) risingAirTicks++;
            else risingAirTicks = Math.max(0, risingAirTicks - 1);
            int limit = player.bedrock() ? 40 : 20;
            boolean special = nearClimbableOrFluid();
            if (risingAirTicks > limit && !special) {
                flag("Fly", 1.0, "hovered/rose for " + risingAirTicks + " ticks in the air");
                if (config().bool("setback", !player.bedrock())) setback();
                risingAirTicks = limit / 2;
            }
            // gravity: in free fall every tick is faster downwards than the last (until terminal speed)
            if (!exemptMotion && !special && env.levitation < 0 && !env.slowFalling && airTicks > 3 && dy > -3.4) {
                if (dy >= lastDy - 0.02) noGravityTicks++;
                else noGravityTicks = Math.max(0, noGravityTicks - 2);
                int gLimit = player.bedrock() ? 16 : 8;
                if (noGravityTicks > gLimit) {
                    flag("Gravity", 1.0, String.format(Locale.ROOT, "fell without accelerating for %d ticks (dy=%.3f)", noGravityTicks, dy));
                    if (config().bool("setback", !player.bedrock())) setback();
                    noGravityTicks = gLimit / 2;
                }
            } else {
                noGravityTicks = Math.max(0, noGravityTicks - 1);
            }
        }
        if (t.onGround && risingAirTicks == 0 && noGravityTicks == 0) {
            safeX = t.x;
            safeY = t.y;
            safeZ = t.z;
            safeKnown = true;
        }
        lastDy = dy;
        lastX = t.x;
        lastY = t.y;
        lastZ = t.z;
    }

    private boolean nothingBelow(TickData t) {
        double hw = 0.3 * player.compensated().env().scale;
        var area = new dev.relaxedac.bukkit.engine.math.Box(t.x - hw, t.y - 0.0625, t.z - hw, t.x + hw, t.y, t.z + hw);
        var w = player.collisionWorld().context(t.y, false, player.compensated().env().leatherBoots, 0);
        w.touchedUnloaded = false;
        boolean free = w.noCollision(area);
        return free && !w.touchedUnloaded;
    }

    /** Pending block changes or entities (boats) near the feet make the claim unverifiable. */
    private boolean nothingBelowIsUncertain(TickData t) {
        if (player.world().hasPending()) return true;
        double hw = 0.3 * player.compensated().env().scale;
        var area = new dev.relaxedac.bukkit.engine.math.Box(t.x - hw - 1, t.y - 2, t.z - hw - 1, t.x + hw + 1, t.y + 1, t.z + hw + 1);
        for (var e : player.entities().all()) if (e.collidable && e.possibleBox().intersects(area)) return true;
        return nearClimbableOrFluidAt(t.x, t.y, t.z);
    }

    private double gapBelow(TickData t) {
        for (int i = 1; i <= 64; i++) {
            int s = player.world().state((int) Math.floor(t.x), (int) Math.floor(t.y) - i, (int) Math.floor(t.z));
            if (s >= 0 && !player.plugin().blockTable().has(s, dev.relaxedac.bukkit.engine.block.BlockTable.F_AIR)) return i - (t.y - Math.floor(t.y));
        }
        return 64;
    }

    private void setback() {
        if (safeKnown) player.movement().requestSetbackTo(safeX, safeY, safeZ);
        else player.movement().requestSetback();
    }

    private boolean nearClimbableOrFluid() {
        return nearClimbableOrFluidAt(lastX, lastY, lastZ);
    }

    private boolean nearClimbableOrFluidAt(double px, double py, double pz) {
        var w = player.world();
        int bx = (int) Math.floor(px), by = (int) Math.floor(py), bz = (int) Math.floor(pz);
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
        noGravityTicks = 0;
    }
}
