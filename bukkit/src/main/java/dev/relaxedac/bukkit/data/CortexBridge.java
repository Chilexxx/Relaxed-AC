package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.check.world.WorldChecks;
import dev.relaxedac.bukkit.compensation.EntityTracker;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.player.PlayerBody;
import dev.relaxedac.bukkit.nms.VanillaData;
import dev.relaxedac.common.cortex.BlockBreak;
import dev.relaxedac.common.cortex.Finding;
import dev.relaxedac.common.cortex.Interaction;
import dev.relaxedac.common.cortex.JumpSample;
import dev.relaxedac.common.cortex.PlayerCortex;
import dev.relaxedac.common.cortex.XrayTrialPlan;
import net.minecraft.world.phys.Vec3;

/**
 * Feeds the per-player Cortex model from the Netty thread (Cortex is single-threaded per player) and
 * turns its findings into flags. All angles are computed from the exact crosshair origin and rotation
 * of the tick, the same values the client used.
 */
public final class CortexBridge {
    private final RacPlayer p;
    private volatile PlayerCortex pc; // swapped by restore() on the player's thread, read by the profile sync

    private boolean digging;
    private long creativeSwingUntil = Long.MIN_VALUE;
    private long digStartNanos = -1;
    private float digCenterError = Float.NaN;
    /** Rotation at the previous dig start: a centre hit without re-aiming says nothing about the aim. */
    private float lastDigYaw = Float.NaN, lastDigPitch = Float.NaN;
    private int lastTarget = -1;
    private long lastTargetTick = -1000;
    private int stationaryTicks;
    private double sx, sy, sz;
    /** Position one tick earlier (pathing clients aim from where they stood before this tick's move). */
    private double px, py, pz;
    private boolean forcedRotation;
    private java.io.Writer trace;
    private boolean traceChecked;

    public CortexBridge(RacPlayer p, PlayerCortex pc) {
        this.p = p;
        this.pc = pc;
    }

    public PlayerCortex cortex() { return pc; }

    /** Swaps in the profile restored from disk (keeps evidence across sessions). */
    public void restore(PlayerCortex restored) {
        loading = false;
        if (pc == null || restored == null) return;
        restored.onJoin(System.currentTimeMillis());
        pc = restored;
    }

    /** The saved profile is still being read: saving now would overwrite it with this session's fresh one. */
    private boolean loading;

    public void loadStarted() { loading = true; }

    public boolean loading() { return loading; }

    private boolean on() { return pc != null; }

    private long tick() { return p.clientTicks(); }

    // ------------------------------------------------------------------------------------------
    // events from checks (Netty thread)
    // ------------------------------------------------------------------------------------------

    public void onDigStart(int x, int y, int z, int state) {
        if (!on()) return;
        digging = true;
        digStartNanos = System.nanoTime();
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        // Not evidence of aiming: looking (nearly) straight up/down, where the pitch clamp at ±90° pins the view
        // and a centred player looks through every block centre below, or the same rotation as the previous
        // dig, where the hit or miss is decided by where the player stands, not by an aim.
        boolean aimed = Math.abs(pitch) < 85f && (yaw != lastDigYaw || pitch != lastDigPitch);
        lastDigYaw = yaw;
        lastDigPitch = pitch;
        digCenterError = aimed ? (float) angleTo(x + 0.5, y + 0.5, z + 0.5) : Float.NaN;
        double[] canon = canonicalError(x, y, z);
        pc.onDigStart(tick(), x, y, z, (float) canon[0], (float) canon[1], digCenterError);
        trace("D %d %d %d %d %.5f %.5f %.5f", tick(), x, y, z, canon[0], canon[1], digCenterError);
        interaction(Interaction.Kind.BLOCK_BREAK_START, x, y, z);
    }

    /** A block broken at once in creative: the client's destroy delay (5 ticks) follows, swinging each tick. */
    public void onCreativeBreak() {
        creativeSwingUntil = tick() + 6;
    }

