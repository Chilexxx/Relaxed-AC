package dev.relaxedac.bukkit.engine.player;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.physics.Collisions;
import dev.relaxedac.bukkit.engine.physics.Fluids;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.ArrayList;
import java.util.List;

/**
 * Faithful port of one vanilla 26.2 client tick of a {@code LocalPlayer} that is not riding anything:
 * {@code Player.tick -> Entity.baseTick -> LocalPlayer.aiStep -> Player.aiStep -> LivingEntity.aiStep ->
 * Player.travel -> LivingEntity.travel* -> Entity.move -> applyEffectsFromBlocks -> updatePlayerPose}.
 * <p>
 * Every float/double conversion follows the vanilla source so that a legitimate client's movement is
 * reproduced to ~1e-7. One instance per player; it keeps no state between calls (all persistent state
 * lives in {@link PlayerBody}), but is not thread-safe.
 */
public final class PlayerSimulator {
    private static final float DEG = (float) (Math.PI / 180.0);

    private final BlockTable t;
    private final List<double[]> movements = new ArrayList<>(4);
    private final LongOpenHashSet visited = new LongOpenHashSet();

    // per-call context
    private PlayerBody b;
    private TickInput in;
    private PlayerEnv env;
    private CollisionWorld w;
    private float scale;
    private double oldX, oldY, oldZ;

    /** Uncertainty raised during the last tick (random push-out, unloaded chunks, uncertain shapes). */
    public boolean pushedOut;

    public PlayerSimulator(BlockTable table) {
        this.t = table;
    }

    /** Simulates one client tick, mutating {@code body}. */
    public void tick(PlayerBody body, TickInput input, PlayerEnv environment, CollisionWorld world) {
        this.b = body;
        this.in = input;
        this.env = environment;
        this.w = world;
        this.scale = (float) environment.scale;
        this.pushedOut = false;
        movements.clear();
        oldX = b.x;
        oldY = b.y;
        oldZ = b.z;
        b.yRot = in.yRot;
        b.xRot = in.xRot;

        if (env.spectator) {
            spectatorTick();
            return;
        }

        // Things processed in Minecraft.handleKeybinds before the entity tick.
        if (in.attackSlowdown) {
            b.delta = b.delta.multiply(0.6, 1.0, 0.6);
        }
        if (in.riptide && env.riptideStrength > 0.0F) {
            riptide();
        }
        baseTick();
        localPlayerAiStep();
        // Player.tick tail
        double nx = McMath.clamp(b.x, -2.9999999E7, 2.9999999E7);
        double nz = McMath.clamp(b.z, -2.9999999E7, 2.9999999E7);
        if (nx != b.x || nz != b.z) b.setPos(nx, b.y, nz);
        updatePlayerPose();

        // FireworkRocketEntity.tick: attached rockets tick after the player (ClientLevel ticks entities in
        // the order they were added), so their push only shapes the velocity of the next tick.
        for (int i = 0; i < env.fireworks; i++) {
            if (!b.fallFlying) break;
            Vec3d look = look();
            Vec3d m = b.delta;
            b.delta = m.add(look.x() * 0.1 + (look.x() * 1.5 - m.x()) * 0.5,
                    look.y() * 0.1 + (look.y() * 1.5 - m.y()) * 0.5,
                    look.z() * 0.1 + (look.z() * 1.5 - m.z()) * 0.5);
        }
        // PotentSulfurBlockEntity.LAUNCH_ENTITY_TICKER: block entities tick after the entities, so a geyser
        // under the player's new place adds to the velocity of the next tick
        if (env.geyserNear && !b.flying) geyserLaunch();
    }

    /** Highest a geyser column can reach: 4 water blocks (findNoxiousGasSourceBlock), 6 blocks of force per water block. */
    private static final int GEYSER_REACH = 1 + 5 + 6 * 4;

