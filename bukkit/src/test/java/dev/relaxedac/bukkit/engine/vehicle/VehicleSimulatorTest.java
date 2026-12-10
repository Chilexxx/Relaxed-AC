package dev.relaxedac.bukkit.engine.vehicle;

import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sanity tests for {@link VehicleSimulator}. Expected values come from the vanilla formulas written
 * out by hand (friction recurrences, boat buoyancy equilibrium, boost curve), not from re-running
 * the simulator.
 */
class VehicleSimulatorTest {
    private static final double EPS = 1.0E-9;
    /** Resting living entity: gravity 0.08 scaled by the 0.98F vertical drag after the ground collision. */
    private static final double RESTING_DY = -0.08 * (double) 0.98F;
    /** Ground friction times air drag on a 0.6-friction block. */
    private static final double GROUND_FRICTION = McMath.computeModifiedFriction(0.6F, 1.0F) * McMath.computeModifiedFriction(0.91F, 1.0F);

    private final VehicleSimulator sim = new VehicleSimulator(TestWorld.TABLE);

    private static VehicleBody resting(VehicleKind kind, double x, double y, double z) {
        VehicleBody b = new VehicleBody(kind, x, y, z);
        b.onGround = true;
        b.delta = new Vec3d(0.0, RESTING_DY, 0.0);
        return b;
    }

    private static double cutOff(double v) {
        return Math.abs(v) < 0.003 ? 0.0 : v;
    }

    // ------------------------------------------------------------------------------------------
    // boats
    // ------------------------------------------------------------------------------------------

    @Test
    void boatOnStillWaterConvergesToTerminalSpeed() {
        CollisionWorld world = TestWorld.world(TestWorld.pool(TestWorld.WATER));
        VehicleKind kind = VehicleKind.OAK_BOAT;
        VehicleEnv env = VehicleEnv.defaults(kind);
        VehicleBody b = new VehicleBody(kind, 0.5, 63.6, 0.5);
        sim.seedBoatStatus(b, env, world);
        assertSame(VehicleBody.BoatStatus.IN_WATER, b.status);

        VehicleInput in = new VehicleInput();
        in.forward = true;
        double expectedVz = 0.0;
        double prevZ = b.z;
        for (int tick = 0; tick < 300; tick++) {
            in.gameTime = tick;
            sim.tick(b, in, env, world);
            assertFalse(sim.notClientAuthoritative);
            assertSame(VehicleBody.BoatStatus.IN_WATER, b.status, "tick " + tick);
            // floatBoat: delta.xz *= 0.9F; controlBoat: + 0.04F forward along yRot = 0 (+z)
            expectedVz = expectedVz * 0.9F + 0.04F;
            assertEquals(expectedVz, b.delta.z(), EPS, "vz tick " + tick);
            assertEquals(expectedVz, b.z - prevZ, EPS, "dz tick " + tick);
            assertEquals(0.0, b.delta.x(), EPS);
            assertEquals(0.5, b.x, EPS);
            prevZ = b.z;
        }
        double terminal = 0.04F / (1.0 - 0.9F);
        assertEquals(terminal, b.delta.z(), 1.0E-9);

        // buoyancy equilibrium: (waterLevel - y) / height == 0.65, waterLevel = 63 + 8/9 (float)
        double waterLevel = 63.0 + 8 / 9.0F;
        assertEquals(waterLevel - 0.65 * 0.5625F, b.y, 1.0E-6);
        assertEquals(0.0, b.delta.y(), 1.0E-6);
        assertEquals(0.0F, b.yRot);
    }