    public void onDigFinish(int x, int y, int z, int state, int ticks, boolean legit) {
        digging = false;
        if (!on()) return;
        pc.onDigFinish(tick());
        trace("F %d", tick());
    }

    /** Every right click, on a block or in the air. */
    public void onUseClick() {
        if (on()) pc.onUseClick();
    }

    private static final int[][] FACE = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    public void onPlace(int x, int y, int z, int face) {
        if (!on()) return;
        pc.onPlace(tick(), x, y, z, face);
        pc.onBlockUse(tick(), x, y, z);
        MovementProcessor m = p.movement();
        // pillaring up: the top of the block straight below, clicked in the air
        boolean below = face == 1 && !m.body.onGround && (int) Math.floor(m.lastX) == x && (int) Math.floor(m.lastZ) == z
                && m.lastY >= y + 1;
        pc.onPlacedCell(tick(), x + FACE[face][0], y + FACE[face][1], z + FACE[face][2], below ? (float) (m.lastY - (y + 1)) : Float.NaN);
        trace("P %d %d %d %d %d", tick(), x, y, z, face);
        interaction(Interaction.Kind.BLOCK_PLACE, x, y, z);
    }

    /**
     * {yaw error, pitch error} to the block's best "canonical" aim point: its centre or a face centre, seen from
     * the eye of this tick or of the previous one. Pathing clients compute the rotation to exactly such a point.
     */
    private double[] canonicalError(int x, int y, int z) {
        double[] best = {Double.NaN, Double.NaN};
        double bestScore = Double.MAX_VALUE;
        double eye = eyeY() - p.movement().lastY;
        for (int e = 0; e < 2; e++) {
            double ex = e == 0 ? sx : px, ey = (e == 0 ? sy : py) + eye, ez = e == 0 ? sz : pz;
            if (e == 1 && ex == sx && ey - eye == sy && ez == sz) break;
            for (int i = 0; i < 7; i++) {
                double tx = x + (i == 5 ? 0 : i == 6 ? 1 : 0.5), ty = y + (i == 1 ? 0 : i == 2 ? 1 : 0.5),
                        tz = z + (i == 3 ? 0 : i == 4 ? 1 : 0.5);
                double dx = tx - ex, dy = ty - ey, dz = tz - ez;
                double h = Math.sqrt(dx * dx + dz * dz);
                if (h < 1.0E-4) continue;
                double yawErr = MovementProcessor.wrap(Math.toDegrees(Math.atan2(dz, dx)) - 90.0 - p.movement().yaw);
                double pitchErr = -Math.toDegrees(Math.atan2(dy, h)) - p.movement().pitch;
                double score = Math.max(Math.abs(pitchErr) / 0.1, Math.abs(yawErr) / 1.25);
                if (score < bestScore) {
                    bestScore = score;
                    best[0] = yawErr;
                    best[1] = pitchErr;
                }
            }
        }
        return best;
    }

    private void trace(String format, Object... args) {
        if (!traceChecked) {
            traceChecked = true;
            String prefix = p.plugin().traceMovementPrefix;
            if (prefix != null && p.name.startsWith(prefix)) {
                try {
                    java.nio.file.Path dir = p.plugin().getDataFolder().toPath().resolve("cortex-trace");
                    java.nio.file.Files.createDirectories(dir);
                    trace = java.nio.file.Files.newBufferedWriter(dir.resolve(p.name + ".log"));
                } catch (java.io.IOException ignored) {
                }
            }
        }
        if (trace == null) return;
        try {
            trace.write(String.format(java.util.Locale.ROOT, format, args));
            trace.write('\n');
        } catch (java.io.IOException e) {
            trace = null;
        }
    }

    public void close() {
        if (trace == null) return;
        try {
            trace.close();
        } catch (java.io.IOException ignored) {
        }
        trace = null;
    }

