package dev.relaxedac.bukkit.nms;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.SoulSandBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WebBlock;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Builds the {@link BlockTable} from vanilla's block state registry. Runs once on the main thread at
 * startup; every value comes from the running server's own code, so the table is exact for the
 * Minecraft version the server runs.
 */
public final class BlockTableBuilder {
    private BlockTableBuilder() {
    }

    public static BlockTable build(Logger log) {
        int size = Block.BLOCK_STATE_REGISTRY.size();
        int[] flags = new int[size];
        float[] friction = new float[size];
        float[] speed = new float[size];
        float[] jump = new float[size];
        float[] bounce = new float[size];
        byte[] fluidAmount = new byte[size];
        float[] fluidHeight = new float[size];
        byte[] facing = new byte[size];
        double[][] boxes = new double[size][];
        double[][] yCoords = new double[size][];
        double[][] xCoords = new double[size][], zCoords = new double[size][];
        Map<VoxelShape, double[]> xCache = new IdentityHashMap<>(), zCache = new IdentityHashMap<>();
        String[] names = new String[size];
        byte[] offsetType = new byte[size];
        float[] offsetMaxH = new float[size];
        float[] offsetMaxV = new float[size];
        Map<VoxelShape, double[]> boxCache = new IdentityHashMap<>();
        Map<VoxelShape, double[]> coordCache = new IdentityHashMap<>();
        Method maxH = findMethod("getMaxHorizontalOffset");
        Method maxV = findMethod("getMaxVerticalOffset");
        int failures = 0;
        int[] flags2 = new int[size];
        byte[] sturdy = new byte[size];
        Direction[] dirs = Direction.values();

        for (int id = 0; id < size; id++) {
            BlockState s = Block.BLOCK_STATE_REGISTRY.byId(id);
            facing[id] = -1;
            if (s == null) {
                boxes[id] = BlockTable.empty();
                yCoords[id] = BlockTable.empty();
                names[id] = "null";
                flags[id] = BlockTable.F_AIR;
                friction[id] = 0.6F; speed[id] = 1F; jump[id] = 1F;
                continue;
            }
            Block b = s.getBlock();
            try {
                int g = 0;
                if (s.blocksMotion()) g |= BlockTable.G_BLOCKS_MOTION;
                if (s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) g |= BlockTable.G_FULL_COLLISION;
                if (s.isSuffocating(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) g |= BlockTable.G_SUFFOCATING;
                if (b instanceof net.minecraft.world.level.block.PotentSulfurBlock) {
                    var st = s.getValue(net.minecraft.world.level.block.PotentSulfurBlock.STATE);
                    if (st == net.minecraft.world.level.block.state.properties.PotentSulfurState.ERUPTING
                            || st == net.minecraft.world.level.block.state.properties.PotentSulfurState.CONTINUOUS) {
                        g |= BlockTable.G_GEYSER;
                    }
                }
                flags2[id] = g;
                int sf = 0;
                for (Direction d : dirs) if (s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, d)) sf |= 1 << d.ordinal();
                sturdy[id] = (byte) sf;
            } catch (Throwable ignored) {
                // context-dependent; keep defaults
            }
            names[id] = BuiltInRegistries.BLOCK.getKey(b).getPath();
            friction[id] = b.getFriction();
            speed[id] = b.getSpeedFactor();
            jump[id] = b.getJumpFactor();
            bounce[id] = b.getBounceRestitution();
            int f = 0;
            if (s.isAir()) f |= BlockTable.F_AIR;
            if (s.is(BlockTags.CLIMBABLE)) f |= BlockTable.F_CLIMBABLE;
            if (s.is(BlockTags.FENCES)) f |= BlockTable.F_FENCE;
            if (s.is(BlockTags.WALLS) || b instanceof FenceGateBlock) f |= BlockTable.F_WALL_OR_GATE;
            if (s.is(BlockTags.SUPPRESSES_BOUNCE)) f |= BlockTable.F_SUPPRESSES_BOUNCE;
            if (s.is(BlockTags.CAN_GLIDE_THROUGH)) f |= BlockTable.F_CAN_GLIDE_THROUGH;
            if (s.is(BlockTags.ICE)) f |= BlockTable.F_ICE;
            if (s.canBeReplaced()) f |= BlockTable.F_REPLACEABLE;
            if (b instanceof ScaffoldingBlock) {
                f |= BlockTable.F_SCAFFOLDING;
                if (s.getValue(ScaffoldingBlock.BOTTOM)) f |= BlockTable.F_SCAFFOLDING_BOTTOM;
                if (s.getValue(ScaffoldingBlock.DISTANCE) != 0) f |= BlockTable.F_SCAFFOLDING_DISTANCE;
            }
            if (b instanceof PowderSnowBlock) f |= BlockTable.F_POWDER_SNOW;
            if (b instanceof WebBlock) f |= BlockTable.F_COBWEB;
            if (b instanceof SweetBerryBushBlock) f |= BlockTable.F_BERRY_BUSH;
            if (b instanceof HoneyBlock) f |= BlockTable.F_HONEY;
            if (b instanceof SlimeBlock) f |= BlockTable.F_SLIME;
            if (b instanceof MagmaBlock) f |= BlockTable.F_MAGMA;
            if (b instanceof SoulSandBlock) f |= BlockTable.F_SOUL_SAND;
            if (b instanceof LiquidBlock) f |= BlockTable.F_LIQUID_BLOCK;
            if (b instanceof BubbleColumnBlock) {
                f |= BlockTable.F_BUBBLE_COLUMN;
                if (s.getValue(BubbleColumnBlock.DRAG_DOWN)) f |= BlockTable.F_BUBBLE_DRAG_DOWN;
            }
            if (b instanceof TrapDoorBlock) {
                f |= BlockTable.F_TRAPDOOR;
                if (s.getValue(TrapDoorBlock.OPEN)) f |= BlockTable.F_TRAPDOOR_OPEN;
                facing[id] = (byte) s.getValue(TrapDoorBlock.FACING).ordinal();
            }
            if (b instanceof LadderBlock) {
                f |= BlockTable.F_LADDER;
                facing[id] = (byte) s.getValue(LadderBlock.FACING).ordinal();
            }
            if (b instanceof ShulkerBoxBlock || b instanceof MovingPistonBlock) f |= BlockTable.F_UNCERTAIN_SHAPE;
            if (s.is(Blocks.WATER)) f |= BlockTable.F_WATER_BLOCK;
            FluidState fs = s.getFluidState();
            if (!fs.isEmpty()) {
                if (fs.is(FluidTags.WATER)) f |= BlockTable.F_WATER;
                if (fs.is(FluidTags.LAVA)) f |= BlockTable.F_LAVA;
                if (fs.isSource()) f |= BlockTable.F_FLUID_SOURCE;
                if (fs.hasProperty(FlowingFluid.FALLING) && fs.getValue(FlowingFluid.FALLING)) f |= BlockTable.F_FLUID_FALLING;
                fluidAmount[id] = (byte) fs.getAmount();
                fluidHeight[id] = fs.getOwnHeight();
            }

            VoxelShape shape;
            Vec3 baseOffset = Vec3.ZERO;
            try {
                shape = s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                if (s.hasOffsetFunction()) {
                    f |= BlockTable.F_OFFSET_SHAPE;
                    offsetType[id] = (byte) (s.getOffset(new BlockPos(0, 1, 0)).y != 0 || probeVertical(s) ? 2 : 1);
                    offsetMaxH[id] = invokeFloat(maxH, b, 0.25F);
                    offsetMaxV[id] = invokeFloat(maxV, b, 0.2F);
                    baseOffset = s.getOffset(BlockPos.ZERO);
                }
            } catch (Throwable t) {
                failures++;
                shape = null;
                f |= BlockTable.F_UNCERTAIN_SHAPE;
            }
            flags[id] = f;
            if (shape == null) {
                boxes[id] = BlockTable.FULL;
                yCoords[id] = new double[]{0, 1};
                continue;
            }
            if (b instanceof PowderSnowBlock) {
                // Context dependent: solid only for leather-boot wearers standing on top. Store the full cube;
                // the collision engine applies the vanilla context rules.
                boxes[id] = BlockTable.FULL;
                yCoords[id] = new double[]{0, 1};
                continue;
            }
            final Vec3 off = baseOffset;
            boxes[id] = off == Vec3.ZERO ? boxCache.computeIfAbsent(shape, BlockTableBuilder::flatten) : shift(flatten(shape), -off.x, -off.y, -off.z);
            yCoords[id] = off == Vec3.ZERO ? coordCache.computeIfAbsent(shape, BlockTableBuilder::coords) : shiftCoords(coords(shape), -off.y);
            if (off == Vec3.ZERO) {
                xCoords[id] = xCache.computeIfAbsent(shape, sh -> sideCoords(sh, Direction.Axis.X));
                zCoords[id] = zCache.computeIfAbsent(shape, sh -> sideCoords(sh, Direction.Axis.Z));
                if (xCoords[id].length == 0) xCoords[id] = null;
                if (zCoords[id].length == 0) zCoords[id] = null;
            }
        }
        int air = Block.getId(Blocks.AIR.defaultBlockState());
        int water = Block.getId(Blocks.WATER.defaultBlockState());
        if (failures > 0) log.warning("Block table: " + failures + " states had context-dependent shapes; treated as uncertain.");
        BlockTable table = new BlockTable(size, flags, friction, speed, jump, bounce, fluidAmount, fluidHeight, facing, boxes, yCoords,
                names, air, water, offsetType, offsetMaxH, offsetMaxV);
        table.setSecondary(flags2, sturdy);
        table.setSideCoords(xCoords, zCoords);
        return table;
    }

