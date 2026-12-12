package dev.relaxedac.bukkit.check.combat;

import dev.relaxedac.bukkit.check.CheckManager;
import dev.relaxedac.bukkit.check.SimpleCheck;
import dev.relaxedac.bukkit.check.world.WorldChecks;
import dev.relaxedac.bukkit.compensation.EntityTracker;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.player.Pose;
import dev.relaxedac.bukkit.nms.VanillaData;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;
import java.util.Optional;

/**
 * Combat, validated exactly like the client's crosshair pick ({@code LocalPlayer#pick}): the ray from
 * the eye (position at the end of the previous tick) along the rotation of this tick must hit a hitbox
 * the client could have seen for that entity (union over interpolation and in-flight movement), closer
 * than any block outline and within the interaction range. Plus the impossible-action rules: no swing,
 * two targets in one tick, attacking yourself, attacking while using an item or with a screen open.
 */
public final class CombatChecks {
    private final RacPlayer p;
    public final SimpleCheck reach, hitbox, wallHit, multiAura, noSwing, badAttack;

    private double eyeX, eyeY, eyeZ;
    private boolean eyeKnown;
    private boolean swung;
    /** Set during a tick when its attack packets must not reach the server. */
    public boolean cancelAttacks;
    private int auraUntil;
    private final ClickRate clickRate = new ClickRate();
    private long lastAttackMillis;

    public CombatChecks(RacPlayer p, CheckManager m) {
        this.p = p;
        reach = m.add(new SimpleCheck(p, "reach", "combat"));
        hitbox = m.add(new SimpleCheck(p, "hitbox", "combat"));
        wallHit = m.add(new SimpleCheck(p, "wallhit", "combat"));
        multiAura = m.add(new SimpleCheck(p, "multiaura", "combat"));
        noSwing = m.add(new SimpleCheck(p, "noswing", "combat"));
        badAttack = m.add(new SimpleCheck(p, "badattack", "combat"));
    }

    public long lastAttackMillis() { return lastAttackMillis; }

    public void beforeTick() {
        eyeKnown = p.movement().initialized;
        eyeX = p.movement().lastX;
        eyeZ = p.movement().lastZ;
        eyeY = p.movement().lastY + p.movement().body.pose.eye((float) p.compensated().env().scale);
        swung = false;
        cancelAttacks = false;
        lastYaw = p.movement().yaw;
        lastPitch = p.movement().pitch;
    }

    /** A teleport was accepted in this tick: the client attacks from the new position. */
    public void onTeleported() {
        eyeKnown = p.movement().initialized;
        eyeX = p.movement().lastX;
        eyeZ = p.movement().lastZ;
        eyeY = p.movement().lastY + p.movement().body.pose.eye((float) p.compensated().env().scale);
    }

