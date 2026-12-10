package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.check.vehicle.VehicleCheck;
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

    public VehicleProcessor(RacPlayer p) {
        this.p = p;
        this.sim = new VehicleSimulator(p.plugin().blockTable());
    }

    public void onRidingJump(int amount) { pendingJump = amount; }

    /** A SetEntityMotion for the vehicle, confirmed received (applied before the next vehicle tick). */
    public void onVelocity(Vec3d v) { motionOverride = v; }

    /** The server moved the vehicle (correction or teleport), confirmed received. */
    public void onServerMove(double x, double y, double z) {
        if (body != null) {
            body.setPos(x, y, z);
            body.delta = Vec3d.ZERO;
        }
        lastX = x;
        lastY = y;
        lastZ = z;
        grace = Math.max(grace, 2);
    }

    public void reset() {
        body = null;
        vehicleId = -1;
        kind = null;
    }

    /** Returns false to drop the packet (the client is then snapped back to the last legit position). */
    public boolean onMove(ServerboundMoveVehiclePacket mv, VehicleCheck check) {
        Vec3 pos = mv.position();
        int vid = p.vehicleId();
        EntityTracker.Tracked tracked = vid >= 0 ? p.entities().get(vid) : null;
        VehicleKind k = tracked == null ? null : VehicleKind.fromRegistryName(tracked.type);
        if (tracked == null || k == null) {
            if (tracked != null && p.vehicleStable() && check.active()) {
                check.flag("Control", 1.0, "moved a " + tracked.type + " the client never controls");
                return snapBack(pos);
            }
            resync(pos, mv);
            return true;
        }
        if (vid != vehicleId || body == null || kind != k) {
            vehicleId = vid;
            kind = k;
            body = new VehicleBody(k, pos.x, pos.y, pos.z);
            body.yRot = mv.yRot();
            body.xRot = mv.xRot();
            VehicleEnv e0 = env(k, tracked);
            sim.seedBoatStatus(body, e0, world(e0));
            grace = 3;
            rememberInput();
            resync(pos, mv);
            return true;
        }
        VehicleEnv env = env(k, tracked);
        if (!k.isClientAuthoritative(env) && p.vehicleStable() && p.snapshot().fresh() && check.active()) {
            check.flag("Control", 1.0, "moved a " + tracked.type + " it cannot steer (saddle/harness/steering item)");
            return snapBack(pos);
        }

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
        in.gameTime = p.clientTicks();
        in.motionOverride = motionOverride;
        motionOverride = null;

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
        lastOffset = offset;
        boolean uncertain = grace > 0 || sim.notClientAuthoritative || sim.touchedUnloaded || sim.touchedUncertain
                || sim.fallClipApproximated || sim.boatAboveBubbleColumn || w.touchedUnloaded || w.touchedUncertain
                || p.world().unstableTouched || p.entities().uncertainColliderNear(b.box(env).inflate(1.0))
                || !p.predicts();
        // Vehicle physics are judged with a margin for every client until each vehicle kind has been
        // verified tick-for-tick against the real client: clear cheats (boat fly, speed) are still caught.
        boolean tolerant = true;
        double tolerance = tolerant ? 0.1 : TOLERANCE;
        double immediate = tolerant ? 0.25 : 0.03;
        double threshold = tolerant ? 0.4 : 0.02;
        if (grace > 0) grace--;
        if (!uncertain && offset > 1.0E-4 && p.plugin().logVehicleOffsets) {
            p.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[vehicle-offset] %s %s tick=%d off=%.6f d=(%.6f,%.6f,%.6f) pred=(%.5f,%.5f,%.5f) keys=%s%s%s%s%s%s ground=%s",
                    p.name, kind.registryPath(), p.clientTicks(), offset, -dx, -dy, -dz, b.x, b.y, b.z,
                    in.forward ? "F" : "", in.backward ? "B" : "", in.left ? "L" : "", in.right ? "R" : "",
                    in.jump ? "J" : "", in.shift ? "S" : "", b.onGround));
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
                    return snapBack(new Vec3(b.x, b.y, b.z));
                }
            }
        }
        advantage *= 0.98;
        body = b;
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

    private boolean snapBack(Vec3 attempted) {
        p.send(new ClientboundMoveVehiclePacket(new Vec3(lastX, lastY, lastZ), lastYaw, lastPitch));
        if (body != null) {
            body.setPos(lastX, lastY, lastZ);
            body.delta = Vec3d.ZERO;
        }
        grace = Math.max(grace, 2);
        return false;
    }

    private VehicleEnv env(VehicleKind k, EntityTracker.Tracked t) {
        VehicleEnv e = VehicleEnv.defaults(k);
        if (!Double.isNaN(t.movementSpeed)) e.movementSpeed = t.movementSpeed;
        if (!Double.isNaN(t.jumpStrength)) e.jumpStrength = t.jumpStrength;
        if (!Double.isNaN(t.stepHeight)) e.stepHeight = t.stepHeight;
        if (!Double.isNaN(t.flyingSpeed)) e.flyingSpeed = t.flyingSpeed;
        if (!Double.isNaN(t.scale)) e.scale = t.scale;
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