    @Test
    void boatTurnsWithLeftRight() {
        CollisionWorld world = TestWorld.world(TestWorld.pool(TestWorld.WATER));
        VehicleKind kind = VehicleKind.BAMBOO_RAFT;
        VehicleEnv env = VehicleEnv.defaults(kind);
        VehicleBody b = new VehicleBody(kind, 0.5, 63.6, 0.5);
        sim.seedBoatStatus(b, env, world);
        VehicleInput in = new VehicleInput();
        in.right = true;
        float expectedRot = 0.0F, expectedDeltaRot = 0.0F;
        for (int tick = 0; tick < 20; tick++) {
            sim.tick(b, in, env, world);
            expectedDeltaRot *= 0.9F; // floatBoat damping in water
            expectedDeltaRot++;
            expectedRot += expectedDeltaRot;
            assertEquals(expectedRot, b.yRot, "yRot tick " + tick);
        }
        assertTrue(b.paddleLeft);
        assertFalse(b.paddleRight);
    }

    // ------------------------------------------------------------------------------------------
    // horses
    // ------------------------------------------------------------------------------------------

    @Test
    void horseOnFlatGroundWithForwardInput() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleKind kind = VehicleKind.HORSE;
        VehicleEnv env = VehicleEnv.defaults(kind);
        env.saddled = true;
        VehicleBody b = resting(kind, 0.5, 64.0, 0.5);

        VehicleInput in = new VehicleInput();
        in.forward = true;
        float zza = in.moveInput()[1];
        assertEquals(0.98F, zza);
        float speed = (float) env.movementSpeed;
        double add = McMath.inputVector(0.0, 0.0, zza, speed, 0.0F).z();

