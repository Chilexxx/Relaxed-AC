package dev.relaxedac.bukkit.engine.vehicle;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.physics.Collisions;
import dev.relaxedac.bukkit.engine.physics.Fluids;
import dev.relaxedac.bukkit.engine.vehicle.VehicleBody.BoatStatus;
import dev.relaxedac.bukkit.engine.vehicle.VehicleKind.Category;
import dev.relaxedac.bukkit.engine.world.BlockView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Faithful port of one vanilla 26.2 client tick of a vehicle that the local player controls
 * ({@code isLocalInstanceAuthoritative()}): {@code ClientLevel.tickNonPassenger -> setOldPosAndRot ->
 * tick()}.
 * <ul>
 * <li>Boats: {@code AbstractBoat.tick -> getStatus -> Entity.baseTick -> floatBoat -> controlBoat ->
 *     move -> applyEffectsFromBlocks x2}.</li>
 * <li>Living mounts: {@code [Strider suffocation] -> Entity.baseTick -> LivingEntity.aiStep ->
 *     travelRidden(getRiddenInput -> tickRidden -> getRiddenSpeed -> travel) -> applyEffectsFromBlocks ->
 *     [AbstractHorse/Camel/Nautilus tick tails, floatStrider]}.</li>
 * </ul>
 * Every float/double conversion follows the vanilla source. One instance per player; keeps no state
 * between calls (persistent state lives in {@link VehicleBody}); not thread-safe.
 */
public final class VehicleSimulator {
    private static final float DEG = (float) (Math.PI / 180.0);

    private final BlockTable t;
    private final List<double[]> movements = new ArrayList<>(4);
    private final Set<Long> visited = new HashSet<>();

    // per-call context
    private VehicleBody b;
    private VehicleInput in;
    private VehicleEnv env;
    private CollisionWorld w;
    private VehicleKind kind;
    private Category cat;
    private float width, height, eyeHeight;
    private double oldX, oldY, oldZ;
    private float ctrlXxa, ctrlZza;

    // ---- uncertainty / diagnostics of the last tick ----
    /** The vehicle is not client-controlled under {@code env}; nothing was simulated. */
    public boolean notClientAuthoritative;
    /** A query touched an unloaded chunk (vanilla treats those as air / skips fluid scans). */
    public boolean touchedUnloaded;
    /** A query touched a block whose shape depends on a block entity (shulker box, moving piston). */
    public boolean touchedUncertain;
    /** The fall-distance reset ray cast ({@code Entity.move} with movement >= 1) was approximated. */
    public boolean fallClipApproximated;
    /**
     * A boat was precisely above a bubble column. The client ignores it, but the server starts its
     * 60-tick bubble timer and later sends a {@code SetEntityMotion} launch/drag that the caller must
     * feed back through {@link VehicleInput#motionOverride}.
     */
    public boolean boatAboveBubbleColumn;
    /** A riding jump in the input was dropped because the client would not have sent it. */
    public boolean ridingJumpRejected;

    public VehicleSimulator(BlockTable table) {
        this.t = table;
    }

    // ==========================================================================================
    // public API
    // ==========================================================================================

    /** Simulates one client tick of the vehicle, mutating {@code body}. */
    public void tick(VehicleBody body, VehicleInput input, VehicleEnv environment, CollisionWorld world) {
        this.b = body;
        this.in = input;
        this.env = environment;
        this.w = world;
        this.kind = body.kind;
        this.cat = kind.category();
        notClientAuthoritative = false;
        touchedUnloaded = false;
        touchedUncertain = false;
        fallClipApproximated = false;
        boatAboveBubbleColumn = false;
        ridingJumpRejected = false;
        movements.clear();
        boolean prevUnloaded = w.touchedUnloaded, prevUncertain = w.touchedUncertain;
        w.touchedUnloaded = false;
        w.touchedUncertain = false;
        try {
            if (!kind.isClientAuthoritative(env)) {
                notClientAuthoritative = true;
                return;
            }
            float[] move = in.moveInput();
            ctrlXxa = move[0];
            ctrlZza = move[1];
            refreshDimensions();

            applyEventsBeforeTick();

            // ClientLevel.tickNonPassenger: setOldPosAndRot
            oldX = b.x;
            oldY = b.y;
            oldZ = b.z;

            if (cat == Category.BOAT) {
                boatTick();
            } else {
                livingTick();
            }
        } finally {
            touchedUnloaded = w.touchedUnloaded;
            touchedUncertain = w.touchedUncertain;
            w.touchedUnloaded |= prevUnloaded;
            w.touchedUncertain |= prevUncertain;
            w.standOnLava(false);
        }
    }

    /**
     * Recomputes the boat status the way a non-authoritative client tick does ({@code oldStatus =
     * status; status = getStatus()}); use it to seed {@link VehicleBody#status} when prediction
     * starts (e.g. on mount).
     */
    public void seedBoatStatus(VehicleBody body, VehicleEnv environment, CollisionWorld world) {
        this.b = body;
        this.env = environment;
        this.w = world;
        this.kind = body.kind;
        this.cat = kind.category();
        refreshDimensions();
        b.oldStatus = b.status;
        b.status = boatStatus();
    }

    /** {@code maxUpStep()} of a player-controlled vehicle: boats 0, living mounts {@code max(STEP_HEIGHT, 1)}. */
    public static float maxUpStep(VehicleKind kind, VehicleEnv env) {
        if (!kind.isLiving()) return 0.0F;
        return Math.max((float) env.stepHeight, 1.0F);
    }

    /** {@code PlayerRideableJumping.getPlayerJumpPendingScale}. */
    public static float jumpPendingScale(int jumpAmount) {
        return jumpAmount >= 90 ? 1.0F : 0.4F + 0.4F * jumpAmount / 90.0F;
    }

    /**
     * {@code PotentSulfurBlockEntity.LAUNCH_ENTITY_TICKER} for one geyser whose column AABB intersects
     * the vehicle. On the client this runs in {@code tickBlockEntities}, i.e. after the vehicle tick and
     * before the next one; call it between ticks. Vehicles are never passengers, so only the velocity
     * cap applies. {@code waterBlocks} = {@code sourceBlock.y - geyser.y - 1}.
     */
    public static void applyGeyser(VehicleBody body, int waterBlocks) {
        Vec3d v = body.delta;
        // checkFallDistanceAccumulation
        if (body.delta.y() > -0.5 && body.fallDistance > 1.0) body.fallDistance = 1.0;
        if (v.y() < 0.3F + waterBlocks * 0.1) {
            body.delta = body.delta.add(0.0, 0.2F, 0.0);
        }
    }

    // ==========================================================================================
    // events between ticks
    // ==========================================================================================