    private static boolean probeVertical(BlockState s) {
        for (int x = 0; x < 16; x++) {
            if (s.getOffset(new BlockPos(x, 0, x * 7)).y != 0) return true;
        }
        return false;
    }

    private static double[] flatten(VoxelShape shape) {
        if (shape.isEmpty()) return BlockTable.empty();
        List<AABB> list = shape.toAabbs();
        double[] out = new double[list.size() * 6];
        int i = 0;
        for (AABB a : list) {
            out[i++] = a.minX; out[i++] = a.minY; out[i++] = a.minZ;
            out[i++] = a.maxX; out[i++] = a.maxY; out[i++] = a.maxZ;
        }
        return out;
    }

    /** The shape's grid lines along a horizontal axis when one of its boxes spans more than one cell that way, else empty. */
    private static double[] sideCoords(VoxelShape shape, Direction.Axis axis) {
        if (shape.isEmpty()) return BlockTable.empty();
        double[] lines = shape.getCoords(axis).toDoubleArray();
        for (AABB a : shape.toAabbs()) {
            for (double line : lines) {
                if (line > a.min(axis) && line < a.max(axis)) return lines;
            }
        }
        return BlockTable.empty();
    }

    private static double[] coords(VoxelShape shape) {
        if (shape.isEmpty()) return BlockTable.empty();
        DoubleList list = shape.getCoords(Direction.Axis.Y);
        return list.toDoubleArray();
    }

    private static double[] shift(double[] boxes, double dx, double dy, double dz) {
        double[] out = boxes.clone();
        for (int i = 0; i < out.length; i += 6) {
            out[i] += dx; out[i + 1] += dy; out[i + 2] += dz;
            out[i + 3] += dx; out[i + 4] += dy; out[i + 5] += dz;
        }
        return out;
    }

    private static double[] shiftCoords(double[] c, double dy) {
        double[] out = c.clone();
        for (int i = 0; i < out.length; i++) out[i] += dy;
        return out;
    }

    private static Method findMethod(String name) {
        try {
            Method m = Block.class.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException | RuntimeException e) {
            try {
                Method m = net.minecraft.world.level.block.state.BlockBehaviour.class.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (ReflectiveOperationException | RuntimeException e2) {
                return null;
            }
        }
    }

    private static float invokeFloat(Method m, Block b, float def) {
        if (m == null) return def;
        try {
            return (float) m.invoke(b);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return def;
        }
    }

    /** Keeps {@link BlockStateProperties} referenced so the class is initialized before use. */
    static void touch() {
        BlockStateProperties.FALLING.getName();
    }
}
