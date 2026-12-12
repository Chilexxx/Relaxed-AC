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
    private int waterGround;
    /** Per tick: 0 = rewrite the movement packet's onGround to false (impossible ground claim), -1 = keep. */
    public int groundOverride = -1;

    // ---- Bedrock motion model (see bedrockModel) ----
    private double prevMx, prevMz, prevDy, prevDy2;
    /** Horizontal speed carried into the next tick: what was moved, but never more than physics allowed (plus float slack). */
    private double prevCarry;
    private boolean prevKnown, prevSupported;
    /** The last tick began just above the ground and moved like one in the air: it keeps the drag of the air. */
    private boolean prevAirborne;
    /** Bedrock: how much the player was lifted in the air, by nothing. */
    private double lift;
    private int lastSlowFall = -1000;
    private final EvenBursts bursts = new EvenBursts();
    private double advantage;
    private int safeTick, lastSpeedTick = -1000;

    /** A player who is ahead of what their legs allow goes back to where that began, not to their last step. */
    private boolean keepSafe(TickData t) {
        return player.bedrock() && safeKnown && advantage > 0.05 && player.clientTicks() - safeTick < 60
                && Math.hypot(t.x - safeX, t.z - safeZ) < 16 && Math.abs(t.y - safeY) < 8;
    }
    private double airStartY = Double.NaN;
    private int bedrockSkip;
    /** Bedrock: from the client's own take-off with an elytra until it stands on something or is in water. */
    private boolean gliding;
    private int glideEndTick = -1000;
    private int glideHover;

    public LenientMovementCheck(RacPlayer p) {
        super(p, "envelope", "movement");
    }

    public void onTick(TickData t) {
        groundOverride = -1;
        if (player.bedrock()) knockback(t);
        // A tick without a position (only turning, or a status packet) moves nothing: the air counters carry on,
        // else a fly cheat that sends a rotation every few ticks would never reach the limits.
        // The Bedrock speed model needs consecutive positions though: after a gap it starts over, as before.
        if (!t.hasPos && active() && !player.exempt() && player.vehicleId() < 0 && !player.dead()) {
            prevKnown = false;
            return;
        }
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
        if (player.bedrock() && bursts.move(System.nanoTime()) && !allowed("FakeLag")) {
            flag("FakeLag", 1.5, "Bedrock: all moves keep arriving in equal bursts at equal times");
            if (config().bool("bedrock-setback", true)) setback();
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
        if (dy > maxUp && player.movement().landedOnTeleport(t.x, t.y, t.z)) {
            reset(t); // a short teleport up, arriving late (at its target, or one tick of motion from it)
            return;
        }
        boolean exemptMotion = player.recentlyKnockedBack() || player.movement().body.fallFlying
                || player.fireworkBoosts() > 0 || env.riptideStrength > 0;
        if (player.bedrock()) exemptMotion |= bedrockGlide(t, dx, dy, dz, env);
        if (player.bedrock()) bedrockModel(t, dx, dy, dz, h, env, exemptMotion);
        if (!exemptMotion && h > maxH) {
            if (flag("Speed", Math.min(5, (h - maxH) * 4 + 1), String.format(Locale.ROOT, "moved %.2f b/t (max %.2f)", h, maxH)) && (config().bool("setback", !player.bedrock()))) setback(); // alert-only settings and allowances hold
        }
        if (!exemptMotion && dy > maxUp && env.levitation < 0) {
            if (flag("Vertical", Math.min(5, (dy - maxUp) * 4 + 1), String.format(Locale.ROOT, "rose %.2f blocks in a tick", dy)) && (config().bool("setback", !player.bedrock()))) setback(); // alert-only settings and allowances hold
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
        // Jesus: standing on a fluid surface, with no block, boat or other entity to stand on
        if (t.onGround && !player.world().hasPending() && fluidBelow(t) && nothingBelow(t) && !entityBelow(t)) {
            if (++waterGround >= (player.bedrock() ? 10 : 5)) {
                boolean sb = flag("Jesus", 1.0, String.format(Locale.ROOT, "stood on a fluid surface for %d ticks", waterGround));
                groundOverride = 0;
                if (sb && (config().bool("setback", !player.bedrock()) || player.bedrock() && config().bool("bedrock-setback", true))) setback();
                waterGround = 5;
            }
        } else {
            waterGround = 0;
        }
        // sustained flight: rising or hovering in the air without anything that allows it
        // (Geyser does not always pass on that a Bedrock player stands: a block under the feet is no flight)
        boolean ground = t.onGround && fakeGround == 0 || player.bedrock() && !nothingBelow(t);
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
                if (flag("Fly", 1.0, "hovered/rose for " + risingAirTicks + " ticks in the air") && (config().bool("setback", !player.bedrock()))) setback(); // alert-only settings and allowances hold
                risingAirTicks = limit / 2;
            }
            // gravity: in free fall every tick is faster downwards than the last (until terminal speed)
            if (!exemptMotion && !special && env.levitation < 0 && !env.slowFalling && airTicks > 3 && dy > -3.4) {
                if (dy >= lastDy - 0.02) noGravityTicks++;
                else noGravityTicks = Math.max(0, noGravityTicks - 2);
                int gLimit = player.bedrock() ? 16 : 8;
                if (noGravityTicks > gLimit) {
                    if (flag("Gravity", 1.0, String.format(Locale.ROOT, "fell without accelerating for %d ticks (dy=%.3f)", noGravityTicks, dy)) && (config().bool("setback", !player.bedrock()))) setback(); // alert-only settings and allowances hold
                    noGravityTicks = gLimit / 2;
                }
            } else {
                noGravityTicks = Math.max(0, noGravityTicks - 1);
            }
        }
        if (t.onGround && risingAirTicks == 0 && noGravityTicks == 0 && !keepSafe(t)) {
            safeX = t.x;
            safeY = t.y;
            safeZ = t.z;
            safeKnown = true;
            safeTick = player.clientTicks();
        }
        lastDy = dy;
        lastX = t.x;
        lastY = t.y;
        lastZ = t.z;
    }

    /**
     * Whether this tick's movement is (or still carries the speed of) a glide. The server's gliding flag is not
     * enough: it ends and starts again behind the client's back, for instance when the client asks twice.
     */
    private boolean bedrockGlide(TickData t, double dx, double dy, double dz, PlayerEnv env) {
        boolean elytra = !player.snapshot().fresh() || player.snapshot().canGlide() || player.glideUnsure();
        if ((t.startFallFlying || player.movement().body.fallFlying) && elytra) {
            if (!gliding) glideHover = 0;
            gliding = true;
        }
        if (!gliding) return player.clientTicks() - glideEndTick < 40;
        if (!elytra || t.onGround && !nothingBelow(t) || fluidBelow(t)) {
            gliding = false;
            glideEndTick = player.clientTicks();
            return true;
        }
        // wings never hold anybody in place: without speed there is no lift
        if (Math.abs(dy) < 0.02 && dx * dx + dz * dz < 0.0025 && env.levitation < 0 && !nearClimbableOrFluid() && !entityBelow(t)) {
            if (++glideHover > 30) {
                glideHover = 15;
                if (flag("Fly", 1.0, "hung still in the air with an elytra") && config().bool("bedrock-setback", true)) setback();
            }
        } else {
            glideHover = Math.max(0, glideHover - 1);
        }
        return true;
    }

    /**
     * Bedrock players: Geyser forwards the position the Bedrock client computed, so 1:1 prediction is out, but
     * vanilla physics still bound every tick. From the movement of the previous tick (the client's velocity
     * after collisions), this tick can add at most one tick of the strongest input: ground acceleration on
     * the most slippery block under the player, or air acceleration, plus a sprint-jump boost when a jump was
     * possible. Anything beyond that, with a margin, is advantage; it adds up and only a sustained sum is
     * flagged, so rounding, Geyser's collision corrections and Bedrock's own small physics differences
     * never are. Vertically, no jump goes higher than the jump strength allows.
     */
    private double hoverY = Double.NaN;
    private int levelTicks;

    /** Something solid right above the head (of a player who stands, crouches or swims). */
    private boolean ceiling(TickData t, PlayerEnv env) {
        double hw = 0.3 * env.scale;
        return !player.collisionWorld().context(t.y, false, false, 0)
                .noCollision(new dev.relaxedac.bukkit.engine.math.Box(t.x - hw, t.y + 0.5, t.z - hw, t.x + hw, t.y + 2, t.z + hw));
    }

    private int hoverTicks;

    /** Feet that stay at one height above the water, with nothing but the water below them. */
    private void walkOnWater(TickData t, PlayerEnv env, boolean supported, int now) {
        var table = player.plugin().blockTable();
        int water = dev.relaxedac.bukkit.engine.block.BlockTable.F_WATER | dev.relaxedac.bukkit.engine.block.BlockTable.F_LAVA;
        int bx = (int) Math.floor(t.x), bz = (int) Math.floor(t.z), feet = (int) Math.floor(t.y);
        int at = player.world().state(bx, feet, bz), under = player.world().state(bx, feet - 1, bz), over = player.world().state(bx, feet + 1, bz);
        boolean above = at >= 0 && over >= 0 && !table.has(over, water)
                && (table.has(at, water) ? t.y - feet >= 0.75 : under >= 0 && table.has(under, water) && t.y - feet < 0.3);
        String tp = player.plugin().traceMovementPrefix;
        if (tp != null && player.name.startsWith(tp) && (above || at >= 0 && table.has(at, water))) {
            player.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-water] %s t=%d y=%.4f dy=%.4f above=%b supported=%b free=%b entity=%b n=%d",
                    player.name, now, t.y, t.y - lastY, above, supported, nothingBelow(t), entityBelow(t), hoverTicks));
        }
        // in the water one sinks, bobs or swims the way one looks: walking on at exactly one height is none of these
        // (a swimmer at the surface is held at one height by the game itself: only with water above as well)
        if (at >= 0 && table.has(at, water) && over >= 0 && table.has(over, water) && !supported && Math.abs(t.y - lastY) < 5.0E-4 && Math.hypot(t.x - lastX, t.z - lastZ) > 0.1
                && Math.abs(player.movement().pitch) > 2 && env.levitation < 0 && !gliding && nothingBelow(t) && !entityBelow(t) && !ceiling(t, env)) {
            if (++levelTicks >= 15 && !allowed("Jesus")) {
                levelTicks = 8;
                flag("Jesus", 1.5, "Bedrock: walks through the water at exactly one height");
                if (config().bool("bedrock-setback", true)) setback();
            }
        } else {
            levelTicks = 0;
        }
        if (!above || supported || !nothingBelow(t) || player.recentPlaces.standsOn(t.x, t.y, t.z, 0.3 * env.scale, now) || entityBelow(t)
                || env.levitation >= 0 || gliding || player.movement().body.fallFlying) {
            hoverTicks = 0;
            hoverY = Double.NaN;
            return;
        }
        if (!(Math.abs(t.y - hoverY) < 0.07)) {
            hoverY = t.y;
            hoverTicks = 0;
        } else if (++hoverTicks >= 12 && !allowed("Jesus")) {
            hoverTicks = 6;
            flag("Jesus", 1.5, "Bedrock: stays on top of the water with nothing to stand on");
            if (config().bool("bedrock-setback", true)) setback();
        }
    }

    private int knockTick = -1000, knockWait = -1, lastLiftTick = -1000, knocksIgnored;

    /** The client has got a knockback that throws it upwards. */
    public void knocked(double up) {
        if (up < 0.2 || knockWait >= 0 || !has || !prevSupported || !prevKnown || gliding || player.vehicleId() >= 0 || player.dead()) return;
        double hw = 0.3 * player.compensated().env().scale;
        var head = new dev.relaxedac.bukkit.engine.math.Box(lastX - hw, lastY + 0.5, lastZ - hw, lastX + hw, lastY + 2.4, lastZ + hw);
        if (!plainAround(lastX, lastY, lastZ) || !player.collisionWorld().context(lastY, false, false, 0).noCollision(head)) return;
        knockTick = player.clientTicks();
        knockWait = 30; // the answer can come from Geyser itself, long before the game has it
    }

    private void knockback(TickData t) {
        if (t.hasPos && has && t.y - lastY > 0.1) lastLiftTick = player.clientTicks();
        if (knockWait < 0) return;
        if (player.movement().hasPendingTeleport() || player.movement().ticksSinceTeleport() < 40 || player.dead() || player.vehicleId() >= 0) {
            knockWait = -1;
        } else if (lastLiftTick >= knockTick - 10) {
            knockWait = -1;
            knocksIgnored = Math.max(0, knocksIgnored - 1);
        } else if (player.clientTicks() - knockTick > knockWait) {
            knockWait = -1;
            if (++knocksIgnored >= 3 && !allowed("Velocity")) {
                knocksIgnored = 2;
                flag("Velocity", 1.5, "Bedrock: was not moved by the last hits it took");
            }
        }
    }

    private int lastSprintTick = -1000, lastUprightTick;

    private void bedrockModel(TickData t, double dx, double dy, double dz, double h, PlayerEnv env, boolean exemptMotion) {
        PlayerEnv maybe = player.compensated().maybeEnv(player.compensated().uncertain());
        boolean special = !plainAround(lastX, lastY, lastZ) || !plainAround(t.x, t.y, t.z);
        double half = 0.3 * env.scale;
        int now = player.clientTicks();
        if (player.movement().sprinting || player.movement().kSprint) lastSprintTick = now;
        if (!player.movement().kShift) lastUprightTick = now;
        // Entity#move resolves the fall before the steps sideways: a player who came down on the last bit of a block
        // (or walked off it) was on the ground for this tick although nothing is below where that move ended.
        boolean edge = prevKnown && prevDy <= 0;
        double edgeX = lastX - prevMx, edgeZ = lastZ - prevMz;
        boolean supported = !nothingBelowAt(lastX, lastY, lastZ) || edge && !nothingBelowAt(edgeX, lastY, edgeZ)
                || player.recentPlaces.standsOn(lastX, lastY, lastZ, half, now)
                || edge && player.recentPlaces.standsOn(edgeX, lastY, edgeZ, half, now);
        // a hair above the ground (a jump that ends on a block placed under it): still in the air for this tick
        boolean touching = supported && (!nothingBelowAt(lastX, lastY, lastZ, 0.001) || edge && !nothingBelowAt(edgeX, lastY, edgeZ, 0.001)
                || player.recentPlaces.under(lastX, lastY, lastZ, half, now, 0.001)
                || edge && player.recentPlaces.under(edgeX, lastY, edgeZ, half, now, 0.001));
        walkOnWater(t, env, supported, now);
        if (exemptMotion || special || env.slowFalling && dy > 0 || env.levitation >= 0 || player.movement().body.fallFlying
                || pushedByEntities(t) || bedrockSkip > 0) {
            if (bedrockSkip > 0) bedrockSkip--;
            if (exemptMotion || special) bedrockSkip = Math.max(bedrockSkip, exemptMotion ? 40 : 10);
            prevMx = dx;
            prevMz = dz;
            prevCarry = h;
            prevDy2 = prevDy;
            prevDy = dy;
            prevKnown = true;
            prevSupported = supported;
            prevAirborne = supported && !touching;
            airStartY = Double.NaN;
            advantage = Math.max(0, advantage - 0.01);
            return;
        }
        // how fast these legs go: walking and crouching only count once they lasted a second, the server hears of them late
        boolean sprints = now - lastSprintTick < 20, crouches = now - lastUprightTick >= 20;
        double speed = Math.max(env.speed(sprints), maybe != null ? maybe.speed(sprints) : 0);
        if (crouches) speed *= Math.min(1, Math.max(env.sneakingSpeed, maybe != null ? maybe.sneakingSpeed : 0));
        double fMax = 0.6, fMin = 0.6;
        double hw = 0.3 * env.scale;
        var table = player.plugin().blockTable();
        for (int c = 0; c < 4; c++) {
            int bx = (int) Math.floor(lastX + ((c & 1) == 0 ? -hw : hw)), bz = (int) Math.floor(lastZ + ((c & 2) == 0 ? -hw : hw));
            for (int yy = 1; yy <= 2; yy++) {
                int st = player.world().state(bx, (int) Math.floor(lastY - 0.5) - (yy - 1), bz);
                if (st < 0) { fMax = 0.989; fMin = Math.min(fMin, 0.5); continue; }
                if (table.has(st, dev.relaxedac.bukkit.engine.block.BlockTable.F_AIR)) continue;
                float f = table.friction(st);
                fMax = Math.max(fMax, f);
                fMin = Math.min(fMin, f);
            }
        }
        // Vanilla order (LivingEntity#aiStep, #travel): the friction of a tick is chosen by whether the player
        // was on the ground when that tick began, and multiplies the velocity after its move; then the next
        // tick adds a jump (0.2 along the facing when sprinting) and the input's acceleration, both again by
        // whether it began on the ground. So the previous tick's start decides the drag, this tick's start
        // (the previous position) the acceleration. When a start is not certain (rising past a ledge, nothing
        // below), both branches are allowed.
        // A boost added every tick must not become momentum the next tick is allowed to keep
        double v = prevKnown ? prevCarry : h;
        double inertia = 0;
        if (prevSupported) inertia = Math.max(fMin, fMax) * 0.91;
        if (!prevSupported || prevAirborne || prevDy2 > 1.0E-3) inertia = Math.max(inertia, 0.91);
        boolean groundPossible = supported;
        boolean airPossible = !touching || prevDy > 1.0E-3;
        double accel = 0;
        if (groundPossible) {
            for (double f : new double[]{fMin, 0.6, fMax}) accel = Math.max(accel, speed * (f > 0.6 ? 0.21600002 / (f * f * f) : 1.0));
            if (dy > 1.0E-3 && sprints) accel += 0.2;
        }
        if (airPossible) accel = Math.max(accel, sprints ? 0.026 : 0.02);
        double bound = v * inertia + accel;
        double margin = config().num("bedrock-speed-margin", 1.02);
        double excess = h - (bound * margin + config().num("bedrock-speed-slack", 0.005));
        if (!prevKnown) excess = 0;
        String tp = player.plugin().traceMovementPrefix;
        if (tp != null && (player.name.startsWith(tp) || player.name.startsWith("." + tp))) {
            player.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[trace-be] %s t=%d pos=(%.4f,%.4f,%.4f) d=(%.4f,%.4f,%.4f) h=%.4f v=%.4f in=%.3f g=%b a=%b bound=%.4f f=%.2f-%.2f spd=%.4f adv=%.3f%s%s",
                    player.name, player.clientTicks(), t.x, t.y, t.z, dx, dy, dz, h, v, inertia, groundPossible, airPossible, bound, fMin, fMax, speed, advantage, sprints ? " sprint" : "", crouches ? " crouch" : ""));
        }
        if (excess > 0) {
            advantage += excess;
        } else {
            advantage = Math.max(0, advantage - (supported ? 0.005 : 0.001));
        }
        double limit = config().num("bedrock-speed-buffer", 0.3);
        // caught moments ago: no second run-up
        boolean again = player.clientTicks() - lastSpeedTick < 200;
        if (again) limit /= 3;
        if (advantage > limit && !allowed("Speed")) {
            flag("Speed", Math.min(5, advantage * 3), String.format(Locale.ROOT, "Bedrock: %.3f b/t, physics allow %.3f (advantage %.2f blocks)", h, bound, advantage));
            advantage = 0;
            lastSpeedTick = player.clientTicks();
            if (config().bool("bedrock-setback", true)) setback();
        }
        // jump height: from the last block stood on, no higher than this jump strength reaches
        // gravity: with nothing below at the start and the end of a tick, a fall only gets faster, by a fixed amount
        if (env.slowFalling || maybe != null && maybe.slowFalling) lastSlowFall = now;
        if (!prevKnown || now - lastSlowFall < 40) {
            lift = 0;
        } else if (supported || !nothingBelow(t) || player.recentPlaces.standsOn(t.x, t.y, t.z, half, now) || entityBelow(t) || fluidBelow(t)) {
            lift = Math.max(0, lift - 0.02);
        } else {
            double more = dy - (prevDy - 0.08) * 0.98;
            // a fall that ends at once is a landing on a block only the client has (its placing was refused): gliding
            // is slow tick after tick
            if (dy <= 0) more = Math.min(more, 0.12);
            if (more <= 0.03) lift = Math.max(0, lift - 0.01);
            else if ((lift += more) > config().num("bedrock-lift-buffer", 0.35) && !allowed("AirJump")) {
                flag(dy > 0.3 && dy > prevDy + 0.1 ? "AirJump" : dy > 0.03 && atWall(t) ? "Spider" : dy > -0.03 ? "Fly" : "Glide", Math.min(3, more * 3 + 1), String.format(Locale.ROOT,
                        "Bedrock: moved %.2f blocks %s in the air, gravity allows %.2f", Math.abs(dy), dy > 0 ? "up" : "down", (prevDy - 0.08) * 0.98));
                lift = 0.2;
                airStartY = t.y;
                if (config().bool("bedrock-setback", true)) setback();
            }
        }
        if (supported && dy <= 0.0001) airStartY = t.y;
        else if (supported && (prevDy <= 0.0001 || prevSupported || prevDy2 <= 0.0001)) {
            // It stood on something here and jumps on at once: landed a moment ago (bridging upwards, stairs) or
            // stepped up. Still rising from a jump is no landing: a tower cheat does not get a new start.
            airStartY = lastY;
        }
        if (Double.isNaN(airStartY)) airStartY = supported ? t.y : lastY;
        int jb = Math.max(env.jumpBoost, maybe != null ? maybe.jumpBoost : -1);
        double jump = Math.max(env.jumpStrength, maybe != null ? maybe.jumpStrength : 0) + (jb >= 0 ? 0.1 * (jb + 1) : 0);
        double apex = jumpApex(jump) + config().num("bedrock-jump-slack", 0.1);
        // one tick alone can be too much: nothing but a jump or a step up starts this fast
        double start = Math.max(jump, 0.6) + config().num("bedrock-jump-slack", 0.1);
        boolean shot = prevKnown && dy > start;
        if ((t.y - airStartY > apex || shot) && !allowed("Vertical")) {
            // gravity slows a jump down with every tick, however high it goes; flying does not slow down
            boolean flying = dy >= prevDy - 0.02 && prevDy > 0.05 && !(shot && prevDy < start);
            flag(!flying ? "HighJump" : dy > 0.3 && dy > prevDy + 0.1 ? "AirJump" : atWall(t) ? "Spider" : "Fly", Math.min(5, Math.max(0, t.y - airStartY - apex) * 3 + 1), shot
                    ? String.format(Locale.ROOT, "Bedrock: went up %.2f blocks in one tick (a jump starts with %.2f)", dy, jump)
                    : String.format(Locale.ROOT, "Bedrock: rose %.2f blocks above the ground it left (jump reaches %.2f)", t.y - airStartY, apex));
            airStartY = t.y; // one flag per climb
            if (config().bool("bedrock-setback", true)) setback();
        }
        // only when it moved no faster than the air allows: the push of the ground and the drag of the air exclude each other
        prevAirborne = supported && !touching && h <= v * inertia + 0.026 + 0.003;
        prevMx = dx;
        prevMz = dz;
        prevCarry = prevKnown ? Math.min(h, bound * 1.005 + 0.002) : h;
        prevDy2 = prevDy;
        prevDy = dy;
        prevKnown = true;
        prevSupported = supported;
    }

    /** Highest point above the take-off of a jump with this initial velocity (vanilla gravity and drag). */
    private static double jumpApex(double vy) {
        double y = 0, best = 0;
        for (int i = 0; i < 60 && vy > 0; i++) {
            y += vy;
            best = Math.max(best, y);
            vy = (vy - 0.08) * 0.98;
        }
        return Math.max(best, 0.6); // a step up is as high as a jump without boost can get anyway
    }

    /**
     * Nothing around that moves a player differently from plain ground and air: no fluid, climbable, web,
     * powder snow, honey, scaffolding, bubble column or bouncy block (slime, bed), and every block loaded.
     */
    private boolean plainAround(double px, double py, double pz) {
        var w = player.world();
        var table = player.plugin().blockTable();
        int bx = (int) Math.floor(px), by = (int) Math.floor(py), bz = (int) Math.floor(pz);
        for (int x = bx - 1; x <= bx + 1; x++) for (int y = by - 2; y <= by + 2; y++) for (int z = bz - 1; z <= bz + 1; z++) {
            int s = w.state(x, y, z);
            if (s < 0) return false;
            int f = table.flags(s);
            if ((f & (dev.relaxedac.bukkit.engine.block.BlockTable.F_CLIMBABLE | dev.relaxedac.bukkit.engine.block.BlockTable.F_WATER
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_LAVA | dev.relaxedac.bukkit.engine.block.BlockTable.F_BUBBLE_COLUMN
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_SCAFFOLDING | dev.relaxedac.bukkit.engine.block.BlockTable.F_COBWEB
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_POWDER_SNOW | dev.relaxedac.bukkit.engine.block.BlockTable.F_HONEY
                    | dev.relaxedac.bukkit.engine.block.BlockTable.F_SLIME | dev.relaxedac.bukkit.engine.block.BlockTable.F_UNCERTAIN_SHAPE)) != 0) return false;
            if (table.bounce(s) > 0) return false;
        }
        return true;
    }

    private boolean nothingBelowAt(double x, double y, double z) {
        return nothingBelowAt(x, y, z, 0.0625);
    }

    private boolean nothingBelowAt(double x, double y, double z, double depth) {
        double hw = 0.3 * player.compensated().env().scale;
        var area = new dev.relaxedac.bukkit.engine.math.Box(x - hw, y - depth, z - hw, x + hw, y, z + hw);
        var w = player.collisionWorld().context(y, false, player.compensated().env().leatherBoots, 0);
        w.touchedUnloaded = false;
        boolean free = w.noCollision(area);
        return free && !w.touchedUnloaded;
    }

    /** Mobs and players push each other apart: a little speed the physics above do not include. */
    private boolean pushedByEntities(TickData t) {
        var area = new dev.relaxedac.bukkit.engine.math.Box(t.x - 1.0, t.y - 0.5, t.z - 1.0, t.x + 1.0, t.y + 2.3, t.z + 1.0);
        for (var e : player.entities().all()) if (e.living && e.possibleBox().intersects(area)) return true;
        return false;
    }

    /** The block just below the feet (or the one the feet are in) is a fluid. */
    private boolean fluidBelow(TickData t) {
        var table = player.plugin().blockTable();
        int bx = (int) Math.floor(t.x), bz = (int) Math.floor(t.z);
        for (int y : new int[]{(int) Math.floor(t.y - 0.05), (int) Math.floor(t.y)}) {
            int s = player.world().state(bx, y, bz);
            if (s >= 0 && table.has(s, dev.relaxedac.bukkit.engine.block.BlockTable.F_WATER | dev.relaxedac.bukkit.engine.block.BlockTable.F_LAVA)) return true;
        }
        return false;
    }

    private boolean entityBelow(TickData t) {
        var area = new dev.relaxedac.bukkit.engine.math.Box(t.x - 1.5, t.y - 2, t.z - 1.5, t.x + 1.5, t.y + 1, t.z + 1.5);
        for (var e : player.entities().all()) if (e.possibleBox().intersects(area)) return true;
        return false;
    }

    /** Pressed against the side of something, above the feet. */
    private boolean atWall(TickData t) {
        double hw = 0.3 * player.compensated().env().scale + 0.05;
        var w = player.collisionWorld().context(t.y, false, player.compensated().env().leatherBoots, 0);
        return !w.noCollision(new dev.relaxedac.bukkit.engine.math.Box(t.x - hw, t.y - 0.5, t.z - hw, t.x + hw, t.y + 1.7, t.z + hw));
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
        if (player.bedrock() && player.recentPlaces.under(t.x, t.y, t.z, hw, player.clientTicks())) return true;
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
        prevKnown = false;
        airStartY = Double.NaN;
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