    private void applyEventsBeforeTick() {
        // 1) LocalPlayer.aiStep of the previous client tick (runs after that tick's vehicle tick)
        if (in.ridingJump != VehicleInput.NO_JUMP) {
            if (kind.isRideableJumping() && canJump(in.gameTime - 1L) && jumpCooldown() == 0) {
                onPlayerJump(in.ridingJump);
            } else {
                ridingJumpRejected = true;
            }
        }
        // 2) clientbound packets handled before this tick
        if (in.motionOverride != null) b.delta = in.motionOverride;
        if (in.standingSync != null) b.standing = in.standingSync;
        if (in.lastPoseChangeTickSync != null) b.lastPoseChangeTick = in.lastPoseChangeTickSync;
        if (in.sittingPoseSync != null) {
            b.sittingPose = in.sittingPoseSync;
            refreshDimensions();
        }
        if (in.dashSync != null) {
            b.dashing = in.dashSync;
            dashSynced();
        }
        if (in.boostSync) {
            b.boosting = true;
            b.boostTime = 0;
            b.boostTimeTotal = in.boostTimeTotal;
        }
    }

    // ==========================================================================================
    // Entity.baseTick (shared)
    // ==========================================================================================

    private void baseTick() {
        b.wasInPowderSnow = b.isInPowderSnow;
        b.isInPowderSnow = false;
        b.wasEyeInWater = b.eyesInWater;
        updateFluidInteraction();
        // updateSwimming: vehicles never sprint, so never swim
        if (b.isInLava()) b.fallDistance *= 0.5;
        b.firstTick = false;
    }

    private void updateFluidInteraction() {
        boolean pushed = cat != Category.NAUTILUS; // AbstractNautilus.isPushedByFluid
        Fluids.Tracker[] tr = Fluids.scan(w, box(), b.y + eyeHeight, McMath.floor(b.x), McMath.floor(b.z), !pushed);
        boolean inWater = tr[Fluids.WATER].inFluid();
        boolean inLava = tr[Fluids.LAVA].inFluid();
        b.waterHeight = tr[Fluids.WATER].height;
        b.lavaHeight = tr[Fluids.LAVA].height;
        b.eyesInWater = tr[Fluids.WATER].eyesInside;
        if (inWater) b.fallDistance = 0.0;
        b.wasTouchingWater = inWater;
        if (pushed) {
            if (inWater) b.delta = tr[Fluids.WATER].applyCurrentNonPlayer(b.delta, 0.014);
            if (inLava) b.delta = tr[Fluids.LAVA].applyCurrentNonPlayer(b.delta, env.fastLava ? 0.007 : 0.0023333333333333335);
        }
    }

    // ==========================================================================================
    // AbstractBoat
    // ==========================================================================================

    private void boatTick() {
        b.oldStatus = b.status;
        b.status = boatStatus();
        if (b.status != BoatStatus.UNDER_WATER && b.status != BoatStatus.UNDER_FLOWING_WATER) {
            b.outOfControlTicks = 0.0F;
        } else {
            b.outOfControlTicks++;
        }
        baseTick();
        // interpolation: none while locally controlled; first passenger is the player (paddles kept)
        floatBoat();
        controlBoat();
        move(b.delta);
        applyEffectsFromBlocks();
        applyEffectsFromBlocks();
    }

    private BoatStatus boatStatus() {
        BoatStatus water = boatUnderwater();
        if (water != null) {
            b.waterLevel = box().maxY();
            return water;
        }
        if (boatCheckInWater()) return BoatStatus.IN_WATER;
        float friction = boatGroundFriction();
        if (friction > 0.0F) {
            b.landFriction = friction;
            return BoatStatus.ON_LAND;
        }
        return BoatStatus.IN_AIR;
    }

    private BoatStatus boatUnderwater() {
        Box bb = box();
        double maxY = bb.maxY() + 0.001;
        int x0 = McMath.floor(bb.minX()), x1 = McMath.ceil(bb.maxX());
        int y0 = McMath.floor(bb.maxY()), y1 = McMath.ceil(maxY);
        int z0 = McMath.floor(bb.minZ()), z1 = McMath.ceil(bb.maxZ());
        boolean underWater = false;
        for (int x = x0; x < x1; x++) {
            for (int y = y0; y < y1; y++) {
                for (int z = z0; z < z1; z++) {
                    int s = w.state(x, y, z);
                    if (t.has(s, BlockTable.F_WATER) && maxY < y + Fluids.height(w, s, x, y, z)) {
                        if (!t.has(s, BlockTable.F_FLUID_SOURCE)) return BoatStatus.UNDER_FLOWING_WATER;
                        underWater = true;
                    }
                }
            }
        }
        return underWater ? BoatStatus.UNDER_WATER : null;
    }

    private boolean boatCheckInWater() {
        Box bb = box();
        int x0 = McMath.floor(bb.minX()), x1 = McMath.ceil(bb.maxX());
        int y0 = McMath.floor(bb.minY()), y1 = McMath.ceil(bb.minY() + 0.001);
        int z0 = McMath.floor(bb.minZ()), z1 = McMath.ceil(bb.maxZ());
        boolean inWater = false;
        b.waterLevel = -Double.MAX_VALUE;
        for (int x = x0; x < x1; x++) {
            for (int y = y0; y < y1; y++) {
                for (int z = z0; z < z1; z++) {
                    int s = w.state(x, y, z);
                    if (t.has(s, BlockTable.F_WATER)) {
                        float h = y + Fluids.height(w, s, x, y, z);
                        b.waterLevel = Math.max(h, b.waterLevel);
                        inWater |= bb.minY() < h;
                    }
                }
            }
        }
        return inWater;
    }

    /** {@code getGroundFriction}; NaN (0/0) when nothing is below, which reads as IN_AIR. */
    private float boatGroundFriction() {
        Box bb = box();
        Box test = new Box(bb.minX(), bb.minY() - 0.001, bb.minZ(), bb.maxX(), bb.minY(), bb.maxZ());
        int x0 = McMath.floor(test.minX()) - 1, x1 = McMath.ceil(test.maxX()) + 1;
        int y0 = McMath.floor(test.minY()) - 1, y1 = McMath.ceil(test.maxY()) + 1;
        int z0 = McMath.floor(test.minZ()) - 1, z1 = McMath.ceil(test.maxZ()) + 1;
        float friction = 0.0F;
        int count = 0;
        for (int x = x0; x < x1; x++) {
            for (int z = z0; z < z1; z++) {
                int edges = (x != x0 && x != x1 - 1 ? 0 : 1) + (z != z0 && z != z1 - 1 ? 0 : 1);
                if (edges == 2) continue;
                for (int y = y0; y < y1; y++) {
                    if (edges > 0 && (y == y0 || y == y1 - 1)) continue;
                    int s = w.state(x, y, z);
                    if ("lily_pad".equals(t.name(s))) continue;
                    double[] shape = noContextShape(s, x, z);
                    for (int i = 0; i < shape.length; i += 6) {
                        if (test.intersects(shape[i] + x, shape[i + 1] + y, shape[i + 2] + z, shape[i + 3] + x, shape[i + 4] + y, shape[i + 5] + z)) {
                            friction += t.friction(s);
                            count++;
                            break;
                        }
                    }
                }
            }
        }
        return friction / count;
    }