    private void geyserLaunch() {
        ctx();
        dev.relaxedac.bukkit.engine.math.Box box = b.box(scale);
        int x0 = McMath.floor(box.minX()), x1 = McMath.floor(box.maxX());
        int z0 = McMath.floor(box.minZ()), z1 = McMath.floor(box.maxZ());
        int yTop = McMath.floor(box.maxY()), yLow = McMath.floor(box.minY()) - GEYSER_REACH;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = yTop; y >= yLow; y--) {
                    int s = w.state(x, y, z);
                    if (!t.has2(s, BlockTable.G_GEYSER)) continue;
                    geyserAt(x, y, z, box);
                }
            }
        }
    }

    private boolean geyserPassable(int s) {
        return t.has(s, BlockTable.F_AIR) || t.has(s, BlockTable.F_WATER) || t.boxes(s).length == 0;
    }

    private void geyserAt(int gx, int gy, int gz, dev.relaxedac.bukkit.engine.math.Box box) {
        // findNoxiousGasSourceBlock: up through water sources (at most 4) to the first block that is not one
        int source = Integer.MIN_VALUE;
        for (int y = gy + 1; y <= gy + 5; y++) {
            int s = w.state(gx, y, gz);
            boolean waterSource = t.has(s, BlockTable.F_WATER) && t.fluidAmount(s) == 8;
            boolean isWater = s == t.waterSourceId() || t.name(s).equals("water");
            if (!waterSource || (!isWater && !(t.boxes(s).length == 0))) {
                if (t.has(s, BlockTable.F_AIR) || t.boxes(s).length == 0) source = y;
                break;
            }
        }
        if (source == Integer.MIN_VALUE) return;
        int waterBlocks = source - gy - 1;
        // getUnobstructedBlockCount
        int force = 6 * waterBlocks, height = force;
        for (int i = 0; i < force; i++) {
            if (!geyserPassable(w.state(gx, gy + 1 + i, gz))) {
                height = i;
                break;
            }
        }
        // new AABB(pos.above()).expandTowards(0, height - 1, 0)
        double minY = gy + 1, maxY = gy + 2;
        if (height - 1 >= 0) maxY += height - 1;
        else minY += height - 1;
        boolean hit = box.maxX() > gx && box.minX() < gx + 1 && box.maxZ() > gz && box.minZ() < gz + 1
                && box.maxY() > minY && box.minY() < maxY;
        if (!hit) return;
        // Entity.checkFallDistanceAccumulation
        if (b.delta.y() > -0.5 && b.fallDistance > 1.0) b.fallDistance = 1.0;
        if (b.delta.y() < 0.3F + waterBlocks * 0.1) b.delta = b.delta.add(0.0, 0.2F, 0.0);
    }

    // ------------------------------------------------------------------------------------------
    // Entity.baseTick
    // ------------------------------------------------------------------------------------------

    private void baseTick() {
        b.wasInPowderSnow = b.isInPowderSnow;
        b.isInPowderSnow = false;
        b.wasEyeInWater = b.eyesInWater;
        updateFluidInteraction();
        updateSwimming();
        if (b.inLava) b.fallDistance *= 0.5;
    }

    private boolean updateFluidInteraction() {
        boolean pushed = !b.flying; // Player.isPushedByFluid
        Fluids.Tracker[] tr = Fluids.scan(w, box(), b.y + b.pose.eye(scale), McMath.floor(b.x), McMath.floor(b.z), !pushed);
        boolean inWater = tr[Fluids.WATER].inFluid();
        boolean inLava = tr[Fluids.LAVA].inFluid();
        b.waterHeight = tr[Fluids.WATER].height;
        b.lavaHeight = tr[Fluids.LAVA].height;
        b.eyesInWater = tr[Fluids.WATER].eyesInside;
        if (inWater) b.fallDistance = 0.0;
        b.wasTouchingWater = inWater;
        b.inLava = inLava;
        if (pushed) {
            if (inWater) b.delta = tr[Fluids.WATER].applyCurrent(b.delta, 0.014);
            if (inLava) b.delta = tr[Fluids.LAVA].applyCurrent(b.delta, env.fastLava ? 0.007 : 0.0023333333333333335);
        }
        return inWater || inLava;
    }

    private void updateSwimming() {
        if (b.flying) {
            b.swimming = false;
        } else if (b.swimming) {
            b.swimming = b.sprinting && b.wasTouchingWater;
        } else {
            boolean underWater = b.wasEyeInWater && b.wasTouchingWater;
            b.swimming = b.sprinting && underWater
                    && t.has(w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z)), BlockTable.F_WATER);
        }
    }

    // ------------------------------------------------------------------------------------------
    // LocalPlayer.aiStep / Player.aiStep / LivingEntity.aiStep
    // ------------------------------------------------------------------------------------------

    private void localPlayerAiStep() {
        // crouching is computed before input.tick(): it uses the previous tick's shift key.
        b.crouching = !b.flying && !b.swimming && canFit(Pose.CROUCHING) && (in.wasShift || !canFit(Pose.STANDING));

        // moveTowardsClosestSpace for the four corners
        float bw = b.pose.width(scale);
        moveTowardsClosestSpace(b.x - bw * 0.35, b.z + bw * 0.35);
        moveTowardsClosestSpace(b.x - bw * 0.35, b.z - bw * 0.35);
        moveTowardsClosestSpace(b.x + bw * 0.35, b.z - bw * 0.35);
        moveTowardsClosestSpace(b.x + bw * 0.35, b.z + bw * 0.35);

        // Sprint state as reported by START/STOP_SPRINTING in this tick (sent before the position).
        b.sprinting = in.sprinting;

        // Creative flight toggle (abilities packet is sent from inside aiStep).
        if (in.flying != b.flying) {
            if (in.flying && !in.wasJumping && in.jump && b.onGround) {
                jumpFromGround();
            }
            b.flying = in.flying;
        }

        if (in.startFallFlying && !b.fallFlying && canGlide() && !b.wasTouchingWater) {
            b.fallFlying = true;
        }

        if (b.wasTouchingWater && in.shift && !b.flying) {
            b.delta = b.delta.add(0.0, -0.04F, 0.0);
        }

        if (b.flying) {
            int ya = 0;
            if (in.shift) ya--;
            if (in.jump) ya++;
            if (ya != 0) b.delta = b.delta.add(0.0, ya * env.flySpeed * 3.0F, 0.0);
        }

        // Player.aiStep
        if (b.flying) b.fallDistance = 0.0;
        livingAiStep();

        if (b.onGround && b.flying) {
            b.flying = false;
        }
    }

    private void livingAiStep() {
        if (b.noJumpDelay > 0) b.noJumpDelay--;

        Vec3d m = b.delta;
        double dx = m.x(), dy = m.y(), dz = m.z();
        if (m.horizontalDistanceSqr() < 9.0E-6) {
            dx = 0.0;
            dz = 0.0;
        }
        if (Math.abs(m.y()) < 0.003) dy = 0.0;
        b.delta = new Vec3d(dx, dy, dz);

        applyInput();

        if (b.jumping && !b.flying) { // isAffectedByFluids
            double fluidHeight = b.inLava ? b.lavaHeight : b.waterHeight;
            boolean inWaterAndHasFluidHeight = b.wasTouchingWater && fluidHeight > 0.0;
            double threshold = fluidJumpThreshold();
            if (!inWaterAndHasFluidHeight || b.onGround && !(fluidHeight > threshold)) {
                if (!b.inLava || b.onGround && b.lavaHeight <= threshold) {
                    if ((b.onGround || inWaterAndHasFluidHeight && fluidHeight <= threshold) && b.noJumpDelay == 0) {
                        jumpFromGround();
                        b.noJumpDelay = 10;
                    }
                } else {
                    b.delta = b.delta.add(0.0, 0.04F, 0.0);
                }
            } else {
                b.delta = b.delta.add(0.0, 0.04F, 0.0);
            }
        } else {
            b.noJumpDelay = 0;
        }

        if (b.fallFlying) {
            // updateFallFlying -> checkFallDistanceAccumulation
            if (b.delta.y() > -0.5 && b.fallDistance > 1.0) b.fallDistance = 1.0;
        }

        if (env.slowFalling || env.levitation >= 0) b.fallDistance = 0.0;

        playerTravel(b.xxa, 0.0F, b.zza);
        applyEffectsFromBlocks();

        if (b.autoSpinAttackTicks > 0) {
            b.autoSpinAttackTicks--;
            // LivingEntity.checkAutoSpinAttack: running into a wall ends the spin there and then (hitting a
            // living entity does too, with a bounce the caller covers through its uncertain colliders)
            if (b.horizontalCollision) b.autoSpinAttackTicks = 0;
        }
    }

    /** LocalPlayer.applyInput + modifyInput + modifyInputSpeedForSquareMovement. */
    private void applyInput() {
        float forward = (in.forward == in.backward) ? 0.0F : (in.forward ? 1.0F : -1.0F);
        float left = (in.left == in.right) ? 0.0F : (in.left ? 1.0F : -1.0F);
        // Vec2.normalized
        float vx = left, vy = forward;
        float dist = McMath.sqrt(vx * vx + vy * vy);
        if (dist < 1.0E-4F) {
            vx = 0.0F;
            vy = 0.0F;
        } else {
            vx = vx / dist;
            vy = vy / dist;
        }
        if (vx * vx + vy * vy != 0.0F) {
            vx *= 0.98F;
            vy *= 0.98F;
            if (in.usingItem) {
                vx *= in.itemUseSpeedMultiplier;
                vy *= in.itemUseSpeedMultiplier;
            }
            if (isMovingSlowly()) {
                float f = (float) env.sneakingSpeed;
                vx *= f;
                vy *= f;
            }
            float length = McMath.sqrt(vx * vx + vy * vy);
            if (length > 0.0F) {
                float sx = 1.0F / length;
                float dxn = vx * sx, dyn = vy * sx;
                float ax = Math.abs(dxn), ay = Math.abs(dyn);
                float tan = ay > ax ? ax / ay : ay / ax;
                float toSquare = McMath.sqrt(1.0F + tan * tan);
                float modified = Math.min(length * toSquare, 1.0F);
                vx = dxn * modified;
                vy = dyn * modified;
            }
        }
        b.xxa = vx;
        b.zza = vy;
        b.jumping = in.jump;
    }

    private boolean isMovingSlowly() {
        boolean visuallySwimming = b.pose == Pose.SWIMMING || !b.fallFlying && b.pose == Pose.FALL_FLYING;
        return b.crouching || visuallySwimming && !b.wasTouchingWater;
    }

    private double fluidJumpThreshold() {
        return b.pose.eye(scale) < 0.4 ? 0.0 : 0.4;
    }

    private void jumpFromGround() {
        float power = jumpPower();
        if (power <= 1.0E-5F) return;
        Vec3d m = b.delta;
        b.delta = new Vec3d(m.x(), Math.max((double) power, m.y()), m.z());
        if (b.sprinting) {
            float angle = b.yRot * DEG;
            b.delta = b.delta.add(-McMath.sin(angle) * 0.2, 0.0, McMath.cos(angle) * 0.2);
        }
    }

    public float jumpPower() {
        float boost = env.jumpBoost >= 0 ? 0.1F * (env.jumpBoost + 1.0F) : 0.0F;
        return (float) env.jumpStrength * 1.0F * blockJumpFactor() + boost;
    }

    private float blockJumpFactor() {
        float here = t.jumpFactor(w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z)));
        int[] below = onPos(0.500001F);
        float under = t.jumpFactor(w.state(below[0], below[1], below[2]));
        return here == 1.0 ? under : here;
    }

    private boolean canGlide() {
        return !b.flying && !b.onGround && env.levitation < 0 && env.canGlide;
    }

    // ------------------------------------------------------------------------------------------
    // travel
    // ------------------------------------------------------------------------------------------

    private void playerTravel(float ix, float iy, float iz) {
        if (b.swimming) {
            double lookY = look().y();
            double mult = lookY < -0.2 ? 0.085 : 0.06;
            if (lookY <= 0.0 || b.jumping
                    || t.isFluid(w.state(McMath.floor(b.x), McMath.floor(b.y + 1.0 - 0.1), McMath.floor(b.z)))) {
                Vec3d m = b.delta;
                b.delta = m.add(0.0, (lookY - m.y()) * mult, 0.0);
            }
        }
        if (b.flying) {
            double originalY = b.delta.y();
            livingTravel(ix, iy, iz);
            b.delta = b.delta.withY(originalY * 0.6);
        } else {
            livingTravel(ix, iy, iz);
        }
    }

    private void livingTravel(float ix, float iy, float iz) {
        if ((b.wasTouchingWater || b.inLava) && !b.flying) {
            travelInFluid(ix, iy, iz);
        } else if (b.fallFlying) {
            travelFallFlying(ix, iy, iz);
        } else {
            travelInAir(ix, iy, iz);
        }
    }

    private void travelInAir(float ix, float iy, float iz) {
        int[] posBelow = onPos(0.500001F);
        float blockFriction = b.onGround
                ? McMath.computeModifiedFriction(t.friction(w.state(posBelow[0], posBelow[1], posBelow[2])), (float) env.frictionModifier)
                : 1.0F;
        Vec3d movement = handleRelativeFrictionAndCalculateMovement(ix, iy, iz, blockFriction);
        double movementY = movement.y();
        if (env.levitation >= 0) {
            movementY += (0.05 * (env.levitation + 1) - movement.y()) * 0.2;
        } else {
            // LivingEntity.travelInAir asks level.hasChunkAt(posBelow) before applying gravity, and on the client
            // that is always true (ClientLevel.hasChunk): a client falls normally through terrain it does not have yet
            movementY -= effectiveGravity();
        }
        float airDragModifier = (float) env.airDragModifier;
        float airDrag = McMath.computeModifiedFriction(0.91F, airDragModifier);
        float friction = blockFriction * airDrag;
        float verticalFriction = McMath.computeModifiedFriction(0.98F, airDragModifier);
        b.delta = new Vec3d(movement.x() * friction, movementY * verticalFriction, movement.z() * friction);
    }

    private Vec3d handleRelativeFrictionAndCalculateMovement(float ix, float iy, float iz, float friction) {
        moveRelative(frictionInfluencedSpeed(friction), ix, iy, iz);
        b.delta = handleOnClimbable(b.delta);
        move(b.delta);
        Vec3d movement = b.delta;
        if ((b.horizontalCollision || b.jumping) && (onClimbable() || b.wasInPowderSnow && env.leatherBoots)) {
            movement = new Vec3d(movement.x(), 0.2, movement.z());
        }
        return movement;
    }

    private float frictionInfluencedSpeed(float blockFriction) {
        if (b.onGround) {
            float speed = env.speed(b.sprinting);
            return blockFriction > 0.6 ? speed * (0.21600002F / (blockFriction * blockFriction * blockFriction)) : speed;
        }
        if (b.flying) {
            return b.sprinting ? env.flySpeed * 2.0F : env.flySpeed;
        }
        return b.sprinting ? 0.025999999F : 0.02F;
    }

    private void moveRelative(float speed, float ix, float iy, float iz) {
        b.delta = b.delta.add(McMath.inputVector(ix, iy, iz, speed, b.yRot));
    }

    private Vec3d handleOnClimbable(Vec3d delta) {
        if (!onClimbable()) return delta;
        b.fallDistance = 0.0;
        double xd = McMath.clamp(delta.x(), -0.15F, 0.15F);
        double zd = McMath.clamp(delta.z(), -0.15F, 0.15F);
        double yd = Math.max(delta.y(), -0.15F);
        if (yd < 0.0 && !t.has(inBlockState(), BlockTable.F_SCAFFOLDING) && in.shift) {
            yd = 0.0;
        }
        return new Vec3d(xd, yd, zd);
    }

    private double effectiveGravity() {
        boolean falling = b.delta.y() <= 0.0;
        return falling && env.slowFalling ? Math.min(env.gravity, 0.01) : env.gravity;
    }

    private void travelInFluid(float ix, float iy, float iz) {
        boolean isFalling = b.delta.y() <= 0.0;
        double oldYPos = b.y;
        double baseGravity = effectiveGravity();
        if (b.wasTouchingWater) {
            float slowDown = b.sprinting ? 0.9F : 0.8F;
            float speed = 0.02F;
            float waterWalker = (float) env.waterMovementEfficiency;
            if (!b.onGround) waterWalker *= 0.5F;
            if (waterWalker > 0.0F) {
                slowDown += (0.54600006F - slowDown) * waterWalker;
                speed += (env.speed(b.sprinting) - speed) * waterWalker;
            }
            if (env.dolphinsGrace) slowDown = 0.96F;
            moveRelative(speed, ix, iy, iz);
            move(b.delta);
            Vec3d movement = b.delta;
            if (b.horizontalCollision && onClimbable()) {
                movement = new Vec3d(movement.x(), 0.2, movement.z());
            }
            movement = movement.multiply(slowDown, 0.8F, slowDown);
            b.delta = fluidFallingAdjusted(baseGravity, isFalling, movement);
            jumpOutOfFluid(oldYPos);
        } else {
            moveRelative(0.02F, ix, iy, iz);
            move(b.delta);
            if (b.lavaHeight <= fluidJumpThreshold()) {
                b.delta = b.delta.multiply(0.5, 0.8F, 0.5);
                b.delta = fluidFallingAdjusted(baseGravity, isFalling, b.delta);
            } else {
                b.delta = b.delta.scale(0.5);
            }
            if (baseGravity != 0.0) {
                b.delta = b.delta.add(0.0, -baseGravity / 4.0, 0.0);
            }
            jumpOutOfFluid(oldYPos);
        }
    }

    private Vec3d fluidFallingAdjusted(double baseGravity, boolean isFalling, Vec3d movement) {
        if (baseGravity != 0.0 && !b.sprinting) {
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

    private void jumpOutOfFluid(double oldYPos) {
        Vec3d m = b.delta;
        if (b.horizontalCollision && isFree(m.x(), m.y() + 0.6F - b.y + oldYPos, m.z())) {
            b.delta = new Vec3d(m.x(), 0.3F, m.z());
        }
    }

    private boolean isFree(double xa, double ya, double za) {
        Box moved = box().move(xa, ya, za);
        ctx();
        return w.noCollision(moved) && !w.containsAnyLiquid(moved);
    }

    private void travelFallFlying(float ix, float iy, float iz) {
        if (onClimbable()) {
            travelInAir(ix, iy, iz);
            b.fallFlying = false;
            return;
        }
        b.delta = updateFallFlyingMovement(b.delta);
        move(b.delta);
    }

    private Vec3d updateFallFlyingMovement(Vec3d movement) {
        Vec3d look = look();
        float lean = b.xRot * DEG;
        double lookHor = Math.sqrt(look.x() * look.x() + look.z() * look.z());
        double moveHor = movement.horizontalDistance();
        double gravity = effectiveGravity();
        double c = Math.cos(lean);
        double lift = c * c;
        movement = movement.add(0.0, gravity * (-1.0 + lift * 0.75), 0.0);
        if (movement.y() < 0.0 && lookHor > 0.0) {
            double convert = movement.y() * -0.1 * lift;
            movement = movement.add(look.x() * convert / lookHor, convert, look.z() * convert / lookHor);
        }
        if (lean < 0.0F && lookHor > 0.0) {
            double convert = moveHor * -McMath.sin(lean) * 0.04;
            movement = movement.add(-look.x() * convert / lookHor, convert * 3.2, -look.z() * convert / lookHor);
        }
        if (lookHor > 0.0) {
            movement = movement.add((look.x() / lookHor * moveHor - movement.x()) * 0.1, 0.0, (look.z() / lookHor * moveHor - movement.z()) * 0.1);
        }
        return movement.multiply(0.99F, 0.98F, 0.99F);
    }

    private void riptide() {
        float yRot = b.yRot, xRot = b.xRot;
        float xd = -McMath.sin(yRot * DEG) * McMath.cos(xRot * DEG);
        float yd = -McMath.sin(xRot * DEG);
        float zd = McMath.cos(yRot * DEG) * McMath.cos(xRot * DEG);
        float dist = McMath.sqrt(xd * xd + yd * yd + zd * zd);
        float s = env.riptideStrength;
        xd *= s / dist;
        yd *= s / dist;
        zd *= s / dist;
        b.delta = b.delta.add(xd, yd, zd);
        b.autoSpinAttackTicks = 20;
        if (b.onGround) {
            move(new Vec3d(0.0, 1.1999999F, 0.0));
        }
    }

    // ------------------------------------------------------------------------------------------
    // Entity.move
    // ------------------------------------------------------------------------------------------

    private void move(Vec3d delta) {
        if (b.stuck.lengthSqr() > 1.0E-7) {
            delta = delta.multiply(b.stuck);
            b.stuck = Vec3d.ZERO;
            b.delta = Vec3d.ZERO;
        }
        delta = maybeBackOffFromEdge(delta);
        ctx();
        Vec3d movement = Collisions.collide(w, box(), delta, b.onGround, (float) env.stepHeight);
        double movementLength = movement.lengthSqr();
        if (movementLength > 1.0E-7 || delta.lengthSqr() - movementLength < 1.0E-7) {
            double fx = b.x, fy = b.y, fz = b.z;
            b.setPos(fx + movement.x(), fy + movement.y(), fz + movement.z());
            movements.add(new double[]{fx, fy, fz, b.x, b.y, b.z, delta.x(), delta.y(), delta.z()});
        }

        boolean xCollision = !McMath.equal(delta.x(), movement.x());
        boolean zCollision = !McMath.equal(delta.z(), movement.z());
        b.horizontalCollision = xCollision || zCollision;
        boolean movedVertically = Math.abs(delta.y()) > 0.0;
        b.verticalCollision = delta.y() != movement.y();
        b.verticalCollisionBelow = b.verticalCollision && delta.y() < 0.0;
        b.onGround = b.verticalCollisionBelow;
        checkSupportingBlock(b.onGround, movement);
        b.minorHorizontalCollision = b.horizontalCollision && isHorizontalCollisionMinor(movement);

        int[] effectPos = onPos(0.2F);
        int effectState = w.state(effectPos[0], effectPos[1], effectPos[2]);
        // LivingEntity.checkFallDamage -> Entity.checkFallDamage
        if (!b.wasTouchingWater) updateFluidInteraction();
        if (!b.wasTouchingWater && movement.y() < 0.0) b.fallDistance -= (float) movement.y();
        if (b.onGround) b.fallDistance = 0.0;

        if (movedVertically && b.verticalCollision || b.horizontalCollision) {
            restituteMovementAfterCollisions(effectState, xCollision, zCollision, movement);
        }

        float factor = !b.flying && !b.fallFlying ? lerpF((float) env.movementEfficiency, entityBlockSpeedFactor(), 1.0F) : 1.0F;
        b.delta = b.delta.multiply(factor, 1.0, factor);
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
        double restitution = in.shift ? 0.0 : env.bounciness; // Entity.isSuppressingBounce: the shift key
        Vec3d current = b.delta;
        Vec3d after = current;
        if (xCollision) after = after.withX(-current.x() * restitution);
        if (zCollision) after = after.withZ(-current.z() * restitution);
        if (b.verticalCollision) {
            if (b.verticalCollisionBelow) {
                restitution = !(-current.y() < effectiveGravity()) && !in.shift && !t.has(effectState, BlockTable.F_SUPPRESSES_BOUNCE)
                        ? Math.max(restitution, t.bounce(effectState))
                        : 0.0;
            }
            double gravityCompensation;
            double effectiveDrag;
            if (restitution > 0.0) {
                double portion = movement.y() / current.y();
                gravityCompensation = portion * effectiveGravity();
                effectiveDrag = McMath.lerp(portion, 1.0, McMath.computeModifiedFriction(0.98F, (float) env.airDragModifier));
            } else {
                gravityCompensation = 0.0;
                effectiveDrag = 1.0;
            }
            after = after.withY((gravityCompensation - current.y()) * effectiveDrag * restitution);
        }
        b.delta = after;
    }

    private Vec3d maybeBackOffFromEdge(Vec3d delta) {
        float maxDownStep = (float) env.stepHeight;
        if (b.flying || delta.y() > 0.0 || !in.shift || !isAboveGround(maxDownStep)) return delta;
        double dx = delta.x(), dz = delta.z();
        // a non-finite or absurd delta would never shrink to zero in 0.05 steps
        if (!Double.isFinite(dx) || !Double.isFinite(dz) || Math.abs(dx) > 64.0 || Math.abs(dz) > 64.0) return delta;
        double stepX = Math.signum(dx) * 0.05;
        double stepZ = Math.signum(dz) * 0.05;
        while (dx != 0.0 && canFallAtLeast(dx, 0.0, maxDownStep)) {
            if (Math.abs(dx) <= 0.05) {
                dx = 0.0;
                break;
            }
            dx -= stepX;
        }
        while (dz != 0.0 && canFallAtLeast(0.0, dz, maxDownStep)) {
            if (Math.abs(dz) <= 0.05) {
                dz = 0.0;
                break;
            }
            dz -= stepZ;
        }
        while (dx != 0.0 && dz != 0.0 && canFallAtLeast(dx, dz, maxDownStep)) {
            if (Math.abs(dx) <= 0.05) dx = 0.0;
            else dx -= stepX;
            if (Math.abs(dz) <= 0.05) dz = 0.0;
            else dz -= stepZ;
        }
        return new Vec3d(dx, delta.y(), dz);
    }

    private boolean isAboveGround(float maxDownStep) {
        return b.onGround || b.fallDistance < maxDownStep && !canFallAtLeast(0.0, 0.0, maxDownStep - b.fallDistance);
    }

    private boolean canFallAtLeast(double dx, double dz, double minHeight) {
        Box bb = box();
        ctx();
        return w.noCollision(new Box(bb.minX() + 1.0E-7 + dx, bb.minY() - minHeight - 1.0E-7, bb.minZ() + 1.0E-7 + dz,
                bb.maxX() - 1.0E-7 + dx, bb.minY(), bb.maxZ() - 1.0E-7 + dz));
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

    /** LocalPlayer.isHorizontalCollisionMinor. */
    private boolean isHorizontalCollisionMinor(Vec3d movement) {
        float yRotRad = b.yRot * DEG;
        double sin = McMath.sin(yRotRad);
        double cos = McMath.cos(yRotRad);
        double gx = b.xxa * cos - b.zza * sin;
        double gz = b.zza * cos + b.xxa * sin;
        double aLen = gx * gx + gz * gz;
        double mLen = movement.x() * movement.x() + movement.z() * movement.z();
        if (!(aLen < 1.0E-5F) && !(mLen < 1.0E-5F)) {
            double dot = gx * movement.x() + gz * movement.z();
            return Math.acos(dot / Math.sqrt(aLen * mLen)) < 0.13962634F;
        }
        return false;
    }

    /** Entity.getOnPos(offset). */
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

    private int inBlockState() {
        return w.state(McMath.floor(b.x), McMath.floor(b.y), McMath.floor(b.z));
    }

    /** Player.onClimbable (flying players never climb). */
    private boolean onClimbable() {
        if (b.flying || env.spectator) return false;
        int x = McMath.floor(b.x), y = McMath.floor(b.y), z = McMath.floor(b.z);
        int state = w.state(x, y, z);
        if (b.fallFlying && t.has(state, BlockTable.F_CAN_GLIDE_THROUGH)) return false;
        if (t.has(state, BlockTable.F_CLIMBABLE)) return true;
        if (t.has(state, BlockTable.F_TRAPDOOR) && t.has(state, BlockTable.F_TRAPDOOR_OPEN)) {
            int below = w.state(x, y - 1, z);
            return t.has(below, BlockTable.F_LADDER) && t.facing(below) == t.facing(state);
        }
        return false;
    }

    // ------------------------------------------------------------------------------------------
    // Entity.applyEffectsFromBlocks
    // ------------------------------------------------------------------------------------------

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
                if (absDy < 0.1 && !in.shift) {
                    double sc = 0.4 + absDy * 0.2;
                    b.delta = b.delta.multiply(sc, 1.0, sc);
                }
            }
        }

        visited.clear();
        for (double[] mv : movements) {
            double px = mv[0], py = mv[1], pz = mv[2];
            double tx = mv[3] - px, ty = mv[4] - py, tz = mv[5] - pz;
            int maxIterations = 16;
            if (!Double.isNaN(mv[6]) && tx * tx + ty * ty + tz * tz > 0.0) {
                // axis step order of the original (pre-collision) movement
                int[] order = Math.abs(mv[6]) < Math.abs(mv[8]) ? new int[]{1, 2, 0} : new int[]{1, 0, 2};
                for (int axis : order) {
                    double am = axis == 0 ? tx : axis == 1 ? ty : tz;
                    if (am == 0.0) continue;
                    double nx = px + (axis == 0 ? am : 0), ny = py + (axis == 1 ? am : 0), nz = pz + (axis == 2 ? am : 0);
                    maxIterations -= insideSegment(px, py, pz, nx, ny, nz, maxIterations);
                    px = nx;
                    py = ny;
                    pz = nz;
                }
            } else {
                maxIterations -= insideSegment(mv[0], mv[1], mv[2], mv[3], mv[4], mv[5], 16);
            }
            if (maxIterations <= 0) insideSegment(mv[3], mv[4], mv[5], mv[3], mv[4], mv[5], 1);
        }
        visited.clear();
    }

    // state of the segment being visited (Entity.checkInsideBlocks lambda)
    private double segFx, segFy, segFz, segTx, segTy, segTz;
    private Box segTarget;
    private boolean segMovedFar;
    private int segMaxIterations, segIterations;

    /**
     * Entity.checkInsideBlocks for one movement: visits the blocks the (deflated) box passes through in
     * the order BlockGetter.forEachBlockIntersectedBetween does. The order matters: several bubble
     * columns, cobwebs or berry bushes each change the velocity in turn. Returns iterations + 1.
     */
    private int insideSegment(double fx, double fy, double fz, double tx, double ty, double tz, int maxIterations) {
        float hw = b.pose.width(scale) / 2.0F;
        float h = b.pose.height(scale);
        segFx = fx; segFy = fy; segFz = fz;
        segTx = tx; segTy = ty; segTz = tz;
        segTarget = new Box(tx - hw, ty, tz - hw, tx + hw, ty + h, tz + hw).deflate(1.0E-5F);
        double mx = tx - fx, my = ty - fy, mz = tz - fz;
        double dist2 = mx * mx + my * my + mz * mz;
        segMovedFar = dist2 > 0.9999900000002526 * 0.9999900000002526;
        segMaxIterations = maxIterations;
        segIterations = 0;
        Box a = segTarget;
        if (dist2 < (double) (1.0E-5F * 1.0E-5F)) {
            int x0 = McMath.floor(a.minX()), y0 = McMath.floor(a.minY()), z0 = McMath.floor(a.minZ());
            int x1 = McMath.floor(a.maxX()), y1 = McMath.floor(a.maxY()), z1 = McMath.floor(a.maxZ());
            for (int z = z0; z <= z1; z++) {
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        if (!visitInside(x, y, z, 0)) return segIterations + 1;
                    }
                }
            }
            return segIterations + 1;
        }
        traversed.clear();
        Box back = a.move(-mx, -my, -mz);
        if (!cornersInDirection(McMath.floor(back.minX()), McMath.floor(back.minY()), McMath.floor(back.minZ()),
                McMath.floor(back.maxX()), McMath.floor(back.maxY()), McMath.floor(back.maxZ()), mx, my, mz, 0, false)) {
            return segIterations + 1;
        }
        int iterations = collisionsAlongTravel(mx, my, mz, a);
        if (iterations < 0) return segIterations + 1;
        cornersInDirection(McMath.floor(a.minX()), McMath.floor(a.minY()), McMath.floor(a.minZ()),
                McMath.floor(a.maxX()), McMath.floor(a.maxY()), McMath.floor(a.maxZ()), mx, my, mz, iterations + 1, true);
        return segIterations + 1;
    }

    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet traversed = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }

    /** BlockPos.betweenCornersInDirection; onlyNew skips blocks already traversed. False aborts the walk. */
    private boolean cornersInDirection(int ax, int ay, int az, int bx, int by, int bz, double dx, double dy, double dz,
                                       int iteration, boolean onlyNew) {
        int minX = Math.min(ax, bx), minY = Math.min(ay, by), minZ = Math.min(az, bz);
        int maxX = Math.max(ax, bx), maxY = Math.max(ay, by), maxZ = Math.max(az, bz);
        int sx = dx >= 0.0 ? minX : maxX, sy = dy >= 0.0 ? minY : maxY, sz = dz >= 0.0 ? minZ : maxZ;
        int stepX = dx >= 0.0 ? 1 : -1, stepY = dy >= 0.0 ? 1 : -1, stepZ = dz >= 0.0 ? 1 : -1;
        int diffX = maxX - minX, diffY = maxY - minY, diffZ = maxZ - minZ;
        // Direction.axisStepOrder: Y first, then Z,X when |dx| < |dz|, else X,Z
        boolean zx = Math.abs(dx) < Math.abs(dz);
        int secondMax = zx ? diffZ : diffX, thirdMax = zx ? diffX : diffZ;
        for (int i = 0; i <= diffY; i++) {
            for (int j = 0; j <= secondMax; j++) {
                for (int k = 0; k <= thirdMax; k++) {
                    int x = sx + stepX * (zx ? k : j);
                    int y = sy + stepY * i;
                    int z = sz + stepZ * (zx ? j : k);
                    if (onlyNew) {
                        if (!traversed.add(key(x, y, z))) continue;
                    } else {
                        traversed.add(key(x, y, z));
                    }
                    if (!visitInside(x, y, z, iteration)) return false;
                }
            }
        }
        return true;
    }

    /** BlockGetter.addCollisionsAlongTravel: the blocks the leading corner enters, in order. -1 aborts. */
    private int collisionsAlongTravel(double mx, double my, double mz, Box a) {
        double sizeX = a.maxX() - a.minX(), sizeY = a.maxY() - a.minY(), sizeZ = a.maxZ() - a.minZ();
        // getFurthestCorner
        double xDot = Math.abs(mx), yDot = Math.abs(my), zDot = Math.abs(mz);
        int xSign = mx >= 0.0 ? 1 : -1, ySign = my >= 0.0 ? 1 : -1, zSign = mz >= 0.0 ? 1 : -1;
        int cx, cy, cz;
        if (xDot <= yDot && xDot <= zDot) {
            cx = -xSign; cy = -zSign; cz = ySign;
        } else if (yDot <= zDot) {
            cx = zSign; cy = -ySign; cz = -xSign;
        } else {
            cx = -ySign; cy = xSign; cz = -zSign;
        }
        double centerX = (a.minX() + a.maxX()) / 2.0, centerY = (a.minY() + a.maxY()) / 2.0, centerZ = (a.minZ() + a.maxZ()) / 2.0;
        double toX = centerX + sizeX * 0.5 * cx, toY = centerY + sizeY * 0.5 * cy, toZ = centerZ + sizeZ * 0.5 * cz;
        double fromX = toX - mx, fromY = toY - my, fromZ = toZ - mz;
        int bx = McMath.floor(fromX), by = McMath.floor(fromY), bz = McMath.floor(fromZ);
        int signX = (int) Math.signum(mx), signY = (int) Math.signum(my), signZ = (int) Math.signum(mz);
        double tDeltaX = signX == 0 ? Double.MAX_VALUE : signX / mx;
        double tDeltaY = signY == 0 ? Double.MAX_VALUE : signY / my;
        double tDeltaZ = signZ == 0 ? Double.MAX_VALUE : signZ / mz;
        double tX = tDeltaX * (signX > 0 ? 1.0 - McMath.frac(fromX) : McMath.frac(fromX));
        double tY = tDeltaY * (signY > 0 ? 1.0 - McMath.frac(fromY) : McMath.frac(fromY));
        double tZ = tDeltaZ * (signZ > 0 ? 1.0 - McMath.frac(fromZ) : McMath.frac(fromZ));
        int iterations = 0;
        double[] hit = new double[3];
        while (tX <= 1.0 || tY <= 1.0 || tZ <= 1.0) {
            if (tX < tY) {
                if (tX < tZ) {
                    bx += signX;
                    tX += tDeltaX;
                } else {
                    bz += signZ;
                    tZ += tDeltaZ;
                }
            } else if (tY < tZ) {
                by += signY;
                tY += tDeltaY;
            } else {
                bz += signZ;
                tZ += tDeltaZ;
            }
            if (!clip(bx, by, bz, bx + 1, by + 1, bz + 1, fromX, fromY, fromZ, toX, toY, toZ, hit)) continue;
            iterations++;
            double hx = McMath.clamp(hit[0], bx + 1.0E-5F, bx + 1.0 - 1.0E-5F);
            double hy = McMath.clamp(hit[1], by + 1.0E-5F, by + 1.0 - 1.0E-5F);
            double hz = McMath.clamp(hit[2], bz + 1.0E-5F, bz + 1.0 - 1.0E-5F);
            int ox = McMath.floor(hx - sizeX * cx), oy = McMath.floor(hy - sizeY * cy), oz = McMath.floor(hz - sizeZ * cz);
            if (!cornersInDirection(bx, by, bz, ox, oy, oz, mx, my, mz, iterations, true)) return -1;
        }
        return iterations;
    }

    /** AABB.clip(min, max, from, to): the entry point of the segment into the box, if any. */
    static boolean clip(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                        double fx, double fy, double fz, double tx, double ty, double tz, double[] out) {
        double dx = tx - fx, dy = ty - fy, dz = tz - fz;
        double[] scale = {1.0};
        boolean hit = false;
        if (dx > 1.0E-7) hit |= clipPoint(scale, dx, dy, dz, minX, minY, maxY, minZ, maxZ, fx, fy, fz);
        else if (dx < -1.0E-7) hit |= clipPoint(scale, dx, dy, dz, maxX, minY, maxY, minZ, maxZ, fx, fy, fz);
        if (dy > 1.0E-7) hit |= clipPoint(scale, dy, dz, dx, minY, minZ, maxZ, minX, maxX, fy, fz, fx);
        else if (dy < -1.0E-7) hit |= clipPoint(scale, dy, dz, dx, maxY, minZ, maxZ, minX, maxX, fy, fz, fx);
        if (dz > 1.0E-7) hit |= clipPoint(scale, dz, dx, dy, minZ, minX, maxX, minY, maxY, fz, fx, fy);
        else if (dz < -1.0E-7) hit |= clipPoint(scale, dz, dx, dy, maxZ, minX, maxX, minY, maxY, fz, fx, fy);
        if (!hit) return false;
        out[0] = fx + scale[0] * dx;
        out[1] = fy + scale[0] * dy;
        out[2] = fz + scale[0] * dz;
        return true;
    }

    private static boolean clipPoint(double[] scale, double da, double db, double dc, double point, double minB, double maxB,
                                     double minC, double maxC, double fromA, double fromB, double fromC) {
        double s = (point - fromA) / da;
        double pb = fromB + s * db;
        double pc = fromC + s * dc;
        if (0.0 < s && s < scale[0] && minB - 1.0E-7 < pb && pb < maxB + 1.0E-7 && minC - 1.0E-7 < pc && pc < maxC + 1.0E-7) {
            scale[0] = s;
            return true;
        }
        return false;
    }

    /** The visitor of Entity.checkInsideBlocks. False stops the walk (iteration budget spent). */
    private boolean visitInside(int x, int y, int z, int iteration) {
        if (iteration >= segMaxIterations) return false;
        segIterations = iteration;
        int state = w.state(x, y, z);
        if (t.has(state, BlockTable.F_AIR)) return true;
        int f = t.flags(state);
        if ((f & (BlockTable.F_COBWEB | BlockTable.F_BERRY_BUSH | BlockTable.F_POWDER_SNOW | BlockTable.F_HONEY | BlockTable.F_BUBBLE_COLUMN)) == 0) {
            return true;
        }
        if ((f & BlockTable.F_POWDER_SNOW) != 0) {
            // PowderSnowBlock.getEntityInsideCollisionShape: collidedWithShapeMovingFrom(from, to, shape)
            ctx();
            double[] shape = w.shapeAt(state, x, y, z);
            if (shape.length > 0 && !collidedAlongVector(shape, x, y, z)) return true;
        }
        if (!visited.add(key(x, y, z))) return true;
        boolean precise = segMovedFar || segTarget.intersects(x, y, z, x + 1, y + 1, z + 1);
        entityInside(state, f, x, y, z, precise);
        return true;
    }

    /** AABB.collidedAlongVector of the box at the segment start along the segment. */
    private boolean collidedAlongVector(double[] shape, int x, int y, int z) {
        float hw = b.pose.width(scale) / 2.0F;
        float h = b.pose.height(scale);
        double fromX = segFx, fromY = segFy + h / 2.0, fromZ = segFz;
        double toX = fromX + (segTx - segFx), toY = fromY + (segTy - segFy), toZ = fromZ + (segTz - segFz);
        double ix = hw - 1.0E-7, iy = h * 0.5 - 1.0E-7, iz = hw - 1.0E-7;
        double[] hit = new double[3];
        for (int i = 0; i < shape.length; i += 6) {
            double minX = shape[i] + x - ix, minY = shape[i + 1] + y - iy, minZ = shape[i + 2] + z - iz;
            double maxX = shape[i + 3] + x + ix, maxY = shape[i + 4] + y + iy, maxZ = shape[i + 5] + z + iz;
            if (contains(minX, minY, minZ, maxX, maxY, maxZ, toX, toY, toZ)
                    || contains(minX, minY, minZ, maxX, maxY, maxZ, fromX, fromY, fromZ)) return true;
            if (clip(minX, minY, minZ, maxX, maxY, maxZ, fromX, fromY, fromZ, toX, toY, toZ, hit)) return true;
        }
        return false;
    }

    private static boolean contains(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                    double x, double y, double z) {
        return x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ;
    }

    private void entityInside(int state, int f, int x, int y, int z, boolean precise) {
        // Player.makeStuckInBlock and the bubble column hooks do nothing while flying (abilities)
        if ((f & BlockTable.F_COBWEB) != 0) {
            if (b.flying) return;
            b.fallDistance = 0.0;
            b.stuck = env.weaving ? new Vec3d(0.5, 0.25, 0.5) : new Vec3d(0.25, 0.05F, 0.25);
        } else if ((f & BlockTable.F_BERRY_BUSH) != 0) {
            if (b.flying) return;
            b.fallDistance = 0.0;
            b.stuck = new Vec3d(0.8F, 0.75, 0.8F);
        } else if ((f & BlockTable.F_POWDER_SNOW) != 0) {
            if (!b.flying && t.has(inBlockState(), BlockTable.F_POWDER_SNOW)) {
                b.fallDistance = 0.0;
                b.stuck = new Vec3d(0.9F, 1.5, 0.9F);
            }
            b.isInPowderSnow = true;
        } else if ((f & BlockTable.F_HONEY) != 0) {
            honeySlide(x, y, z);
        } else if ((f & BlockTable.F_BUBBLE_COLUMN) != 0) {
            if (!precise || b.flying) return;
            int above = w.state(x, y + 1, z);
            ctx();
            // the empty-context shape: powder snow has none there (its collision depends on the entity)
            boolean nothingAbove = (t.boxes(above).length == 0 || t.has(above, BlockTable.F_POWDER_SNOW)) && !t.isFluid(above);
            boolean down = (f & BlockTable.F_BUBBLE_DRAG_DOWN) != 0;
            Vec3d m = b.delta;
            if (nothingAbove) {
                b.delta = new Vec3d(m.x(), down ? Math.max(-0.9, m.y() - 0.03) : Math.min(1.8, m.y() + 0.1), m.z());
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
        double overlap = 0.4375 + b.pose.width(scale) / 2.0F;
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

    // ------------------------------------------------------------------------------------------
    // poses, push-out, helpers
    // ------------------------------------------------------------------------------------------

    private void updatePlayerPose() {
        if (!canFit(Pose.SWIMMING)) return;
        Pose desired;
        if (b.swimming) desired = Pose.SWIMMING;
        else if (b.fallFlying) desired = Pose.FALL_FLYING;
        else if (b.autoSpinAttackTicks > 0) desired = Pose.SPIN_ATTACK;
        else desired = in.shift && !b.flying ? Pose.CROUCHING : Pose.STANDING;
        if (canFit(desired)) b.pose = desired;
        else if (canFit(Pose.CROUCHING)) b.pose = Pose.CROUCHING;
        else b.pose = Pose.SWIMMING;
    }

    public boolean canFit(Pose pose) {
        ctx();
        return w.noCollision(b.boxFor(pose, scale).deflate(1.0E-7));
    }

    private void moveTowardsClosestSpace(double x, double z) {
        int px = McMath.floor(x), pz = McMath.floor(z);
        if (!suffocatesAt(px, pz)) return;
        pushedOut = true;
        double xd = x - px, zd = z - pz;
        // WEST, EAST, NORTH, SOUTH
        int best = -1;
        double closest = Double.MAX_VALUE;
        double[] dist = {xd, 1.0 - xd, zd, 1.0 - zd};
        int[][] off = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        for (int i = 0; i < 4; i++) {
            if (dist[i] < closest && !suffocatesAt(px + off[i][0], pz + off[i][1])) {
                closest = dist[i];
                best = i;
            }
        }
        if (best >= 0) {
            Vec3d m = b.delta;
            if (best < 2) b.delta = new Vec3d(0.1 * off[best][0], m.y(), m.z());
            else b.delta = new Vec3d(m.x(), m.y(), 0.1 * off[best][1]);
        }
    }

    private boolean suffocatesAt(int px, int pz) {
        Box bb = box();
        Box test = new Box(px, bb.minY(), pz, px + 1.0, bb.maxY(), pz + 1.0).deflate(1.0E-7);
        int y0 = McMath.floor(test.minY() - 1.0E-7) - 1, y1 = McMath.floor(test.maxY() + 1.0E-7) + 1;
        ctx();
        for (int y = y0; y <= y1; y++) {
            int s = w.state(px, y, pz);
            if (!t.has2(s, BlockTable.G_SUFFOCATING)) continue;
            double[] shape = w.shapeAt(s, px, y, pz);
            for (int i = 0; i < shape.length; i += 6) {
                if (test.intersects(shape[i] + px, shape[i + 1] + y, shape[i + 2] + pz, shape[i + 3] + px, shape[i + 4] + y, shape[i + 5] + pz)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void spectatorTick() {
        // noPhysics flight: Player.travel with flying; no collisions.
        b.flying = true;
        applyInput();
        int ya = 0;
        if (in.shift) ya--;
        if (in.jump) ya++;
        if (ya != 0) b.delta = b.delta.add(0.0, ya * env.flySpeed * 3.0F, 0.0);
        double origY = b.delta.y();
        moveRelative(b.sprinting ? env.flySpeed * 2.0F : env.flySpeed, b.xxa, 0.0F, b.zza);
        b.setPos(b.x + b.delta.x(), b.y + b.delta.y(), b.z + b.delta.z());
        b.delta = new Vec3d(b.delta.x() * 0.91F, origY * 0.6, b.delta.z() * 0.91F); // Player.travel: originalMovementY * 0.6
        b.onGround = false;
    }

    private Vec3d look() {
        return McMath.viewVector(b.xRot, b.yRot);
    }

    private Box box() {
        return b.box(scale);
    }

    /** Refreshes the EntityCollisionContext for the current body state. */
    private void ctx() {
        w.context(b.y, in.shift, env.leatherBoots, b.fallDistance);
    }
}