    public void onHiddenInteraction(int x, int y, int z) {
    }

    public void onContainerOpen(int x, int y, int z) {
        if (!on()) return;
        interaction(Interaction.Kind.CONTAINER_OPEN, x, y, z);
    }

    public void onAttack(int id) {
        if (!on()) return;
        EntityTracker.Tracked t = p.entities().get(id);
        if (t == null) return;
        Box b = t.possibleBox();
        double[] err = errorsTo(b.centerX(), b.centerY(), b.centerZ());
        double reach = Math.sqrt(b.distanceToSqr(eyeX(), eyeY(), eyeZ()));
        boolean hit = rayHits(b);
        trace("A %d %d %.4f %.4f %.3f %s", tick(), id, err[0], err[1], reach, hit);
        if (t.type.equals("end_crystal")) {
            pc.onCrystalAttack(tick(), id);
            return;
        }
        pc.onAttack(tick(), id, (float) err[0], (float) err[1], reach, hit, chargeTicks());
        lastTarget = id;
        lastTargetTick = tick();
        Vec3 c = new Vec3(b.centerX(), b.centerY(), b.centerZ());
        boolean los = visible(b);
        pc.onInteraction(new Interaction(System.nanoTime(), Interaction.Kind.ENTITY_ATTACK, los, angleTo(c.x, c.y, c.z),
                c.distanceTo(new Vec3(eyeX(), eyeY(), eyeZ())), stationaryTicks >= 20, false));
    }

    /** Smallest gap (ticks since the last attack or swing) at which the client's attack is fully charged; 0 if unknown. */
    private int chargeTicks() {
        double speed = p.compensated().env().attackSpeed;
        if (!(speed > 0.05) || speed > 1000) return 0;
        return (int) Math.ceil(20.0 / speed - 0.5 - 1.0E-6);
    }

    public void onSwing() {
        if (!on() || digging) return; // the client swings every tick while digging
        // a held button in creative breaks a block every 6 ticks and swings in each tick between
        if (tick() <= creativeSwingUntil) return;
        pc.onSwing(tick());
    }

    public void onAimMiss(int id, double distance) {
    }

    public void onForcedRotation() { forcedRotation = true; }

    public void onJump(int walkOffTicks, int groundTicks, double edgeDistance, double speed, boolean sneaking) {
        if (p.traced()) {
            p.plugin().getLogger().info(String.format(java.util.Locale.ROOT, "[trace-jump] %s t=%d walkOff=%d ground=%d edge=%.3f speed=%.3f sneak=%s",
                    p.name, p.clientTicks(), walkOffTicks, groundTicks, edgeDistance, speed, sneaking));
        }
        if (!on()) return;
        pc.onJump(new JumpSample(System.nanoTime(), walkOffTicks, groundTicks, edgeDistance, speed, sneaking));
    }

    public void onBlockBreak(BlockBreak b) {
        if (!on()) return;
        pc.onBlockBreak(new BlockBreak(b.nanoTime(), b.world(), b.dimension(), b.x(), b.y(), b.z(), b.blockClass(), b.faces(),
                digStartNanos, digCenterError));
    }

    public void onFishCast() { if (on()) pc.onFishCast(System.nanoTime()); }

    public void onFishBite() { if (on()) pc.onFishBite(System.nanoTime()); }

    public void onFishReel() { if (on()) pc.onFishReel(System.nanoTime(), p.ping()); }

