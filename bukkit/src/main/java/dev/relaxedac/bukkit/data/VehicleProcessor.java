package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.check.vehicle.VehicleCheck;
import dev.relaxedac.bukkit.compensation.EntityAllowance;
import dev.relaxedac.bukkit.compensation.EntityTracker;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.vehicle.VehicleBody;
import dev.relaxedac.bukkit.engine.vehicle.VehicleEnv;
import dev.relaxedac.bukkit.engine.vehicle.VehicleInput;
import dev.relaxedac.bukkit.engine.vehicle.VehicleKind;
import dev.relaxedac.bukkit.engine.vehicle.VehicleSimulator;
import dev.relaxedac.bukkit.nms.VanillaData;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;

/**
 * 1:1 prediction of the vehicle the player controls (boats, rafts, horses, donkeys, mules, llamas,
 * camels, pigs, striders, happy ghasts, nautiluses). Mirrors the client order: the vehicle ticks before
 * the player, with the keys of the previous tick, then the client sends Rot + MoveVehicle.
 */
public final class VehicleProcessor {
    private static final double TOLERANCE = 1.0E-4;

    private final RacPlayer p;
    private final VehicleSimulator sim;
    private VehicleBody body;
    private int vehicleId = -1;
    private VehicleKind kind;
    private int grace;
    private double advantage;

    // input the vehicle tick T uses = state the player had at MoveVehicle(T-1)
    private boolean pF, pB, pL, pR, pJ, pS, pSprintKey, pSprinting;
    private int pendingJump = VehicleInput.NO_JUMP, jumpForNext = VehicleInput.NO_JUMP;
    private Vec3d motionOverride;
    private double lastX, lastY, lastZ;
    private float lastYaw, lastPitch;

    public double lastOffset;
    private final EntityAllowance allowance = new EntityAllowance();

    public VehicleProcessor(RacPlayer p) {
        this.p = p;
        this.sim = new VehicleSimulator(p.plugin().blockTable());
    }

    public void onRidingJump(int amount) { pendingJump = amount; }

    /** A SetEntityMotion the client may already have (sent before it, answered; after it, not yet). */
    private Vec3d maybeMotion;
    private boolean[] maybeUsed;

    public void onVelocityMaybe(Vec3d v, boolean[] used) {
        maybeMotion = v;
        maybeUsed = used;
    }

    /** A SetEntityMotion for the vehicle, confirmed received (applied before the next vehicle tick). */
    public void onVelocity(Vec3d v, boolean[] used) {
        if (maybeUsed == used) {
            maybeMotion = null;
            maybeUsed = null;
        }
        if (!used[0]) motionOverride = v; // not already taken while it was on its way
    }

    /** A vehicle correction or teleport was written to the client (not yet received). */
    public void correctionSent() {
        if (corrections++ == 0) correctionSince = System.nanoTime();
    }

    /**
     * The server moved the vehicle (correction or teleport), confirmed received. The client keeps the vehicle's
     * velocity (ClientPacketListener.handleMoveVehicle only moves it) and has already echoed the new position.
     */
    public void onServerMove(double x, double y, double z) {
        if (corrections > 0) corrections--;
        if (body != null) body.setPos(x, y, z);
        lastX = x;
        lastY = y;
        lastZ = z;
        // Our own snap-back put the vehicle where we judged it legit, carrying on from the legit state: its next
        // ticks are judged. Excusing them let boat fly climb a little after every snap-back.
        boolean own = ownSnaps > 0 && Math.abs(x - snapX) < 1.0E-4 && Math.abs(y - snapY) < 1.0E-4 && Math.abs(z - snapZ) < 1.0E-4;
        if (own) ownSnaps--;
        else grace = Math.max(grace, 2);
    }

    private int ownSnaps;
    private double snapX, snapY, snapZ;

    /** A correction was confirmed for a vehicle we no longer ride. */
    public void correctionDropped() { if (corrections > 0) corrections--; }

    /** The next {@code ticks} vehicle ticks are not judged (a change whose exact tick only the client knows). */
    public void uncertainFor(int ticks) { grace = Math.max(grace, ticks); }

    private int corrections;
    private long correctionSince;
    /** Client tick of the last vehicle move: the client sends one every tick while it controls the vehicle. */
    private int lastMoveTick = Integer.MIN_VALUE;
    /** Since when the mob cannot be steered by what the player holds (0 = it can). */
    private long noSteerSince;
    /** Moves came in while the mob could not be steered: the next steerable move re-seeds. */
    private boolean steerLost;
    /** A re-seed was refused: the next move is judged as a re-seed again. */
    private boolean reseedNext;