        double expectedVz = 0.0;
        double prevZ = b.z;
        for (int tick = 0; tick < 100; tick++) {
            in.gameTime = tick;
            sim.tick(b, in, env, world);
            assertFalse(sim.notClientAuthoritative);
            double moved = cutOff(expectedVz) + add;
            expectedVz = moved * GROUND_FRICTION;
            assertEquals(moved, b.z - prevZ, EPS, "dz tick " + tick);
            assertEquals(expectedVz, b.delta.z(), EPS, "vz tick " + tick);
            assertEquals(64.0, b.y, 0.0, "y tick " + tick);
            assertEquals(RESTING_DY, b.delta.y(), EPS);
            assertTrue(b.onGround);
            assertEquals(speed, b.speed);
            prevZ = b.z;
        }
        double terminal = add * GROUND_FRICTION / (1.0 - GROUND_FRICTION);
        assertEquals(terminal, b.delta.z(), 1.0E-9);
        assertEquals(0.5, b.x, EPS);
    }

    @Test
    void horseRidingJumpFromGround() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleKind kind = VehicleKind.HORSE;
        VehicleEnv env = VehicleEnv.defaults(kind);
        env.saddled = true;
        VehicleBody b = resting(kind, 0.5, 64.0, 0.5);

        VehicleInput in = new VehicleInput();
        in.gameTime = 10;
        in.ridingJump = 100; // full charge -> scale 1.0
        sim.tick(b, in, env, world);
        assertFalse(sim.ridingJumpRejected);
        // jump impulse = JUMP_STRENGTH * 1.0 * blockJumpFactor (float), then one airborne travel step
        double impulse = (float) env.jumpStrength;
        assertEquals(64.0 + impulse, b.y, EPS);
        assertEquals((impulse - 0.08) * (double) 0.98F, b.delta.y(), EPS);
        assertFalse(b.onGround);
        assertTrue(b.standing, "horse rears on a riding jump");
        assertEquals(0.0F, b.jumpPendingScale);
    }

    @Test
    void unsaddledHorseIsNotSimulated() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleEnv env = VehicleEnv.defaults(VehicleKind.HORSE);
        VehicleBody b = resting(VehicleKind.HORSE, 0.5, 64.0, 0.5);
        VehicleInput in = new VehicleInput();
        in.forward = true;
        sim.tick(b, in, env, world);
        assertTrue(sim.notClientAuthoritative);
        assertEquals(0.5, b.z, 0.0);
    }

    // ------------------------------------------------------------------------------------------
    // pig boost
    // ------------------------------------------------------------------------------------------

    @Test
    void pigCarrotBoostCurve() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleKind kind = VehicleKind.PIG;
        VehicleEnv env = VehicleEnv.defaults(kind);
        env.saddled = true;
        env.holdingSteerItem = true;
        VehicleBody b = resting(kind, 0.5, 64.0, 0.5);
        VehicleInput in = new VehicleInput(); // pigs walk forward on their own; keys are irrelevant

        float baseSpeed = (float) (env.movementSpeed * 0.225);
        double expectedVz = 0.0;
        // 1) unboosted: converge to the base terminal speed
        for (int tick = 0; tick < 60; tick++) {
            in.gameTime = tick;
            sim.tick(b, in, env, world);
            assertEquals(baseSpeed, b.speed);
            expectedVz = (cutOff(expectedVz) + McMath.inputVector(0, 0, 1, baseSpeed, 0.0F).z()) * GROUND_FRICTION;
            assertEquals(expectedVz, b.delta.z(), EPS);
        }
        double baseTerminal = expectedVz;

        // 2) DATA_BOOST_TIME arrives (boostTimeTotal = 140), boost runs for 141 ticks
        int total = 140;
        float peakSpeed = 0.0F;
        double peakVz = 0.0;
        for (int j = 1; j <= 200; j++) {
            in.clearEvents();
            if (j == 1) {
                in.boostSync = true;
                in.boostTimeTotal = total;
            }
            in.gameTime = 60 + j;
            sim.tick(b, in, env, world);
            boolean active = j <= total + 1;
            float factor = active ? 1.0F + 1.15F * McMath.sin((float) j / total * (float) Math.PI) : 1.0F;
            float expectedSpeed = (float) (env.movementSpeed * 0.225 * factor);
            assertEquals(expectedSpeed, b.speed, "speed at boost tick " + j);
            assertEquals(active, b.boosting, "boosting at boost tick " + j);
            expectedVz = (cutOff(expectedVz) + McMath.inputVector(0, 0, 1, expectedSpeed, 0.0F).z()) * GROUND_FRICTION;
            assertEquals(expectedVz, b.delta.z(), EPS, "vz at boost tick " + j);
            assertEquals(64.0, b.y, 0.0);
            peakSpeed = Math.max(peakSpeed, b.speed);
            peakVz = Math.max(peakVz, b.delta.z());
        }
        // the curve peaks at boostTime = total / 2 with factor 1 + 1.15 = 2.15
        assertEquals(baseSpeed * 2.15F, peakSpeed, 1.0E-4);
        assertTrue(peakVz > 2.0 * baseTerminal, "boost roughly doubles the cruise speed");
        // and returns to the base speed afterwards
        assertEquals(baseSpeed, b.speed);
        assertEquals(baseTerminal, b.delta.z(), 1.0E-9);
    }

    @Test
    void pigWithoutSteerItemIsNotSimulated() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleEnv env = VehicleEnv.defaults(VehicleKind.PIG);
        env.saddled = true;
        VehicleBody b = resting(VehicleKind.PIG, 0.5, 64.0, 0.5);
        sim.tick(b, new VehicleInput(), env, world);
        assertTrue(sim.notClientAuthoritative);
    }

    // ------------------------------------------------------------------------------------------
    // strider on lava
    // ------------------------------------------------------------------------------------------

    @Test
    void striderWalksOnLavaSurface() {
        CollisionWorld world = TestWorld.world(TestWorld.pool(TestWorld.LAVA));
        VehicleKind kind = VehicleKind.STRIDER;
        VehicleEnv env = VehicleEnv.defaults(kind);
        env.saddled = true;
        env.holdingSteerItem = true;
        VehicleBody b = resting(kind, 0.5, 63.5, 0.5);
        VehicleInput in = new VehicleInput();
        double prevZ = b.z;
        for (int tick = 0; tick < 40; tick++) {
            in.gameTime = tick;
            sim.tick(b, in, env, world);
            assertEquals(63.5, b.y, 0.0, "strider stays on the lava collision shape, tick " + tick);
            assertTrue(b.onGround);
            assertFalse(b.suffocating, "warm on lava");
            assertTrue(b.isInLava());
            assertEquals((float) (env.movementSpeed * 0.55F), b.speed);
            assertTrue(b.z > prevZ);
            prevZ = b.z;
        }
    }

    @Test
    void lavaCollisionShapeIsOptIn() {
        CollisionWorld world = TestWorld.world(TestWorld.pool(TestWorld.LAVA));
        world.context(63.5, false, false, 0.0);
        assertEquals(0, world.shapeAt(TestWorld.LAVA, 0, 63, 0).length, "players never stand on lava");
        world.standOnLava(true);
        double[] shape = world.shapeAt(TestWorld.LAVA, 0, 63, 0);
        assertEquals(6, shape.length);
        assertEquals(0.5, shape[4], 0.0);
        // lava with lava above, or an entity below the half-block line: no shape
        assertEquals(0, world.shapeAt(TestWorld.LAVA, 0, 62, 0).length);
        world.context(63.2, false, false, 0.0);
        assertEquals(0, world.shapeAt(TestWorld.LAVA, 0, 63, 0).length);
    }

    // ------------------------------------------------------------------------------------------
    // kinds
    // ------------------------------------------------------------------------------------------

    @Test
    void registryNames() {
        assertSame(VehicleKind.OAK_BOAT, VehicleKind.fromRegistryName("minecraft:oak_boat"));
        assertSame(VehicleKind.BAMBOO_CHEST_RAFT, VehicleKind.fromRegistryName("BAMBOO_CHEST_RAFT"));
        assertSame(VehicleKind.CAMEL_HUSK, VehicleKind.fromRegistryName("camel_husk"));
        assertSame(VehicleKind.ZOMBIE_NAUTILUS, VehicleKind.fromRegistryName("minecraft:zombie_nautilus"));
        assertSame(VehicleKind.HAPPY_GHAST, VehicleKind.fromRegistryName("happy_ghast"));
        assertNull(VehicleKind.fromRegistryName("minecraft:cow"));
        assertNull(VehicleKind.fromRegistryName(null));
        for (VehicleKind k : VehicleKind.values()) {
            assertSame(k, VehicleKind.fromRegistryName(k.registryName()));
        }
    }

    @Test
    void minecartsAreServerAuthoritative() {
        CollisionWorld world = TestWorld.world(TestWorld.flat());
        VehicleEnv env = VehicleEnv.defaults(VehicleKind.MINECART);
        VehicleBody b = new VehicleBody(VehicleKind.MINECART, 0.5, 64.0, 0.5);
        VehicleInput in = new VehicleInput();
        in.forward = true;
        sim.tick(b, in, env, world);
        assertTrue(sim.notClientAuthoritative);
        assertFalse(VehicleKind.MINECART.canBeClientAuthoritative());
        assertEquals(64.0, b.y, 0.0);
    }

    @Test
    void stepHeightForControlledMounts() {
        assertEquals(0.0F, VehicleSimulator.maxUpStep(VehicleKind.OAK_BOAT, VehicleEnv.defaults(VehicleKind.OAK_BOAT)));
        assertEquals(1.0F, VehicleSimulator.maxUpStep(VehicleKind.PIG, VehicleEnv.defaults(VehicleKind.PIG)));
        assertEquals(1.5F, VehicleSimulator.maxUpStep(VehicleKind.CAMEL, VehicleEnv.defaults(VehicleKind.CAMEL)));
    }

    @Test
    void babyDimensions() {
        VehicleEnv env = VehicleEnv.defaults(VehicleKind.HORSE);
        env.baby = true;
        float[] d = VehicleKind.HORSE.dimensions(env, false);
        assertEquals(1.3964844F * 0.7F, d[0]);
        assertEquals(1.6F * 0.7F, d[1]);
    }
}