    /** End of every client tick. */
    public void afterTick(TickData t) {
        if (!on()) return;
        MovementProcessor m = p.movement();
        if (Math.abs(m.lastX - sx) + Math.abs(m.lastY - sy) + Math.abs(m.lastZ - sz) < 1.0E-6) stationaryTicks++;
        else stationaryTicks = 0;
        boolean moved = Math.abs(m.lastX - sx) + Math.abs(m.lastZ - sz) > 1.0E-4;
        px = sx;
        py = sy;
        pz = sz;
        sx = m.lastX;
        sy = m.lastY;
        sz = m.lastZ;
        // an aborted dig ends without a finish: follow the dig state machine, not only our own events
        digging &= p.checks().world.digging();
        int flags = 0;
        if (forcedRotation) flags |= PlayerCortex.FORCED;
        if (digging) flags |= PlayerCortex.DIGGING;
        if (p.vehicleId() >= 0) flags |= PlayerCortex.VEHICLE;
        if (moved) flags |= PlayerCortex.MOVING;
        forcedRotation = false;
        int keys = (m.kForward ? 1 : 0) | (m.kBackward ? 2 : 0) | (m.kLeft ? 4 : 0) | (m.kRight ? 8 : 0)
                | (m.kJump ? 16 : 0) | (m.kShift ? 32 : 0) | (m.kSprint ? 64 : 0);
        pc.onMovementInput(keys);
        int[] support = m.body.onGround ? m.body.supportingBlock : null;
        if (support == null) pc.onStanding(tick(), false, 0, 0, 0, m.kShift);
        else pc.onStanding(tick(), true, support[0], support[1], support[2], m.kShift);
        trace("R %d %s %s %d %d", tick(), Float.toString(m.yaw), Float.toString(m.pitch), flags, keys);
        EntityTracker.Tracked target = selectTarget();
        if (target == null) {
            pc.onRotation(tick(), m.yaw, m.pitch, flags);
        } else {
            Box b = target.possibleBox();
            double[] err = errorsTo(b.centerX(), b.centerY(), b.centerZ());
            double dist = Math.max(0.3, Math.sqrt(b.distanceToSqr(eyeX(), eyeY(), eyeZ())));
            double radius = Math.toDegrees(Math.atan(target.width / 2.0 / dist));
            trace("E %d %d %.4f %.4f %.3f %.3f", tick(), target.id, err[0], err[1], radius, dist);
            pc.onRotation(tick(), m.yaw, m.pitch, flags, target.id, (float) err[0], (float) err[1], (float) radius);
        }
    }

    /** Last attacked within 6 blocks in the last 3 s, else nearest to the crosshair within 4.5 blocks and 30 degrees. */
    private EntityTracker.Tracked selectTarget() {
        if (lastTarget >= 0 && tick() - lastTargetTick <= 60) {
            EntityTracker.Tracked t = p.entities().get(lastTarget);
            if (t != null && t.possibleBox().distanceToSqr(eyeX(), eyeY(), eyeZ()) <= 36.0) return t;
        }
        EntityTracker.Tracked best = null;
        double bestAngle = 30.0;
        for (EntityTracker.Tracked t : p.entities().all()) {
            if (!t.living || t.id == p.entityId()) continue;
            Box b = t.possibleBox();
            if (b.distanceToSqr(eyeX(), eyeY(), eyeZ()) > 4.5 * 4.5) continue;
            double a = angleTo(b.centerX(), b.centerY(), b.centerZ());
            if (a < bestAngle) {
                bestAngle = a;
                best = t;
            }
        }
        return best;
    }

    /** Drains findings into the alert pipeline; also advances x-ray plans. Called once per second. */
    public void everySecond() {
        if (!on()) return;
        for (Finding f : pc.drainFindings()) p.checks().cortex.onFinding(f);
        if (trace != null) {
            try {
                trace.flush();
            } catch (java.io.IOException e) {
                trace = null;
            }
        }
        XrayTrialPlan plan = pc.pollXrayPlan(System.nanoTime());
        String note = pc.drainXrayNote();
        if (note != null && p.traced()) p.plugin().getLogger().info("[trace-xray] " + p.name + " " + note);
        if (plan != null) {
            if (p.traced()) p.plugin().getLogger().info("[trace-xray] " + p.name + " mining session closed: replaying it");
            p.plugin().xray().fill(p, plan);
        }
    }