    public void reset() {
        body = null;
        vehicleId = -1;
        kind = null;
        corrections = 0;
        noSteerSince = 0;
        steerLost = false;
        reseedNext = false;
        lastMoveTick = Integer.MIN_VALUE;
    }

    /** Where the ridden vehicle is: as the client last steered it, or where the server moved it. Null when unknown. */
    public double[] place() {
        int vid = p.vehicleId();
        EntityTracker.Tracked t = vid >= 0 ? p.entities().get(vid) : null;
        if (t == null) return null;
        if (vid == vehicleId && body != null && p.clientTicks() - lastMoveTick <= 5) return new double[]{lastX, lastY, lastZ};
        return new double[]{t.x, t.y, t.z};
    }

    /** Returns false to drop the packet (the client is then snapped back to the last legit position). */
    public boolean onMove(ServerboundMoveVehiclePacket mv, VehicleCheck check) {
        Vec3 pos = mv.position();
        int vid = p.vehicleId();
        EntityTracker.Tracked tracked = vid >= 0 ? p.entities().get(vid) : null;
        VehicleKind k = tracked == null ? null : VehicleKind.fromRegistryName(tracked.type);
        if (tracked == null || k == null) {
            if (p.plugin().logVehicleOffsets) {
                p.plugin().getLogger().info("[vehicle-unknown] " + p.name + " vid=" + vid + " type=" + (tracked == null ? "untracked" : tracked.type)
                        + " stable=" + p.vehicleStable() + " tick=" + p.clientTicks());
            }
            // A type we do not model (one added in a later version, say) is not judged: vanilla itself ignores
            // vehicle moves for a vehicle the player does not control, so there is nothing to gain from faking one.
            resync(pos, mv);
            return true;
        }
        int tick = p.clientTicks();
        // control resumed (a pig's carrot reselected, a ghast's pause over), or a re-seed is owed
        boolean gap = reseedNext || lastMoveTick == Integer.MIN_VALUE || tick - lastMoveTick > 2;
        int gapTicks = lastMoveTick == Integer.MIN_VALUE ? 1 : Math.max(1, Math.min(20, tick - lastMoveTick));
        lastMoveTick = tick;
        if (corrections > 0) {
            if (System.nanoTime() - correctionSince > 3_000_000_000L) {
                corrections = 0; // never confirmed: judge again
            } else {
                // Sent before the client had our correction (or its echo of it): it does not move the vehicle on
                // the server, and it is not judged against a position the client did not have yet.
                return false;
            }
        }
        VehicleEnv steerEnv = env(k, tracked);
        if (!k.isClientAuthoritative(steerEnv)) {
            // The server's inventory is ahead of the client: a carrot on a stick that wears out becomes a fishing
            // rod there first, and the client steers until it hears of it. Judged once that has had time to arrive.
            long now = System.nanoTime();
            // the window starts again whenever the client resumes sending (it reselected a carrot that our copy
            // of its hand has not caught up with yet)
            if (noSteerSince == 0 || gap) noSteerSince = now;
            long allowMs = Math.max(250, p.ping() * 2L + 150);
            if ((now - noSteerSince) / 1_000_000L > allowMs && p.vehicleStable() && p.snapshot().fresh() && check.active()) {
                check.flag("Control", 1.0, "moved a " + tracked.type + " it cannot steer (saddle/harness/steering item)");
                // the server never moved it, but the client keeps riding it around on its own screen: take the
                // player off, so the cheat ends for the client too (and the alerts stop)
                p.forceDismount();
                noSteerSince = now;
                return snapBack(pos);
            }
            // vanilla ignores moves for a mob the player does not control: nothing here is accepted as a position,
            // and once steering resumes the vehicle is re-seeded against the bound below
            steerLost = true;
            return true;
        }
        noSteerSince = 0;
        boolean newMount = vid != vehicleId || body == null || kind != k;
        if (newMount || gap || steerLost) {
            // Re-seeding takes the client's word for the position, so it must be where the vehicle could be.
            // A new mount: near the server's position of it (the client lerps toward that; the server's copy lags
            // by the ping). Resuming the same vehicle: near where the server moved it meanwhile, or no further from
            // where we last accepted it than its speed then carries it in the ticks that passed (no ping term: a
            // client that holds pongs gains nothing).
            boolean ok;
            if (newMount) {
                double lag = 0.4 * Math.min(40, p.ping() / 50.0 + 2);
                ok = near(pos, tracked.x, tracked.y, tracked.z, 8.0 + lag);
            } else {
                double speed = body == null ? 0 : Math.sqrt(body.delta.x() * body.delta.x() + body.delta.y() * body.delta.y()
                        + body.delta.z() * body.delta.z());
                double reach = Math.min(10.0, (speed + 0.3) * gapTicks + 0.5);
                ok = near(pos, tracked.x, tracked.y, tracked.z, 1.5) || near(pos, lastX, lastY, lastZ, reach);
            }
            if (!ok) {
                if (!newMount && p.vehicleStable() && p.snapshot().fresh() && check.active()) {
                    check.flag("Position", 1.0, String.format("resumed a %s %.1f blocks from where it was", tracked.type,
                            Math.sqrt(dist2(pos, tracked.x, tracked.y, tracked.z))));
                }
                vehicleId = vid;
                kind = k;
                reseedNext = true; // the next move re-seeds again, against the same bound
                if (newMount) {
                    body = new VehicleBody(k, tracked.x, tracked.y, tracked.z);
                    lastX = tracked.x;
                    lastY = tracked.y;
                    lastZ = tracked.z;
                    // not the previous ride's rotation: the snap-back would turn the client's vehicle to it
                    lastYaw = mv.yRot();
                    lastPitch = mv.xRot();
                }
                return snapBack(pos);
            }
            vehicleId = vid;
            kind = k;
            steerLost = false;
            reseedNext = false;
            body = new VehicleBody(k, pos.x, pos.y, pos.z);
            body.yRot = mv.yRot();
            body.xRot = mv.xRot();
            // what the client already knows about the mount (a camel that sat down before we got on)
            body.lastPoseChangeTick = tracked.poseChangeTick;
            body.sittingPose = tracked.sittingPose;
            body.dashing = tracked.dashing;
            body.standing = tracked.rearing;
            tracked.poseChangeTickSync = null;
            tracked.sittingPoseSync = tracked.dashSync = tracked.rearingSync = null;
            tracked.boostSync = null;
            if (p.plugin().logVehicleOffsets) {
                p.plugin().getLogger().info("[vehicle-mount] " + p.name + " " + k.registryPath() + " id=" + vid + " tick=" + p.clientTicks()
                        + " gameTime=" + p.clientGameTime() + " poseTick=" + body.lastPoseChangeTick + " sitting=" + body.sittingPose
                        + " dashing=" + body.dashing + " rearing=" + body.standing);
            }
            VehicleEnv e0 = env(k, tracked);
            sim.seedBoatStatus(body, e0, world(e0));
            grace = 3;
            rememberInput();
            resync(pos, mv);
            return true;
        }
        VehicleEnv env = steerEnv;

        VehicleInput in = new VehicleInput();
        in.forward = pF;
        in.backward = pB;
        in.left = pL;
        in.right = pR;
        in.jump = pJ;
        in.shift = pS;
        in.sprintKey = pSprintKey;
        in.controllerSprinting = pSprinting;
        TickData t = p.tickData();
        in.yRot = t.hasRot ? t.yaw : p.movement().yaw;
        in.xRot = t.hasRot ? t.pitch : p.movement().pitch;
        in.ridingJump = jumpForNext;
        in.gameTime = p.clientGameTime();
        in.motionOverride = motionOverride;
        motionOverride = null;
        // synced state that arrived since the last tick (each arrival is handed over once)
        if (p.plugin().logVehicleOffsets && (tracked.poseChangeTickSync != null || tracked.sittingPoseSync != null
                || tracked.dashSync != null || tracked.rearingSync != null || tracked.boostSync != null)) {
            p.plugin().getLogger().info("[vehicle-sync] " + p.name + " tick=" + p.clientTicks() + " gameTime=" + p.clientGameTime()
                    + " poseTick=" + tracked.poseChangeTickSync + " sitting=" + tracked.sittingPoseSync + " dash=" + tracked.dashSync
                    + " rearing=" + tracked.rearingSync + " boost=" + tracked.boostSync + " bodyPoseTick=" + body.lastPoseChangeTick);
        }
        in.lastPoseChangeTickSync = tracked.poseChangeTickSync;
        in.sittingPoseSync = tracked.sittingPoseSync;
        in.dashSync = tracked.dashSync;
        in.standingSync = tracked.rearingSync;
        if (tracked.boostSync != null) {
            in.boostSync = true;
            in.boostTimeTotal = tracked.boostSync;
        }
        tracked.poseChangeTickSync = null;
        tracked.sittingPoseSync = tracked.dashSync = tracked.rearingSync = null;
        tracked.boostSync = null;

        VehicleBody b = body.clone();
        CollisionWorld w = world(env);
        w.touchedUncertain = false;
        w.touchedUnloaded = false;
        p.world().unstableTouched = false;
        sim.notClientAuthoritative = sim.touchedUnloaded = sim.touchedUncertain = false;
        sim.fallClipApproximated = sim.boatAboveBubbleColumn = sim.ridingJumpRejected = false;
        sim.tick(b, in, env, w);
        double dx = b.x - pos.x, dy = b.y - pos.y, dz = b.z - pos.z;
        double offset = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (in.motionOverride == null && maybeMotion != null && offset > 1.0E-4) {
            // The server's motion for the mount (the stop a fall-damaged horse gets) can reach the client a tick
            // before its confirmation reaches us: the client rode that tick with it already. Take it if it fits.
            in.motionOverride = maybeMotion;
            VehicleBody alt = body.clone();
            w.touchedUncertain = w.touchedUnloaded = p.world().unstableTouched = false;
            sim.notClientAuthoritative = sim.touchedUnloaded = sim.touchedUncertain = false;
            sim.fallClipApproximated = sim.boatAboveBubbleColumn = sim.ridingJumpRejected = false;
            sim.tick(alt, in, env, w);
            double ax = alt.x - pos.x, ay = alt.y - pos.y, az = alt.z - pos.z;
            double altOffset = Math.sqrt(ax * ax + ay * ay + az * az);
            if (altOffset < offset) {
                b = alt;
                dx = ax;
                dy = ay;
                dz = az;
                offset = altOffset;
                maybeUsed[0] = true;
                maybeMotion = null;
                maybeUsed = null;
            } else {
                // not this tick: simulate it again without, so the flags below describe the run that counts
                in.motionOverride = null;
                b = body.clone();
                w.touchedUncertain = w.touchedUnloaded = p.world().unstableTouched = false;
                sim.notClientAuthoritative = sim.touchedUnloaded = sim.touchedUncertain = false;
                sim.fallClipApproximated = sim.boatAboveBubbleColumn = sim.ridingJumpRejected = false;
                sim.tick(b, in, env, w);
            }
        }
        lastOffset = offset;
        boolean uncertain = grace > 0 || sim.notClientAuthoritative || sim.touchedUnloaded
                || sim.boatAboveBubbleColumn || w.touchedUnloaded || !p.predicts()
                || p.pistonNear(b.box(env)); // a piston moves the vehicle by itself
        // Vehicle physics are judged with a margin for every client until each vehicle kind has been
        // verified tick-for-tick against the real client: clear cheats (boat fly, speed) are still caught.
        boolean tolerant = true;
        double tolerance = tolerant ? 0.1 : TOLERANCE;
        double immediate = tolerant ? 0.25 : 0.03;
        double threshold = tolerant ? 0.4 : 0.02;
        // Something that may or may not be in the way (another entity, not the vehicle itself, which is
        // wherever the client says; a shulker lid; a block change in flight), or a landing we only
        // approximate: these can stop the vehicle short, never carry it further.
        allowance.tick();
        boolean bounded = p.entities().uncertainColliderNear(b.box(env).inflate(1.0), vid) || sim.fallClipApproximated
                || sim.touchedUncertain || w.touchedUncertain || p.world().unstableTouched;
        // A boat is stopped by every mob and player it runs into (AbstractBoat.canCollideWith: anything
        // pushable is solid for it), wherever exactly the client has them.
        if (!bounded && k.category() == VehicleKind.Category.BOAT) {
            double reach = 0.5 + Math.hypot(b.x - lastX, b.z - lastZ) + Math.abs(b.y - lastY);
            bounded = p.entities().pushCandidateNear(b.box(env).inflate(reach), p.entityId(), vid);
        }
        boolean heldUp = false;
        if (bounded && !uncertain && offset > tolerance) {
            double gain = EntityAllowance.gain(pos.x - lastX, pos.y - lastY, pos.z - lastZ, b.x - lastX, b.y - lastY, b.z - lastZ);
            if (allowance.take(gain)) uncertain = heldUp = true;
        }
        if (uncertain && offset > tolerance && p.plugin().logVehicleOffsets) {
            p.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[vehicle-uncertain] %s %s tick=%d off=%.4f grace=%d notAuth=%s unloaded=%s/%s uncertain=%s/%s bubble=%s unstable=%s bounded=%s predicts=%s",
                    p.name, kind.registryPath(), p.clientTicks(), offset, grace, sim.notClientAuthoritative,
                    sim.touchedUnloaded, w.touchedUnloaded, sim.touchedUncertain, w.touchedUncertain,
                    sim.boatAboveBubbleColumn, p.world().unstableTouched, bounded, p.predicts()));
        }
        if (grace > 0) grace--;
        if (!uncertain && offset > 1.0E-4 && p.plugin().logVehicleOffsets) {
            p.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[vehicle-offset] %s %s tick=%d off=%.6f d=(%.6f,%.6f,%.6f) pred=(%.5f,%.5f,%.5f) keys=%s%s%s%s%s%s ground=%s",
                    p.name, kind.registryPath(), p.clientTicks(), offset, -dx, -dy, -dz, b.x, b.y, b.z,
                    in.forward ? "F" : "", in.backward ? "B" : "", in.left ? "L" : "", in.right ? "R" : "",
                    in.jump ? "J" : "", in.shift ? "S" : "", b.onGround)
                    + " poseTick=" + b.lastPoseChangeTick + " gt=" + in.gameTime + " dashCd=" + b.dashCooldown);
        }
        rememberInput();

        if (offset > tolerance && !uncertain && check.active()) {
            advantage = Math.min(1.0, advantage + offset);
            if (offset >= immediate || advantage >= threshold) {
                String type = classify(b, pos);
                boolean sb = check.flag(type, Math.min(5.0, 1.0 + offset * 2.0), String.format(Locale.ROOT,
                        "%s moved %.2f blocks off vanilla physics", kind.registryPath().replace('_', ' '), offset));
                advantage = Math.max(0, advantage - threshold * 0.5);
                if (sb) {
                    body = b; // legit continuation
                    keepClientView(tracked);
                    return snapBack(new Vec3(b.x, b.y, b.z));
                }
            }
        }
        advantage *= 0.98;
        if (heldUp) {
            // Running into something ends the movement on that axis (Entity.move zeroes the velocity of
            // every axis that was cut short): carry on from that, not from the speed it would have had.
            Vec3d v = b.delta;
            b.delta = new Vec3d(Math.abs(b.x - pos.x) > 1.0E-4 ? 0.0 : v.x(), Math.abs(b.y - pos.y) > 1.0E-4 ? 0.0 : v.y(),
                    Math.abs(b.z - pos.z) > 1.0E-4 ? 0.0 : v.z());
        }
        body = b;
        keepClientView(tracked);
        body.setPos(pos.x, pos.y, pos.z);
        body.yRot = mv.yRot();
        body.xRot = mv.xRot();
        lastX = pos.x;
        lastY = pos.y;
        lastZ = pos.z;
        lastYaw = mv.yRot();
        lastPitch = mv.xRot();
        return true;
    }

    /**
     * What the client changed on its mount by itself stays changed on the client after it gets off: a rider
     * gets a sitting camel up locally and the server never confirms it, so the next ride starts with a
     * camel the client sees standing while the server still says sitting.
     */
    private void keepClientView(EntityTracker.Tracked tracked) {
        tracked.poseChangeTick = body.lastPoseChangeTick;
        tracked.sittingPose = body.sittingPose;
        tracked.dashing = body.dashing;
        tracked.rearing = body.standing;
    }

    private String classify(VehicleBody predicted, Vec3 reported) {
        double dy = reported.y - predicted.y;
        double h = Math.hypot(reported.x - lastX, reported.z - lastZ) - Math.hypot(predicted.x - lastX, predicted.z - lastZ);
        if (dy > 0 && dy >= Math.abs(h)) return "Fly";
        if (h > 0) return "Speed";
        return "Motion";
    }

    private void rememberInput() {
        MovementProcessor m = p.movement();
        pF = m.kForward;
        pB = m.kBackward;
        pL = m.kLeft;
        pR = m.kRight;
        pJ = m.kJump;
        pS = m.kShift;
        pSprintKey = m.kSprint;
        pSprinting = m.sprinting;
        jumpForNext = pendingJump;
        pendingJump = VehicleInput.NO_JUMP;
    }

    private void resync(Vec3 pos, ServerboundMoveVehiclePacket mv) {
        if (body != null) {
            body.setPos(pos.x, pos.y, pos.z);
            body.yRot = mv.yRot();
            body.xRot = mv.xRot();
        }
        lastX = pos.x;
        lastY = pos.y;
        lastZ = pos.z;
        lastYaw = mv.yRot();
        lastPitch = mv.xRot();
        rememberInput();
    }

    private static double dist2(Vec3 pos, double x, double y, double z) {
        double dx = pos.x - x, dy = pos.y - y, dz = pos.z - z;
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean near(Vec3 pos, double x, double y, double z, double r) {
        return dist2(pos, x, y, z) <= r * r;
    }

    private int snapStreak, lastSnapTick = Integer.MIN_VALUE;

    private boolean snapBack(Vec3 attempted) {
        // A client that ignores the corrections (entity control, vehicle "no setback") keeps flying on its own
        // screen while the server holds the vehicle: after 5 corrections within 2 s the rider is taken off.
        int now = p.clientTicks();
        snapStreak = now - lastSnapTick <= 40 ? snapStreak + 1 : 1;
        lastSnapTick = now;
        if (snapStreak >= 5) {
            snapStreak = 0;
            p.forceDismount();
        }
        // counted as a correction when it is written (RacPlayer.outbound), confirmed by the ping behind it
        p.send(new ClientboundMoveVehiclePacket(new Vec3(lastX, lastY, lastZ), lastYaw, lastPitch));
        if (body != null) body.setPos(lastX, lastY, lastZ);
        ownSnaps = Math.min(ownSnaps + 1, 8);
        snapX = lastX;
        snapY = lastY;
        snapZ = lastZ;
        return false;
    }

    private VehicleEnv env(VehicleKind k, EntityTracker.Tracked t) {
        VehicleEnv e = VehicleEnv.defaults(k);
        if (!Double.isNaN(t.movementSpeed)) e.movementSpeed = t.movementSpeed;
        if (!Double.isNaN(t.movementSpeedCold)) e.movementSpeedSuffocating = t.movementSpeedCold;
        if (!Double.isNaN(t.jumpStrength)) e.jumpStrength = t.jumpStrength;
        if (!Double.isNaN(t.stepHeight)) e.stepHeight = t.stepHeight;
        if (!Double.isNaN(t.flyingSpeed)) e.flyingSpeed = t.flyingSpeed;
        if (!Double.isNaN(t.scale)) e.scale = t.scale;
        if (!Double.isNaN(t.gravity)) e.gravity = t.gravity;
        if (!Double.isNaN(t.movementEfficiency)) e.movementEfficiency = t.movementEfficiency;
        if (!Double.isNaN(t.waterMovementEfficiency)) e.waterMovementEfficiency = t.waterMovementEfficiency;
        e.jumpBoost = t.jumpBoost;
        e.levitation = t.levitation;
        e.slowFalling = t.slowFalling;
        e.dolphinsGrace = t.dolphinsGrace;
        e.saddled = t.saddled;
        e.harnessed = t.harnessed;
        e.baby = t.baby;
        e.noGravity = t.noGravity;
        e.playerIsFirstPassenger = true;
        VanillaData.Snapshot snap = p.snapshot();
        String main = snap.slot(p.heldSlot()).id(), off = snap.slot(9).id();
        e.holdingSteerItem = switch (k.category()) {
            case PIG -> main.equals("minecraft:carrot_on_a_stick") || off.equals("minecraft:carrot_on_a_stick");
            case STRIDER -> main.equals("minecraft:warped_fungus_on_a_stick") || off.equals("minecraft:warped_fungus_on_a_stick");
            default -> true;
        };
        e.fastLava = p.compensated().env().fastLava;
        e.worldMinY = p.compensated().env().worldMinY;
        return e;
    }

    private CollisionWorld world(VehicleEnv env) {
        CollisionWorld w = p.collisionWorldExcluding(vehicleId);
        w.standOnLava(kind != null && kind.category() == VehicleKind.Category.STRIDER);
        return w;
    }
}