    /** {@code BlockState.getCollisionShape(level, pos)} with the empty collision context. */
    private double[] noContextShape(int state, int x, int z) {
        int f = t.flags(state);
        if ((f & BlockTable.F_POWDER_SNOW) != 0) return BlockTable.empty(); // no entity in the context
        if ((f & BlockTable.F_UNCERTAIN_SHAPE) != 0) w.touchedUncertain = true;
        double[] boxes = t.boxes(state); // scaffolding: stable shape (empty context isAbove == true)
        if ((f & BlockTable.F_OFFSET_SHAPE) != 0 && boxes.length > 0) {
            double[] off = t.offset(state, x, z);
            if (off != null) {
                double[] moved = boxes.clone();
                for (int i = 0; i < moved.length; i += 6) {
                    moved[i] += off[0]; moved[i + 1] += off[1]; moved[i + 2] += off[2];
                    moved[i + 3] += off[0]; moved[i + 4] += off[1]; moved[i + 5] += off[2];
                }
                return moved;
            }
        }
        return boxes;
    }

    /** {@code getWaterLevelAbove} (float result, uses {@code lastYd}). */
    private float boatWaterLevelAbove() {
        Box bb = box();
        int minX = McMath.floor(bb.minX()), maxX = McMath.ceil(bb.maxX());
        int minY = McMath.floor(bb.maxY()), maxY = McMath.ceil(bb.maxY() - b.lastYd);
        int minZ = McMath.floor(bb.minZ()), maxZ = McMath.ceil(bb.maxZ());
        outer:
        for (int y = minY; y < maxY; y++) {
            float blockHeight = 0.0F;
            for (int x = minX; x < maxX; x++) {
                for (int z = minZ; z < maxZ; z++) {
                    int s = w.state(x, y, z);
                    if (t.has(s, BlockTable.F_WATER)) {
                        blockHeight = Math.max(blockHeight, Fluids.height(w, s, x, y, z));
                    }
                    if (blockHeight >= 1.0F) continue outer;
                }
            }
            if (blockHeight < 1.0F) return y + blockHeight;
        }
        return maxY + 1;
    }

    private void floatBoat() {
        double vspeed = -boatGravity();
        double buoyancy = 0.0;
        float invFriction = 0.05F;
        if (b.oldStatus == BoatStatus.IN_AIR && b.status != BoatStatus.IN_AIR && b.status != BoatStatus.ON_LAND) {
            b.waterLevel = b.y + height * 1.0;
            double targetY = boatWaterLevelAbove() - height + 0.101;
            ctx();
            if (w.noCollision(box().move(0.0, targetY - b.y, 0.0))) {
                b.setPos(b.x, targetY, b.z);
                b.delta = b.delta.multiply(1.0, 0.0, 1.0);
                b.lastYd = 0.0;
            }
            b.status = BoatStatus.IN_WATER;
            return;
        }
        if (b.status == BoatStatus.IN_WATER) {
            buoyancy = (b.waterLevel - b.y) / height;
            invFriction = 0.9F;
        } else if (b.status == BoatStatus.UNDER_FLOWING_WATER) {
            vspeed = -7.0E-4;
            invFriction = 0.9F;
        } else if (b.status == BoatStatus.UNDER_WATER) {
            buoyancy = 0.01F;
            invFriction = 0.45F;
        } else if (b.status == BoatStatus.IN_AIR) {
            invFriction = 0.9F;
        } else if (b.status == BoatStatus.ON_LAND) {
            invFriction = b.landFriction;
            b.landFriction /= 2.0F; // controlled by a Player
        }
        Vec3d m = b.delta;
        b.delta = new Vec3d(m.x() * invFriction, m.y() + vspeed, m.z() * invFriction);
        b.deltaRotation *= invFriction;
        if (buoyancy > 0.0) {
            Vec3d d = b.delta;
            b.delta = new Vec3d(d.x(), (d.y() + buoyancy * (0.04 / 0.65)) * 0.75, d.z());
        }
    }

    private double boatGravity() {
        return env.noGravity ? 0.0 : 0.04;
    }

    private void controlBoat() {
        // isVehicle(): the controlling player is a passenger
        boolean left = in.left, right = in.right, up = in.forward, down = in.backward;
        float acceleration = 0.0F;
        if (left) b.deltaRotation--;
        if (right) b.deltaRotation++;
        if (right != left && !up && !down) acceleration += 0.005F;
        float newYRot = b.yRot + b.deltaRotation;
        if (Float.isFinite(newYRot)) b.yRot = newYRot; // setYRot (no modulo)
        if (up) acceleration += 0.04F;
        if (down) acceleration -= 0.005F;
        b.delta = b.delta.add(McMath.sin(-b.yRot * DEG) * acceleration, 0.0, McMath.cos(b.yRot * DEG) * acceleration);
        b.paddleLeft = right && !left || up;
        b.paddleRight = left && !right || up;
    }

    // ==========================================================================================
    // LivingEntity mounts
    // ==========================================================================================

