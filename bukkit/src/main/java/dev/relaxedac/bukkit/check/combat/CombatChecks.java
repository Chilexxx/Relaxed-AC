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
        if (p.movement().usingItem && p.movement().useUncertainTicks == 0 && p.strictMovement()) {
            badAttack.flag("Using", 1.0, "attacked while using an item");
            return false;
        }
        VanillaData.ItemInfo held = p.snapshot().slot(p.heldSlot());
        if (held.piercing() && p.snapshot().fresh()) {
            badAttack.flag("Spear", 1.0, "attack packet while holding a spear (vanilla stabs)");
            return false;
        }
        if (tick.attacked.size() > 1) {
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
        if (t != null) {
            Vec3 l = it.location();
            double hw = t.width / 2.0 + 0.01, h = t.height + 0.01;
            if (Math.abs(l.x) > hw || Math.abs(l.z) > hw || l.y < -0.01 || l.y > h) {
                badAttack.flag("InteractPoint", 1.0, String.format(Locale.ROOT,
                        "clicked %.2f,%.2f,%.2f outside a %.2fx%.2f %s", l.x, l.y, l.z, t.width, t.height, t.type));
                return false;
            }
        }
        return true;
    }

    public void onSwing() {
        swung = true;
        p.cortex().onSwing();
    }

    public void afterTick(TickData t) {
        if (!t.attacked.isEmpty() && !swung && p.tickEndMode() && p.strictMovement()) {
            noSwing.flag("Attack", 1.0, "attacked without swinging");
        }
        if (!eyeKnown) return;
        for (int i = 0; i < t.attacked.size(); i++) verify(t.attacked.getInt(i), "attack", true);
        if (t.interacted >= 0) verify(t.interacted, "interact", false);
    }

    private void verify(int id, String what, boolean attack) {
        EntityTracker.Tracked e = p.entities().get(id);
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
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        Vec3 look = WorldChecks.lookVector(yaw, pitch);
        double maxDist = Math.max(blockRange, entityRange);
        if (custom != null) maxDist = Math.max(maxDist, Math.max(custom.maxReach(), custom.maxCreativeReach()) + custom.hitboxMargin());

        double[] eyes = p.strictMovement() ? new double[]{eyeY}
                : new double[]{p.movement().lastY + Pose.STANDING.eye(1f), p.movement().lastY + Pose.CROUCHING.eye(1f), p.movement().lastY + Pose.SWIMMING.eye(1f)};
        Box pb = e.possibleBox();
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
        if (!rayHit) {
            // the client could not have been pointing at any position of this entity
            if (hitbox.buffered(1.0, p.strictMovement() ? 1.0 : 3.0, "Ray", 1.0, String.format(Locale.ROOT,
                    "%s %s not under the crosshair (%.2f blocks away)", what, e.type, closest)) && attack) cancelAttacks = true;
            p.cortex().onAimMiss(id, closest);
            return;
        }
        double limit = custom != null ? (env.creative ? custom.maxCreativeReach() : custom.maxReach()) + custom.hitboxMargin() : entityRange;
        if (bestHit >= limit) {
            if (reach.buffered(1.0, p.strictMovement() ? 1.0 : 2.0, "Distance", Math.min(5.0, (bestHit - limit) * 5 + 1),
                    String.format(Locale.ROOT, "%s %s at %.3f blocks (max %.2f)", what, e.type, bestHit, limit)) && attack) {
                cancelAttacks = true;
            }
            return;
        }
        if (custom != null && attack) {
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