    public void evaluate(XrayTrialPlan plan) {
        if (!on()) return;
        var r = pc.evaluateXray(plan);
        if (p.traced() && r != null) p.plugin().getLogger().info("[trace-xray] " + p.name + " " + r.details());
    }

    // ------------------------------------------------------------------------------------------
    // geometry
    // ------------------------------------------------------------------------------------------

    private double eyeX() { return p.movement().lastX; }

    private double eyeZ() { return p.movement().lastZ; }

    private double eyeY() {
        PlayerBody b = p.movement().body;
        return p.movement().lastY + b.pose.eye((float) p.compensated().env().scale);
    }

    private double angleTo(double x, double y, double z) {
        Vec3 look = WorldChecks.lookVector(p.movement().yaw, p.movement().pitch);
        double dx = x - eyeX(), dy = y - eyeY(), dz = z - eyeZ();
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-6) return 0;
        double dot = (look.x * dx + look.y * dy + look.z * dz) / len;
        return Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, dot))));
    }

    /** {wrapped yaw error, pitch error} from the player's rotation to the point. */
    private double[] errorsTo(double x, double y, double z) {
        double dx = x - eyeX(), dy = y - eyeY(), dz = z - eyeZ();
        double yaw = Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
        double pitch = -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        double yawErr = MovementProcessor.wrap(yaw - p.movement().yaw);
        return new double[]{yawErr, pitch - p.movement().pitch};
    }

    private boolean rayHits(Box b) {
        Vec3 look = WorldChecks.lookVector(p.movement().yaw, p.movement().pitch);
        return b.inflate(0.1).rayIntersect(eyeX(), eyeY(), eyeZ(), look.x, look.y, look.z, 8.0) >= 0;
    }

    private void interaction(Interaction.Kind kind, int x, int y, int z) {
        Box box = new Box(x, y, z, x + 1, y + 1, z + 1);
        boolean los = visibleBlock(x, y, z);
        double cx = x + 0.5, cy = y + 0.5, cz = z + 0.5;
        double dist = Math.sqrt((cx - eyeX()) * (cx - eyeX()) + (cy - eyeY()) * (cy - eyeY()) + (cz - eyeZ()) * (cz - eyeZ()));
        pc.onInteraction(new Interaction(System.nanoTime(), kind, los, angleTo(cx, cy, cz), dist, stationaryTicks >= 20, false));
    }

    /** Generous line of sight: any of centre, face centres or corners visible, ignoring see-through blocks. */
    private boolean visibleBlock(int x, int y, int z) {
        double[][] pts = samplePoints(x + 0.02, y + 0.02, z + 0.02, x + 0.98, y + 0.98, z + 0.98);
        for (double[] pt : pts) {
            if (VanillaData.visible(p.world(), eyeX(), eyeY(), eyeZ(), pt[0], pt[1], pt[2], x, y, z)) return true;
        }
        return false;
    }

    private boolean visible(Box b) {
        double[][] pts = samplePoints(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
        for (double[] pt : pts) {
            if (VanillaData.visible(p.world(), eyeX(), eyeY(), eyeZ(), pt[0], pt[1], pt[2],
                    Integer.MIN_VALUE, 0, 0)) return true;
        }
        return false;
    }

    private static double[][] samplePoints(double x0, double y0, double z0, double x1, double y1, double z1) {
        double cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, cz = (z0 + z1) / 2;
        return new double[][]{
                {cx, cy, cz},
                {x0, cy, cz}, {x1, cy, cz}, {cx, y0, cz}, {cx, y1, cz}, {cx, cy, z0}, {cx, cy, z1},
                {x0, y0, z0}, {x1, y0, z0}, {x0, y1, z0}, {x1, y1, z0}, {x0, y0, z1}, {x1, y0, z1}, {x0, y1, z1}, {x1, y1, z1}};
    }
}