    private void livingTick() {
        // Strider.tick before super.tick(): suffocation from the previous tick's state
        if (cat == Category.STRIDER) {
            if (!env.noAi) {
                int inside = w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z));
                int[] on = onPos(0.2F);
                int onState = w.state(on[0], on[1], on[2]);
                boolean warm = isLavaBlock(inside) || isLavaBlock(onState) || b.lavaHeight > 0.0;
                b.suffocating = !warm;
            } else {
                b.suffocating = env.suffocatingSynced;
            }
        }

        baseTick();

        // LivingEntity.aiStep
        Vec3d m = b.delta;
        double dx = m.x(), dy = m.y(), dz = m.z();
        if (Math.abs(m.x()) < 0.003) dx = 0.0;
        if (Math.abs(m.z()) < 0.003) dz = 0.0;
        if (Math.abs(m.y()) < 0.003) dy = 0.0;
        b.delta = new Vec3d(dx, dy, dz);
        // applyInput / jump: the mob's own xxa/zza/jumping are zero on the client
        if (env.slowFalling || env.levitation >= 0) b.fallDistance = 0.0;
        if (env.alive) {
            travelRidden();
        } else if (!env.noAi) {
            travel(Vec3d.ZERO); // dying but still controlled: travel(own input)
        }
        applyEffectsFromBlocks();

        // tick() tails, innermost class first
        if (cat == Category.HORSE || cat == Category.CAMEL) horseTickTail();
        if (cat == Category.CAMEL) camelTickTail();
        if (cat == Category.NAUTILUS) nautilusTickTail();
        if (cat == Category.STRIDER) floatStrider();
    }

    private boolean isLavaBlock(int state) {
        return t.has(state, BlockTable.F_LAVA) && t.has(state, BlockTable.F_LIQUID_BLOCK);
    }

    private void travelRidden() {
        Vec3d riddenInput = riddenInput();
        tickRidden(riddenInput);
        b.speed = riddenSpeed();
        travel(riddenInput);
    }

    private Vec3d riddenInput() {
        switch (cat) {
            case HORSE:
                return horseRiddenInput();
            case CAMEL:
                return refuseToMove(in.gameTime) ? Vec3d.ZERO : horseRiddenInput();
            case PIG:
            case STRIDER:
                return new Vec3d(0.0, 0.0, 1.0);
            case HAPPY_GHAST: {
                float[] suf = lookInput();
                float up = suf[1];
                if (in.jump) up += 0.5F;
                return new Vec3d(ctrlXxa, up, suf[0]).scale(3.9F * env.flyingSpeed);
            }
            case NAUTILUS: {
                float[] suf = lookInput();
                return new Vec3d(ctrlXxa, suf[1], suf[0]);
            }
            default:
                return Vec3d.ZERO;
        }
    }

    /** Shared ghast/nautilus look-relative input: {forward, up}. */
    private float[] lookInput() {
        float forward = 0.0F, up = 0.0F;
        if (ctrlZza != 0.0F) {
            float forwardLook = McMath.cos(in.xRot * DEG);
            float upLook = -McMath.sin(in.xRot * DEG);
            if (ctrlZza < 0.0F) {
                forwardLook *= -0.5F;
                upLook *= -0.5F;
            }
            up = upLook;
            forward = forwardLook;
        }
        return new float[]{forward, up};
    }

    private Vec3d horseRiddenInput() {
        if (b.onGround && b.jumpPendingScale == 0.0F && b.standing && !b.allowStandSliding) return Vec3d.ZERO;
        float sideways = ctrlXxa * 0.5F;
        float forward = ctrlZza;
        if (forward <= 0.0F) forward *= 0.25F;
        return new Vec3d(sideways, 0.0, forward);
    }

    private void tickRidden(Vec3d riddenInput) {
        switch (cat) {
            case HORSE -> horseTickRidden(in.yRot, in.xRot * 0.5F, riddenInput);
            case CAMEL -> {
                boolean refuse = refuseToMove(in.gameTime);
                horseTickRidden(refuse ? b.yRot : in.yRot, refuse ? b.xRot : in.xRot * 0.5F, riddenInput);
                if (ctrlZza > 0.0F && camelSitting() && !inPoseTransition(in.gameTime)) camelStandUp();
            }
            case PIG, STRIDER -> {
                setRot(in.yRot, in.xRot * 0.5F);
                // ItemBasedSteering.tickBoost
                if (b.boosting && b.boostTime++ > b.boostTimeTotal) b.boosting = false;
            }
            case HAPPY_GHAST -> {
                float yRot = b.yRot;
                float diff = McMath.wrapDegrees(in.yRot - yRot);
                yRot += diff * 0.08F;
                setRot(yRot, in.xRot * 0.5F);
            }
            case NAUTILUS -> {
                float yRot = b.yRot;
                float diff = McMath.wrapDegrees(in.yRot - yRot);
                yRot += diff * 0.5F;
                setRot(yRot, in.xRot * 0.5F);
                if (b.jumpPendingScale > 0.0F) nautilusRidersJump(b.jumpPendingScale);
                b.jumpPendingScale = 0.0F;
            }
            default -> {
            }
        }
    }

    private void horseTickRidden(float yRot, float xRot, Vec3d riddenInput) {
        setRot(yRot, xRot);
        if (b.onGround) {
            // the mount's own jumping flag is always false on the client
            if (b.jumpPendingScale > 0.0F) {
                if (cat == Category.CAMEL) camelRidersJump(b.jumpPendingScale);
                else horseRidersJump(b.jumpPendingScale, riddenInput);
            }
            b.jumpPendingScale = 0.0F;
        }
    }

    private float riddenSpeed() {
        return switch (cat) {
            case HORSE -> (float) env.movementSpeed;
            case CAMEL -> {
                float bonus = in.controllerSprinting && b.dashCooldown == 0 ? 0.1F : 0.0F;
                yield (float) env.movementSpeed + bonus;
            }
            case PIG -> (float) (env.movementSpeed * 0.225 * boostFactor());
            case STRIDER -> (float) (striderSpeedAttribute() * (b.suffocating ? 0.35F : 0.55F) * boostFactor());
            case NAUTILUS -> b.wasTouchingWater ? 0.0325F * (float) env.movementSpeed : 0.02F * (float) env.movementSpeed;
            default -> b.speed; // LivingEntity.getRiddenSpeed = getSpeed()
        };
    }

    private double striderSpeedAttribute() {
        return b.suffocating ? env.suffocatingSpeed() : env.movementSpeed;
    }

    private float boostFactor() {
        return b.boosting ? 1.0F + 1.15F * McMath.sin((float) b.boostTime / b.boostTimeTotal * (float) Math.PI) : 1.0F;
    }

    // ---- PlayerRideableJumping ----

    private boolean canJump(long gameTime) {
        return switch (cat) {
            case HORSE, NAUTILUS -> env.saddled;
            case CAMEL -> !refuseToMove(gameTime) && env.saddled;
            default -> false;
        };
    }

    private int jumpCooldown() {
        return cat == Category.CAMEL || cat == Category.NAUTILUS ? b.dashCooldown : 0;
    }

    private void onPlayerJump(int jumpAmount) {
        switch (cat) {
            case HORSE -> horseOnPlayerJump(jumpAmount);
            case CAMEL -> {
                if (env.saddled && b.dashCooldown <= 0 && b.onGround) horseOnPlayerJump(jumpAmount);
            }
            case NAUTILUS -> {
                if (env.saddled && b.dashCooldown <= 0) b.jumpPendingScale = jumpPendingScale(jumpAmount);
            }
            default -> {
            }
        }
    }

    private void horseOnPlayerJump(int jumpAmount) {
        if (!env.saddled) return;
        if (jumpAmount < 0) {
            jumpAmount = 0;
        } else {
            b.allowStandSliding = true;
            // standIfPossible: canPerformRearing && isEffectiveAi (client: !NoAI)
            if (kind.canPerformRearing() && !env.noAi) {
                b.standing = true;
                b.standCounter = 20;
            }
        }
        b.jumpPendingScale = jumpPendingScale(jumpAmount);
    }

    private void horseRidersJump(float amount, Vec3d riddenInput) {
        double impulse = jumpPower(amount);
        Vec3d m = b.delta;
        b.delta = new Vec3d(m.x(), impulse, m.z());
        if (riddenInput.z() > 0.0) {
            float sin = McMath.sin(b.yRot * DEG);
            float cos = McMath.cos(b.yRot * DEG);
            b.delta = b.delta.add(-0.4F * sin * amount, 0.0, 0.4F * cos * amount);
        }
    }

    private void camelRidersJump(float amount) {
        double jumpMomentum = jumpPower(1.0F);
        Vec3d push = McMath.viewVector(b.xRot, b.yRot)
                .multiply(1.0, 0.0, 1.0)
                .normalize()
                .scale(22.2222F * amount * env.movementSpeed * livingBlockSpeedFactor())
                .add(0.0, 1.4285F * amount * jumpMomentum, 0.0);
        b.delta = b.delta.add(push);
        b.dashCooldown = 55;
        setDashing(true);
    }

    private void nautilusRidersJump(float amount) {
        Vec3d look = McMath.viewVector(in.xRot, in.yRot); // controller.getLookAngle()
        b.delta = b.delta.add(look.scale((b.wasTouchingWater ? 1.2F : 0.5F) * amount * env.movementSpeed * livingBlockSpeedFactor()));
        b.dashCooldown = 40;
        setDashing(true);
    }

    private float jumpPower(float multiplier) {
        float boost = env.jumpBoost >= 0 ? 0.1F * (env.jumpBoost + 1.0F) : 0.0F;
        return (float) env.jumpStrength * multiplier * blockJumpFactor() + boost;
    }

    private float blockJumpFactor() {
        float here = t.jumpFactor(w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z)));
        int[] below = onPos(0.500001F);
        float under = t.jumpFactor(w.state(below[0], below[1], below[2]));
        return here == 1.0 ? under : here;
    }

    /** Local {@code setDashing}: SynchedEntityData.set fires onSyncedDataUpdated only on change. */
    private void setDashing(boolean dashing) {
        if (b.dashing == dashing) return;
        b.dashing = dashing;
        dashSynced();
    }

    /** Camel/nautilus {@code onSyncedDataUpdated(DASH)}. */
    private void dashSynced() {
        if (!b.firstTick && b.dashCooldown == 0) {
            if (cat == Category.CAMEL) b.dashCooldown = 55;
            else if (cat == Category.NAUTILUS) b.dashCooldown = 40;
        }
    }

    // ---- tick tails ----

    private void horseTickTail() {
        if (b.standCounter > 0 && --b.standCounter <= 0) {
            b.standing = false;
            b.standCounter = 0;
        }
        if (!b.standing) b.allowStandSliding = false;
    }

    private void camelTickTail() {
        if (b.dashing && b.dashCooldown < 50 && (b.onGround || b.wasTouchingWater || b.isInLava())) setDashing(false);
        if (b.dashCooldown > 0) b.dashCooldown--;
        if (camelSitting() && b.wasTouchingWater) {
            // standUpInstantly
            b.sittingPose = false;
            b.lastPoseChangeTick = Math.max(0L, in.gameTime - 52L - 1L);
            refreshDimensions();
        }
    }

    private void nautilusTickTail() {
        if (b.dashing && b.dashCooldown < 35) setDashing(false);
        if (b.dashCooldown > 0) b.dashCooldown--;
    }

    private void floatStrider() {
        if (!b.isInLava()) return;
        int bx = McMath.floor(b.x), by = McMath.floor(b.y), bz = McMath.floor(b.z);
        if (b.y > by + 0.5 - 1.0E-5F && !t.has(w.state(bx, by + 1, bz), BlockTable.F_LAVA)) {
            b.onGround = true;
            checkSupportingBlock(true, null);
        } else {
            b.delta = b.delta.scale(0.5).add(0.0, 0.05, 0.0);
        }
    }

    // ---- camel pose ----

    private boolean camelSitting() {
        return b.lastPoseChangeTick < 0L;
    }

    private boolean inPoseTransition(long gameTime) {
        long poseTime = gameTime - Math.abs(b.lastPoseChangeTick);
        return poseTime < (camelSitting() ? 40 : 52);
    }

    private boolean refuseToMove(long gameTime) {
        return cat == Category.CAMEL && (camelSitting() || inPoseTransition(gameTime));
    }

    private void camelStandUp() {
        if (!camelSitting()) return;
        b.sittingPose = false;
        b.lastPoseChangeTick = in.gameTime;
        refreshDimensions();
    }

    // ==========================================================================================
    // LivingEntity.travel
    // ==========================================================================================

    private void travel(Vec3d input) {
        if (cat == Category.HAPPY_GHAST) {
            travelFlying(input);
            return;
        }
        if (cat == Category.CAMEL && refuseToMove(in.gameTime) && b.onGround) {
            b.delta = b.delta.multiply(0.0, 1.0, 0.0);
            input = input.multiply(0.0, 1.0, 0.0);
        }
        int here = w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z));
        boolean standOnFluid = cat == Category.STRIDER && t.has(here, BlockTable.F_LAVA);
        if ((b.wasTouchingWater || b.isInLava()) && !standOnFluid) {
            travelInFluid(input);
        } else {
            travelInAir(input);
        }
    }

    /** HappyGhast.travel -> travelFlying(input, s, s, s). */
    private void travelFlying(Vec3d input) {
        float s = (float) env.flyingSpeed * 5.0F / 3.0F;
        if (b.wasTouchingWater) {
            moveRelative(s, input);
            move(b.delta);
            b.delta = b.delta.scale(0.8F);
        } else if (b.isInLava()) {
            moveRelative(s, input);
            move(b.delta);
            b.delta = b.delta.scale(0.5);
        } else {
            moveRelative(s, input);
            move(b.delta);
            b.delta = b.delta.scale(0.91F);
        }
    }

    private void travelInAir(Vec3d input) {
        int[] posBelow = onPos(0.500001F);
        float blockFriction = b.onGround
                ? McMath.computeModifiedFriction(t.friction(w.state(posBelow[0], posBelow[1], posBelow[2])), (float) env.frictionModifier)
                : 1.0F;
        // handleRelativeFrictionAndCalculateMovement
        moveRelative(frictionInfluencedSpeed(blockFriction), input);
        b.delta = handleOnClimbable(b.delta);
        move(b.delta);
        Vec3d movement = b.delta;
        if (b.horizontalCollision && (onClimbable() || b.wasInPowderSnow && env.canWalkOnPowderSnow)) {
            movement = new Vec3d(movement.x(), 0.2, movement.z());
        }
        double movementY = movement.y();
        if (env.levitation >= 0) {
            movementY += (0.05 * (env.levitation + 1) - movement.y()) * 0.2;
        } else if (w.view().state(posBelow[0], posBelow[1], posBelow[2]) != BlockView.UNLOADED) {
            movementY -= effectiveGravity();
        } else if (b.y > env.worldMinY) {
            movementY = -0.1;
        } else {
            movementY = 0.0;
        }
        float airDragModifier = (float) env.airDragModifier;
        float airDrag = McMath.computeModifiedFriction(0.91F, airDragModifier);
        float friction = blockFriction * airDrag;
        float verticalFriction = McMath.computeModifiedFriction(0.98F, airDragModifier);
        b.delta = new Vec3d(movement.x() * friction, movementY * verticalFriction, movement.z() * friction);
    }

    private float frictionInfluencedSpeed(float blockFriction) {
        if (b.onGround) {
            return blockFriction > 0.6 ? b.speed * (0.21600002F / (blockFriction * blockFriction * blockFriction)) : b.speed;
        }
        return b.speed * 0.1F; // getFlyingSpeed with a Player controller
    }

    private void travelInFluid(Vec3d input) {
        boolean isFalling = b.delta.y() <= 0.0;
        double oldY = b.y;
        double baseGravity = effectiveGravity();
        if (b.wasTouchingWater) {
            if (cat == Category.NAUTILUS) {
                // AbstractNautilus.travelInWater
                moveRelative(b.speed, input);
                move(b.delta);
                b.delta = b.delta.scale(0.9);
            } else {
                travelInWater(input, baseGravity, isFalling, oldY);
            }
            // floatInWaterWhileRidden
            if (kind.floatsWhileRidden() && b.waterHeight > fluidJumpThreshold()) {
                b.delta = b.delta.add(0.0, 0.04F, 0.0);
            }
        } else {
            moveRelative(0.02F, input);
            move(b.delta);
            if (b.lavaHeight <= fluidJumpThreshold()) {
                b.delta = b.delta.multiply(0.5, 0.8F, 0.5);
                b.delta = fluidFallingAdjusted(baseGravity, isFalling, b.delta);
            } else {
                b.delta = b.delta.scale(0.5);
            }
            if (baseGravity != 0.0) b.delta = b.delta.add(0.0, -baseGravity / 4.0, 0.0);
            jumpOutOfFluid(oldY);
        }
    }

    private void travelInWater(Vec3d input, double baseGravity, boolean isFalling, double oldY) {
        float slowDown = env.vehicleSprinting ? 0.9F : kind.waterSlowDown();
        float speed = 0.02F;
        float waterWalker = (float) env.waterMovementEfficiency;
        if (!b.onGround) waterWalker *= 0.5F;
        if (waterWalker > 0.0F) {
            slowDown += (0.54600006F - slowDown) * waterWalker;
            speed += (b.speed - speed) * waterWalker;
        }
        if (env.dolphinsGrace) slowDown = 0.96F;
        moveRelative(speed, input);
        move(b.delta);
        Vec3d movement = b.delta;
        if (b.horizontalCollision && onClimbable()) movement = new Vec3d(movement.x(), 0.2, movement.z());
        movement = movement.multiply(slowDown, 0.8F, slowDown);
        b.delta = fluidFallingAdjusted(baseGravity, isFalling, movement);
        jumpOutOfFluid(oldY);
    }

    private Vec3d fluidFallingAdjusted(double baseGravity, boolean isFalling, Vec3d movement) {
        if (baseGravity != 0.0 && !env.vehicleSprinting) {
            double yd;
            if (isFalling && Math.abs(movement.y() - 0.005) >= 0.003 && Math.abs(movement.y() - baseGravity / 16.0) < 0.003) {
                yd = -0.003;
            } else {
                yd = movement.y() - baseGravity / 16.0;
            }
            return new Vec3d(movement.x(), yd, movement.z());
        }
        return movement;
    }

    private void jumpOutOfFluid(double oldY) {
        Vec3d m = b.delta;
        if (b.horizontalCollision && isFree(m.x(), m.y() + 0.6F - b.y + oldY, m.z())) {
            b.delta = new Vec3d(m.x(), 0.3F, m.z());
        }
    }

    private boolean isFree(double xa, double ya, double za) {
        Box moved = box().move(xa, ya, za);
        ctx();
        return w.noCollision(moved) && !w.containsAnyLiquid(moved);
    }

    private void moveRelative(float speed, Vec3d input) {
        b.delta = b.delta.add(McMath.inputVector(input.x(), input.y(), input.z(), speed, b.yRot));
    }

    private Vec3d handleOnClimbable(Vec3d delta) {
        if (!onClimbable()) return delta;
        b.fallDistance = 0.0;
        double xd = McMath.clamp(delta.x(), -0.15F, 0.15F);
        double zd = McMath.clamp(delta.z(), -0.15F, 0.15F);
        double yd = Math.max(delta.y(), -0.15F);
        return new Vec3d(xd, yd, zd); // the ladder-hold rule only applies to players
    }

    /** {@code LivingEntity.onClimbable}; AbstractHorse and HappyGhast override it to false. */
    private boolean onClimbable() {
        if (cat == Category.HORSE || cat == Category.CAMEL || cat == Category.HAPPY_GHAST) return false;
        int x = McMath.floor(b.x), y = McMath.floor(b.y), z = McMath.floor(b.z);
        int state = w.state(x, y, z);
        if (t.has(state, BlockTable.F_CLIMBABLE)) return true;
        if (t.has(state, BlockTable.F_TRAPDOOR) && t.has(state, BlockTable.F_TRAPDOOR_OPEN)) {
            int below = w.state(x, y - 1, z);
            return t.has(below, BlockTable.F_LADDER) && t.facing(below) == t.facing(state);
        }
        return false;
    }

    private double effectiveGravity() {
        if (cat == Category.BOAT) return boatGravity();
        double gravity = env.noGravity ? 0.0 : env.gravity;
        boolean falling = b.delta.y() <= 0.0;
        return falling && env.slowFalling ? Math.min(gravity, 0.01) : gravity;
    }

    private double fluidJumpThreshold() {
        return eyeHeight < 0.4 ? 0.0 : 0.4;
    }

    private void setRot(float yRot, float xRot) {
        float y = yRot % 360.0F;
        if (Float.isFinite(y)) b.yRot = y;
        float x = xRot % 360.0F;
        if (Float.isFinite(x)) b.xRot = Math.clamp(x % 360.0F, -90.0F, 90.0F);
    }

    // ==========================================================================================
    // Entity.move
    // ==========================================================================================

    private void move(Vec3d delta) {
        if (b.stuck.lengthSqr() > 1.0E-7) {
            delta = delta.multiply(b.stuck);
            b.stuck = Vec3d.ZERO;
            b.delta = Vec3d.ZERO;
        }
        // maybeBackOffFromEdge only applies to players
        ctx();
        Vec3d movement = Collisions.collide(w, box(), delta, b.onGround, maxUpStep(kind, env));
        double movementLength = movement.lengthSqr();
        if (movementLength > 1.0E-7 || delta.lengthSqr() - movementLength < 1.0E-7) {
            if (b.fallDistance != 0.0 && movementLength >= 1.0) fallDistanceClip(movement);
            double fx = b.x, fy = b.y, fz = b.z;
            b.setPos(fx + movement.x(), fy + movement.y(), fz + movement.z());
            movements.add(new double[]{fx, fy, fz, b.x, b.y, b.z, delta.x(), delta.y(), delta.z()});
        }

        boolean xCollision = !McMath.equal(delta.x(), movement.x());
        boolean zCollision = !McMath.equal(delta.z(), movement.z());
        b.horizontalCollision = xCollision || zCollision;
        boolean movedVertically = Math.abs(delta.y()) > 0.0;
        // local instance is authoritative: always recompute vertical collision and ground state
        b.verticalCollision = delta.y() != movement.y();
        b.verticalCollisionBelow = b.verticalCollision && delta.y() < 0.0;
        b.onGround = b.verticalCollisionBelow;
        checkSupportingBlock(b.onGround, movement);
        // minorHorizontalCollision: false for non-players

        int[] effectPos = onPos(0.2F);
        int effectState = w.state(effectPos[0], effectPos[1], effectPos[2]);
        checkFallDamage(movement.y());

        if (movedVertically && b.verticalCollision || b.horizontalCollision) {
            restituteMovementAfterCollisions(effectState, xCollision, zCollision, movement);
        }

        float factor = blockSpeedFactor();
        b.delta = b.delta.multiply(factor, 1.0, factor);
    }

    private void checkFallDamage(double ya) {
        switch (cat) {
            case BOAT -> {
                b.lastYd = b.delta.y();
                // the boat is not a passenger
                if (b.onGround) {
                    b.fallDistance = 0.0;
                } else if (!t.has(w.state(McMath.floor(b.x), McMath.floor(b.y) - 1, McMath.floor(b.z)), BlockTable.F_WATER) && ya < 0.0) {
                    b.fallDistance -= (float) ya;
                }
            }
            case HAPPY_GHAST -> {
            }
            case STRIDER -> {
                if (b.isInLava()) b.fallDistance = 0.0;
                else livingCheckFallDamage(ya);
            }
            default -> livingCheckFallDamage(ya);
        }
    }

    private void livingCheckFallDamage(double ya) {
        if (!b.wasTouchingWater) updateFluidInteraction();
        if (!b.wasTouchingWater && ya < 0.0) b.fallDistance -= (float) ya;
        if (b.onGround) b.fallDistance = 0.0;
    }

    /**
     * Approximation of the {@code level.clip(FALLDAMAGE_RESETTING, WATER)} ray in {@code Entity.move}:
     * resets the fall distance when the movement ray hits a #fall_damage_resetting block (as a full
     * cube) or a water fluid shape.
     */
    private void fallDistanceClip(Vec3d movement) {
        fallClipApproximated = true;
        double dist = Math.min(movement.length(), 8.0);
        Vec3d dir = movement.normalize();
        double fx = b.x, fy = b.y, fz = b.z;
        double tx = fx + dir.x() * dist, ty = fy + dir.y() * dist, tz = fz + dir.z() * dist;
        int x0 = McMath.floor(Math.min(fx, tx)), x1 = McMath.floor(Math.max(fx, tx));
        int y0 = McMath.floor(Math.min(fy, ty)), y1 = McMath.floor(Math.max(fy, ty));
        int z0 = McMath.floor(Math.min(fz, tz)), z1 = McMath.floor(Math.max(fz, tz));
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    int s = w.state(x, y, z);
                    double top;
                    if (t.has(s, BlockTable.F_CLIMBABLE) || t.has(s, BlockTable.F_BERRY_BUSH) || t.has(s, BlockTable.F_COBWEB)) {
                        top = 1.0;
                    } else if (t.has(s, BlockTable.F_WATER)) {
                        top = Fluids.height(w, s, x, y, z);
                    } else {
                        continue;
                    }
                    Box cell = new Box(x, y, z, x + 1.0, y + top, z + 1.0);
                    if (cell.rayIntersect(fx, fy, fz, dir.x(), dir.y(), dir.z(), dist) >= 0.0) {
                        b.fallDistance = 0.0;
                        return;
                    }
                }
            }
        }
    }

    private float blockSpeedFactor() {
        float entity = entityBlockSpeedFactor();
        return cat == Category.BOAT ? entity : lerpF((float) env.movementEfficiency, entity, 1.0F);
    }

    private float livingBlockSpeedFactor() {
        return lerpF((float) env.movementEfficiency, entityBlockSpeedFactor(), 1.0F);
    }

    private static float lerpF(float delta, float start, float end) {
        return start + delta * (end - start);
    }

    private float entityBlockSpeedFactor() {
        int state = w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z));
        float here = t.speedFactor(state);
        if (!t.has(state, BlockTable.F_WATER_BLOCK) && !t.has(state, BlockTable.F_BUBBLE_COLUMN)) {
            if (here == 1.0) {
                int[] below = onPos(0.500001F);
                return t.speedFactor(w.state(below[0], below[1], below[2]));
            }
            return here;
        }
        return here;
    }

    private void restituteMovementAfterCollisions(int effectState, boolean xCollision, boolean zCollision, Vec3d movement) {
        boolean living = cat != Category.BOAT;
        double restitution = living ? env.bounciness : 0.0; // isSuppressingBounce: vehicles never sneak
        Vec3d current = b.delta;
        Vec3d after = current;
        if (xCollision) after = after.withX(-current.x() * restitution);
        if (zCollision) after = after.withZ(-current.z() * restitution);
        if (b.verticalCollision) {
            if (b.verticalCollisionBelow) {
                if (!(-current.y() < effectiveGravity()) && !t.has(effectState, BlockTable.F_SUPPRESSES_BOUNCE)) {
                    float blockBounciness = t.bounce(effectState);
                    if (!living) blockBounciness *= 0.8F;
                    restitution = Math.max(restitution, blockBounciness);
                } else {
                    restitution = 0.0;
                }
            }
            double gravityCompensation;
            double effectiveDrag;
            if (restitution > 0.0) {
                double portion = movement.y() / current.y();
                gravityCompensation = portion * effectiveGravity();
                effectiveDrag = McMath.lerp(portion, 1.0, airDrag());
            } else {
                gravityCompensation = 0.0;
                effectiveDrag = 1.0;
            }
            after = after.withY((gravityCompensation - current.y()) * effectiveDrag * restitution);
        }
        b.delta = after;
    }

    /** {@code getAirDrag}: boats 1.0F, living mounts computeModifiedFriction(0.98F, AIR_DRAG_MODIFIER). */
    private float airDrag() {
        if (cat == Category.BOAT) return 1.0F;
        return McMath.computeModifiedFriction(0.98F, (float) env.airDragModifier);
    }

    private void checkSupportingBlock(boolean onGround, Vec3d movement) {
        if (onGround) {
            Box bb = box();
            Box test = new Box(bb.minX(), bb.minY() - 1.0E-6, bb.minZ(), bb.maxX(), bb.minY(), bb.maxZ());
            ctx();
            int[] support = w.findSupportingBlock(test, b.x, b.y, b.z);
            if (support != null || b.onGroundNoBlocks) {
                b.supportingBlock = support;
            } else if (movement != null) {
                support = w.findSupportingBlock(test.move(-movement.x(), 0.0, -movement.z()), b.x, b.y, b.z);
                b.supportingBlock = support;
            }
            b.onGroundNoBlocks = support == null;
        } else {
            b.onGroundNoBlocks = false;
            b.supportingBlock = null;
        }
    }

    /** {@code Entity.getOnPos(offset)}. */
    private int[] onPos(float offset) {
        int[] s = b.supportingBlock;
        if (s != null) {
            if (!(offset > 1.0E-5F)) return s;
            int below = w.state(s[0], s[1], s[2]);
            boolean keep = (offset <= 0.5 && t.has(below, BlockTable.F_FENCE)) || t.has(below, BlockTable.F_WALL_OR_GATE);
            return keep ? s : new int[]{s[0], McMath.floor(b.y - offset), s[2]};
        }
        return new int[]{McMath.floor(b.x), McMath.floor(b.y - offset), McMath.floor(b.z)};
    }

    // ==========================================================================================
    // Entity.applyEffectsFromBlocks
    // ==========================================================================================

    private void applyEffectsFromBlocks() {
        if (movements.isEmpty()) {
            movements.add(new double[]{oldX, oldY, oldZ, b.x, b.y, b.z, Double.NaN, 0, 0});
        } else {
            double[] last = movements.get(movements.size() - 1);
            double ddx = last[3] - b.x, ddy = last[4] - b.y, ddz = last[5] - b.z;
            if (ddx * ddx + ddy * ddy + ddz * ddz > 9.9999994E-11F) {
                movements.add(new double[]{last[3], last[4], last[5], b.x, b.y, b.z, Double.NaN, 0, 0});
            }
        }

        if (b.onGround) {
            int[] p = onPos(0.2F);
            int s = w.state(p[0], p[1], p[2]);
            if (t.has(s, BlockTable.F_SLIME)) {
                double absDy = Math.abs(b.delta.y());
                if (absDy < 0.1) { // vehicles are never "stepping carefully"
                    double sc = 0.4 + absDy * 0.2;
                    b.delta = b.delta.multiply(sc, 1.0, sc);
                }
            }
        }

        visited.clear();
        for (double[] mv : movements) {
            double px = mv[0], py = mv[1], pz = mv[2];
            double tx = mv[3] - px, ty = mv[4] - py, tz = mv[5] - pz;
            if (!Double.isNaN(mv[6]) && tx * tx + ty * ty + tz * tz > 0.0) {
                int[] order = Math.abs(mv[6]) < Math.abs(mv[8]) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
                for (int axis : order) {
                    double am = axis == 0 ? tx : axis == 1 ? ty : tz;
                    if (am == 0.0) continue;
                    double nx = px + (axis == 0 ? am : 0), ny = py + (axis == 1 ? am : 0), nz = pz + (axis == 2 ? am : 0);
                    insideSegment(px, py, pz, nx, ny, nz);
                    px = nx;
                    py = ny;
                    pz = nz;
                }
            } else {
                insideSegment(mv[0], mv[1], mv[2], mv[3], mv[4], mv[5]);
            }
        }
        visited.clear();
        // movementThisTick is consumed: a second call (boats) falls back to oldPosition -> position
        movements.clear();
    }

    private void insideSegment(double fx, double fy, double fz, double tx, double ty, double tz) {
        float hw = width / 2.0F;
        float h = height;
        double d = 1.0E-5F;
        Box target = new Box(tx - hw, ty, tz - hw, tx + hw, ty + h, tz + hw).deflate(d);
        Box from = new Box(fx - hw, fy, fz - hw, fx + hw, fy + h, fz + hw).deflate(d);
        Box sweep = target.union(from);
        double dist2 = (tx - fx) * (tx - fx) + (ty - fy) * (ty - fy) + (tz - fz) * (tz - fz);
        boolean movedFar = dist2 > 0.9999900000002526 * 0.9999900000002526;
        int x0 = McMath.floor(sweep.minX()), x1 = McMath.floor(sweep.maxX());
        int y0 = McMath.floor(sweep.minY()), y1 = McMath.floor(sweep.maxY());
        int z0 = McMath.floor(sweep.minZ()), z1 = McMath.floor(sweep.maxZ());
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    int state = w.state(x, y, z);
                    if (t.has(state, BlockTable.F_AIR)) continue;
                    int f = t.flags(state);
                    if ((f & (BlockTable.F_COBWEB | BlockTable.F_BERRY_BUSH | BlockTable.F_POWDER_SNOW | BlockTable.F_HONEY | BlockTable.F_BUBBLE_COLUMN)) == 0) {
                        continue;
                    }
                    if ((f & BlockTable.F_POWDER_SNOW) != 0) {
                        ctx();
                        double[] shape = w.shapeAt(state, x, y, z);
                        if (shape.length > 0) {
                            boolean hit = false;
                            for (int i = 0; i < shape.length && !hit; i += 6) {
                                hit = sweep.intersects(shape[i] + x, shape[i + 1] + y, shape[i + 2] + z, shape[i + 3] + x, shape[i + 4] + y, shape[i + 5] + z);
                            }
                            if (!hit) continue;
                        }
                    }
                    long key = ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
                    if (!visited.add(key)) continue;
                    boolean precise = movedFar || target.intersects(x, y, z, x + 1, y + 1, z + 1);
                    entityInside(state, f, x, y, z, precise);
                }
            }
        }
    }

    private void entityInside(int state, int f, int x, int y, int z, boolean precise) {
        boolean living = cat != Category.BOAT;
        if ((f & BlockTable.F_COBWEB) != 0) {
            b.fallDistance = 0.0;
            b.stuck = living && env.weaving ? new Vec3d(0.5, 0.25, 0.5) : new Vec3d(0.25, 0.05F, 0.25);
        } else if ((f & BlockTable.F_BERRY_BUSH) != 0) {
            if (living) { // LivingEntity, not fox/bee
                b.fallDistance = 0.0;
                b.stuck = new Vec3d(0.8F, 0.75, 0.8F);
            }
        } else if ((f & BlockTable.F_POWDER_SNOW) != 0) {
            int inside = w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z));
            if (!living || t.has(inside, BlockTable.F_POWDER_SNOW)) {
                b.fallDistance = 0.0;
                b.stuck = new Vec3d(0.9F, 1.5, 0.9F);
            }
            b.isInPowderSnow = true;
        } else if ((f & BlockTable.F_HONEY) != 0) {
            honeySlide(x, y, z);
        } else if ((f & BlockTable.F_BUBBLE_COLUMN) != 0) {
            if (!precise) return;
            int above = w.state(x, y + 1, z);
            boolean nothingAbove = noContextShape(above, x, z).length == 0 && !t.isFluid(above);
            boolean down = (f & BlockTable.F_BUBBLE_DRAG_DOWN) != 0;
            Vec3d m = b.delta;
            if (nothingAbove) {
                if (cat == Category.BOAT) {
                    boatAboveBubbleColumn = true; // AbstractBoat.onAboveBubbleColumn: server-side only
                } else {
                    b.delta = new Vec3d(m.x(), down ? Math.max(-0.9, m.y() - 0.03) : Math.min(1.8, m.y() + 0.1), m.z());
                }
            } else {
                b.delta = new Vec3d(m.x(), down ? Math.max(-0.3, m.y() - 0.03) : Math.min(0.7, m.y() + 0.06), m.z());
                b.fallDistance = 0.0;
            }
        }
    }

    private void honeySlide(int x, int y, int z) {
        if (b.onGround) return;
        if (b.y > y + 0.9375 - 1.0E-7) return;
        double oldDy = b.delta.y() / 0.98F + 0.08;
        if (oldDy >= -0.08) return;
        double ddx = Math.abs(x + 0.5 - b.x);
        double ddz = Math.abs(z + 0.5 - b.z);
        double overlap = 0.4375 + width / 2.0F;
        if (!(ddx + 1.0E-7 > overlap || ddz + 1.0E-7 > overlap)) return;
        Vec3d m = b.delta;
        double newDy = (-0.05 - 0.08) * 0.98F;
        if (oldDy < -0.13) {
            double reduction = -0.05 / oldDy;
            b.delta = new Vec3d(m.x() * reduction, newDy, m.z() * reduction);
        } else {
            b.delta = new Vec3d(m.x(), newDy, m.z());
        }
        b.fallDistance = 0.0;
    }

    // ==========================================================================================
    // helpers
    // ==========================================================================================

    private void refreshDimensions() {
        float[] d = kind.dimensions(env, b.sittingPose);
        width = d[0];
        height = d[1];
        eyeHeight = d[2];
    }

    private Box box() {
        float hw = width / 2.0F;
        return new Box(b.x - hw, b.y, b.z - hw, b.x + hw, b.y + height, b.z + hw);
    }

    /** Refreshes the vehicle's EntityCollisionContext (never descending; strider stands on lava). */
    private void ctx() {
        w.context(b.y, false, env.canWalkOnPowderSnow && cat != Category.BOAT, b.fallDistance);
        w.standOnLava(cat == Category.STRIDER);
    }
}