    /** Returns false to drop the attack packet. */
    public boolean onAttack(int id, TickData tick) {
        lastAttackMillis = System.currentTimeMillis();
        if (!tick.attacked.contains(id)) tick.attacked.add(id);
        if (!p.checks().inventory.action("attacking")) return false;
        if (id == p.entityId()) {
            badAttack.flag("Self", 1.0, "attacked itself");
            return false;
        }
        if (p.compensated().env().spectator) {
            badAttack.flag("Spectator", 1.0, "attack packet in spectator mode");
            return false;
        }
        if (p.dead() || p.sleeping()) {
            badAttack.flag("State", 1.0, p.dead() ? "attacked while dead" : "attacked while sleeping");
            return false;
        }
        if (p.movement().certainlyUsing() && p.strictMovement()) {
            badAttack.flag("Using", 1.0, "attacked while using an item");
            return false;
        }
        if (p.heldCertainly(VanillaData.ItemInfo::piercing)) {
            badAttack.flag("Spear", 1.0, "attack packet while holding a spear (vanilla stabs)");
            return false;
        }
        if (p.bedrock() && p.traced()) p.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-rate] %s t=%d ms=%.1f", p.name, p.clientTicks(), System.nanoTime() / 1.0E6));
        if (p.bedrock() && clickRate.hitAt(System.nanoTime() / 1.0E6)) {
            multiAura.flag("AutoClicker", 1.0, "Bedrock: one hit on nearly every tick, never two (20 a second)");
            auraUntil = p.clientTicks() + 40;
        }
        if (p.bedrock()) {
            // A Bedrock touch screen can tap two mobs within one tick; three is no hand.
            if (tick.attacked.size() >= (int) multiAura.config().num("bedrock-targets", 3)
                    && multiAura.flag("Bedrock", 1.0, tick.attacked.size() + " different targets in one tick (Bedrock)")) {
                auraUntil = p.clientTicks() + 40; // none of its hits count, nor those of the next two seconds
            }
            if (p.clientTicks() < auraUntil && multiAura.stopsBedrock("Bedrock")) {
                cancelAttacks = true; // the first ones of this tick as well
                return false;
            }
        } else if (tick.attacked.size() > 1 && p.tickEndMode()) {
            // (a client without tick ends can bundle several real ticks into one of ours: not judged per tick)
            multiAura.flag("Targets", 1.0, tick.attacked.size() + " different targets in one tick");
            return false;
        }
        p.cortex().onAttack(id);
        return true;
    }

    public boolean onInteract(ServerboundInteractPacket it, TickData tick) {
        if (!p.checks().inventory.action("interacting with an entity")) return false;
        if (it.entityId() == p.entityId()) {
            badAttack.flag("Self", 1.0, "interacted with itself");
            return false;
        }
        tick.interacted = it.entityId();
        tick.interactLocation = it.location();
        EntityTracker.Tracked t = p.entities().get(it.entityId());
        // the point is measured against 26.2's hitboxes: older clients (via a translator) have other sizes
        if (t != null && p.strictMovement()) {
            Vec3 l = it.location();
            // the point is given from the entity's place: a frame's or painting's is the middle of its box, a
            // leash knot's the middle of its foot, any other the place the server sent
            float[] c = t.cover;
            boolean outside;
            if (t.shapeByBlock) {
                double hx = (c[3] - c[0]) / 2.0 + 0.01, hy = (c[4] - c[1]) + 0.01, hz = (c[5] - c[2]) / 2.0 + 0.01;
                outside = Math.abs(l.x) > hx || Math.abs(l.z) > hz || Math.abs(l.y) > hy;
            } else {
                outside = l.x < c[0] - 0.01 || l.x > c[3] + 0.01 || l.z < c[2] - 0.01 || l.z > c[5] + 0.01
                        || l.y < c[1] - 0.01 || l.y > c[4] + 0.01;
            }
            if (outside) {
                badAttack.flag("InteractPoint", 1.0, String.format(Locale.ROOT,
                        "clicked %.2f,%.2f,%.2f outside a %.2fx%.2f %s", l.x, l.y, l.z, t.width, t.height, t.type));
                return false;
            }
        }
        return true;
    }

    public void onSwing() {
        swung = true;
        lastSwing = p.clientTicks();
        silentHits = 0;
        p.cortex().onSwing();
    }

    public void afterTick(TickData t) {
        if (!t.attacked.isEmpty() && !swung && p.tickEndMode() && p.strictMovement()) {
            noSwing.flag("Attack", 1.0, "attacked without swinging");
        }
        // the swing may come a little before or after the hit: only many hits without any are none
        if (p.bedrock() && !t.attacked.isEmpty() && p.clientTicks() - lastSwing > 20 && ++silentHits >= 10) {
            silentHits = 5;
            noSwing.flag("Bedrock", 1.0, "Bedrock: keeps hitting without moving the arm");
        }
        if (!eyeKnown) return;
        for (int i = 0; i < t.attacked.size(); i++) verify(t.attacked.getInt(i), "attack", true);
        if (t.interacted >= 0) verify(t.interacted, "interact", false);
    }

    /**
     * An Ender dragon's head, neck, body, tail and wings are placed by the client around the dragon, up to
     * this far from its centre.
     */
    private static final double DRAGON_REACH = 16.0;
    private static final double PISTON_SHOVE = 1.1;

    private void verify(int id, String what, boolean attack) {
        EntityTracker.Tracked e = p.entities().get(id);
        boolean dragonPart = false;
        if (e == null && (e = p.entities().partOwner(id)) != null) dragonPart = true;
        if (e == null) {
            if (p.entitiesReliable()) badAttack.buffered(1.0, 1.5, "UnknownTarget", 1.0, what + " entity " + id + " the client does not have");
            return;
        }
        PlayerEnv env = p.compensated().env();
        PlayerEnv maybe = p.compensated().maybeEnv(p.compensated().uncertain());
        double entityRange = env.entityInteractionRange, blockRange = env.blockInteractionRange;
        if (maybe != null) {
            entityRange = Math.max(entityRange, maybe.entityInteractionRange);
            blockRange = Math.max(blockRange, maybe.blockInteractionRange);
        }
        VanillaData.ItemInfo held = p.snapshot().slot(p.heldSlot());
        AttackRange custom = attack ? held.attackRange() : null;
        // the hand may hold something else for the client (a spear just picked up or just swapped away)
        boolean[] handMixed = {false};
        AttackRange[] longest = {custom};
        if (attack) {
            AttackRange first = custom;
            p.handOptions(p.heldSlot(), o -> {
                AttackRange a = o.attackRange();
                if (!java.util.Objects.equals(a, first)) handMixed[0] = true;
                if (a != null && (longest[0] == null || a.maxReach() > longest[0].maxReach())) longest[0] = a;
            });
            custom = longest[0];
        }
        if (p.bedrock()) {
            verifyBedrock(e, id, what, attack, entityRange, custom, env);
            return;
        }
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        Vec3 look = WorldChecks.lookVector(yaw, pitch);
        double maxDist = Math.max(blockRange, entityRange);
        if (custom != null) maxDist = Math.max(maxDist, Math.max(custom.maxReach(), custom.maxCreativeReach()) + custom.hitboxMargin());

        float sc = (float) p.compensated().env().scale; // the scale attribute scales the eye height too
        double[] eyes = p.strictMovement() ? new double[]{eyeY}
                : new double[]{p.movement().lastY + Pose.STANDING.eye(sc), p.movement().lastY + Pose.CROUCHING.eye(sc), p.movement().lastY + Pose.SWIMMING.eye(sc)};
        Box pb = e.possibleBox();
        if (dragonPart) pb = pb.inflate(DRAGON_REACH);
        // The client's own piston block entities shove entities along as the piston moves, ahead of (and
        // between) the positions the server sends: up to a block along the piston's axis.
        int pistonAxes = p.pistonAxesForEntity(pb.inflate(1.0));
        if (pistonAxes != 0) {
            pb = pb.inflate((pistonAxes & 1) != 0 ? PISTON_SHOVE : 0, (pistonAxes & 2) != 0 ? PISTON_SHOVE : 0, (pistonAxes & 4) != 0 ? PISTON_SHOVE : 0);
        }
        AABB box = new AABB(pb.minX(), pb.minY(), pb.minZ(), pb.maxX(), pb.maxY(), pb.maxZ());
        double bestHit = Double.MAX_VALUE;
        boolean rayHit = false, blocked = true;
        // cast well past the reachable range so "aimed at it, but too far" is told apart from "not aimed at it"
        double rayLen = Math.max(maxDist, 12.0);
        for (double ey : eyes) {
            Vec3 from = new Vec3(eyeX, ey, eyeZ);
            Vec3 to = from.add(look.x * rayLen, look.y * rayLen, look.z * rayLen);
            double d;
            if (box.contains(from)) {
                d = 0.0;
            } else {
                Optional<Vec3> hit = box.clip(from, to);
                if (hit.isEmpty()) continue;
                d = hit.get().distanceTo(from);
            }
            rayHit = true;
            bestHit = Math.min(bestHit, d);
            if (!blockedBefore(from, look, d, maxDist)) blocked = false;
        }
        double closest = Math.sqrt(minEyeDistanceSqr(pb, eyes));
        String tracePrefix = p.plugin().traceMovementPrefix;
        if (tracePrefix != null && p.name.startsWith(tracePrefix)) {
            p.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[trace-hit] %s t=%d %s %s#%d eye=(%.4f,%.4f,%.4f) yaw=%.3f pitch=%.3f box=(%.4f,%.4f,%.4f)-(%.4f,%.4f,%.4f) at=(%.4f,%.4f,%.4f) lerp=%d ray=%s dist=%.4f closest=%.4f",
                    p.name, p.clientTicks(), what, e.type, id, eyeX, eyeY, eyeZ, yaw, pitch, pb.minX(), pb.minY(), pb.minZ(), pb.maxX(), pb.maxY(), pb.maxZ(),
                    e.x, e.y, e.z, e.lerpTicks, rayHit, rayHit ? bestHit : -1.0, closest));
        }
        if (!rayHit) {
            // the client could not have been pointing at any position of this entity
            if (hitbox.buffered(1.0, p.strictMovement() ? 1.0 : 3.0, "Ray", 1.0, String.format(Locale.ROOT,
                    "%s %s not under the crosshair (%.2f blocks away)", what, e.type, closest)) && attack) cancelAttacks = true;
            // the flag waits for a second miss; a native client clearly off the target does not get the hit meanwhile
            if (attack && p.strictMovement() && closest > 0.25) cancelAttacks = true;
            p.cortex().onAimMiss(id, closest);
            return;
        }
        double limit = custom != null ? (env.creative ? custom.maxCreativeReach() : custom.maxReach()) + custom.hitboxMargin() : entityRange;
        if (handMixed[0]) limit = Math.max(limit, entityRange);
        if (bestHit >= limit) {
            if (reach.buffered(1.0, p.strictMovement() ? 1.0 : 2.0, "Distance", Math.min(5.0, (bestHit - limit) * 5 + 1),
                    String.format(Locale.ROOT, "%s %s at %.3f blocks (max %.2f)", what, e.type, bestHit, limit)) && attack) {
                cancelAttacks = true;
            }
            if (attack && p.strictMovement() && bestHit >= limit + 0.03) cancelAttacks = true;
            return;
        }
        if (custom != null && attack && !handMixed[0]) {
            float min = (env.creative ? custom.minCreativeReach() : custom.minReach()) - custom.hitboxMargin();
            if (bestHit < min - 1.0E-3 && closest < min - 0.05) {
                reach.flag("MinRange", 1.0, String.format(Locale.ROOT, "spear hit at %.2f (min %.2f)", bestHit, min));
                cancelAttacks = true;
            }
        }
        if (blocked && !p.world().hasPending()) {
            if (wallHit.buffered(1.0, 1.5, "Block", 1.0, what + " " + e.type + " through a block") && attack) cancelAttacks = true;
        }
    }

    /**
     * Bedrock players: a touch screen hits whatever is tapped, not what the crosshair points at, and Geyser
     * may answer our pings itself, so neither the aim nor the exact moment the client saw the entity is
     * known. What holds for every Bedrock input is distance: from any eye height a Bedrock pose has to any
     * place the entity had within the recent window (latency plus Bedrock's interpolation), the hit must be
     * within the attack range plus a margin for Bedrock's hit detection.
     */
    private float lastYaw, lastPitch;

    /** Degrees between a look and the nearest part of a box. */
    private double angleTo(Box b, double ey, float yaw, float pitch) {
        Vec3 look = WorldChecks.lookVector(yaw, pitch);
        double best = -1;
        for (int i = 0; i < 125; i++) {
            double x = b.minX() + (b.maxX() - b.minX()) * (i % 5) / 4 - eyeX, y = b.minY() + (b.maxY() - b.minY()) * (i / 5 % 5) / 4 - ey,
                    z = b.minZ() + (b.maxZ() - b.minZ()) * (i / 25) / 4 - eyeZ;
            best = Math.max(best, (x * look.x + y * look.y + z * look.z) / Math.max(1.0E-6, Math.sqrt(x * x + y * y + z * z)));
        }
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, best))));
    }

    private void verifyBedrock(EntityTracker.Tracked e, int id, String what, boolean attack, double entityRange,
                               AttackRange custom, PlayerEnv env) {
        dev.relaxedac.bukkit.config.RacConfig.CheckConfig rc = reach.config();
        long window = (long) rc.num("bedrock-window-ms", 400) + 2L * Math.min(1000, p.ping());
        Box pb = e.recentBox(window);
        double base = custom != null ? Math.max(custom.maxReach(), env.creative ? custom.maxCreativeReach() : 0) + custom.hitboxMargin() : entityRange;
        if (env.creative) base = Math.max(base, 5.0);
        double limit = base + rc.num("bedrock-margin", 0.6);
        boolean riding = p.vehicleId() >= 0;
        if (riding) {
            // the seat height, and how far the vehicle went in the time the hit took to get here
            EntityTracker.Tracked seat = p.entities().get(p.vehicleId());
            if (seat == null) return;
            Box was = seat.recentBox(window);
            limit += 1.0 + Math.hypot(Math.max(0, was.maxX() - was.minX() - seat.width), Math.max(0, was.maxZ() - was.minZ() - seat.width));
        }
        double feet = p.movement().lastY;
        float bsc = (float) p.compensated().env().scale;
        double[] eyes = {feet + 1.62 * bsc, feet + 1.54 * bsc, feet + Pose.CROUCHING.eye(bsc), feet + Pose.SWIMMING.eye(bsc)};
        double closest = Math.sqrt(minEyeDistanceSqr(pb, eyes));
        String tracePrefix = p.plugin().traceMovementPrefix;
        if (tracePrefix != null && p.name.startsWith(tracePrefix)) {
            p.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-hit] %s bedrock %s %s#%d closest=%.4f limit=%.2f window=%dms",
                    p.name, what, e.type, id, closest, limit, window));
        }
        if (attack && !riding && wallHit.active() && closest > 0.5) {
            // no line from any eye height to any part of the mob, wherever it was in that time
            if (p.world().hasPending() || anyVisible(pb, eyes)) wallHit.relax(0.25);
            else if (wallHit.buffered(1.0, 3.0, "Bedrock", 1.0, String.format(Locale.ROOT, "Bedrock: hit %s through blocks, %.1f blocks away", e.type, closest))) {
                if (wallHit.stopsBedrock("Bedrock")) cancelAttacks = true;
            }
        }
        if (attack && !riding && closest > 0.8) { // the look of a passenger turns with the vehicle
            float yaw = p.movement().yaw, pitch = p.movement().pitch;
            // the look of this tick and of the one before: a quick turn of the head is no aura
            double angle = Math.min(angleTo(pb, eyes[0], yaw, pitch), angleTo(pb, eyes[0], lastYaw, lastPitch));
            if (p.plugin().traceMovementPrefix != null && p.name.startsWith(p.plugin().traceMovementPrefix))
                p.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-aim] %s %.0f degrees, crosshair=%b", p.name, angle, p.checks().world.bedrockAim.hasCrosshair()));
            if (p.checks().world.bedrockAim.hit(angle, p.clientTicks()) && !multiAura.allowed("Aura")) {
                multiAura.flag("Aura", 1.0, String.format(Locale.ROOT, "Bedrock: keeps hitting mobs it does not look at (%s, %.0f degrees away)", e.type, angle));
                auraUntil = p.clientTicks() + 40;
                if (multiAura.stopsBedrock("Aura")) cancelAttacks = true;
            }
        }
        if (closest > limit && attack) {
            // out of reach of every place the mob was in: that hit does not count, whatever is thought of the player
            if (reach.stopsBedrock("Bedrock")) cancelAttacks = true;
            if (reach.buffered(1.0, rc.num("bedrock-buffer", 2.0), "Bedrock", Math.min(5.0, (closest - limit) * 3 + 1),
                    String.format(Locale.ROOT, "Bedrock: %s %s at %.2f blocks (max %.2f)", what, e.type, closest, limit))) {
                cancelAttacks = true;
            }
        } else if (attack) {
            reach.relax(0.05); // a little per fair hit: four fair hits no longer hide one long one
        }
    }

    /** True when a block outline is closer along the ray than the entity (the client would target the block). */
    private boolean blockedBefore(Vec3 from, Vec3 look, double entityDist, double maxDist) {
        for (int view = 0; view < 2; view++) {
            VanillaData.Ray g = new VanillaData.Ray(view == 0 ? p.world() : p.world().optimisticView(), false);
            BlockHitResult hit = VanillaData.clip(g, from.x, from.y, from.z,
                    from.x + look.x * maxDist, from.y + look.y * maxDist, from.z + look.z * maxDist);
            if (g.touchedUnloaded) return false;
            if (hit == null) return false;
            if (hit.getLocation().distanceToSqr(from) >= entityDist * entityDist) return false;
        }
        return true;
    }

    /** Whether some part of the box can be seen from one of the eye heights. */
    private boolean anyVisible(Box b, double[] eyes) {
        for (int view = 0; view < 2; view++) {
            VanillaData.Ray g = new VanillaData.Ray(view == 0 ? p.world() : p.world().optimisticView(), false);
            for (double ey : eyes) {
                for (int i = 0; i < 27; i++) {
                    double x = b.minX() + (b.maxX() - b.minX()) * (i % 3) / 2, y = b.minY() + (b.maxY() - b.minY()) * (i / 3 % 3) / 2,
                            z = b.minZ() + (b.maxZ() - b.minZ()) * (i / 9) / 2;
                    BlockHitResult hit = VanillaData.clip(g, eyeX, ey, eyeZ, x, y, z);
                    if (hit == null || g.touchedUnloaded) return true;
                }
            }
        }
        return false;
    }

    private int lastSwing, silentHits;

    private double minEyeDistanceSqr(Box b, double[] eyes) {
        double best = Double.MAX_VALUE;
        for (double ey : eyes) best = Math.min(best, b.distanceToSqr(eyeX, ey, eyeZ));
        return best;
    }

    public void everySecond() {
        reach.relax(0.25);
        hitbox.relax(0.25);
        wallHit.relax(0.25);
        badAttack.relax(0.25);
    }
}
