package dev.relaxedac.bukkit.engine.vehicle;

import dev.relaxedac.bukkit.engine.block.BlockTable;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.world.BlockView;

import java.util.List;

/** Hand-built block table and block views for the vehicle tests. */
final class TestWorld {
    static final int AIR = 0;
    static final int STONE = 1;
    static final int WATER = 2;
    static final int LAVA = 3;
    static final int ICE = 4;

    static final BlockTable TABLE = buildTable();

    private TestWorld() {
    }

    private static BlockTable buildTable() {
        int n = 5;
        int[] flags = new int[n];
        float[] friction = new float[n];
        float[] speed = new float[n];
        float[] jump = new float[n];
        float[] bounce = new float[n];
        byte[] amount = new byte[n];
        float[] ownHeight = new float[n];
        byte[] facing = new byte[n];
        double[][] boxes = new double[n][];
        double[][] yCoords = new double[n][];
        String[] names = {"air", "stone", "water", "lava", "ice"};
        for (int i = 0; i < n; i++) {
            friction[i] = 0.6F;
            speed[i] = 1.0F;
            jump[i] = 1.0F;
            facing[i] = -1;
            boxes[i] = BlockTable.empty();
            yCoords[i] = BlockTable.empty();
        }
        flags[AIR] = BlockTable.F_AIR;
        boxes[STONE] = BlockTable.FULL;
        yCoords[STONE] = new double[]{0, 1};
        boxes[ICE] = BlockTable.FULL;
        yCoords[ICE] = new double[]{0, 1};
        friction[ICE] = 0.98F;
        flags[ICE] = BlockTable.F_ICE;
        flags[WATER] = BlockTable.F_WATER | BlockTable.F_FLUID_SOURCE | BlockTable.F_WATER_BLOCK | BlockTable.F_LIQUID_BLOCK;
        flags[LAVA] = BlockTable.F_LAVA | BlockTable.F_FLUID_SOURCE | BlockTable.F_LIQUID_BLOCK;
        amount[WATER] = 8;
        amount[LAVA] = 8;
        ownHeight[WATER] = 8 / 9.0F;
        ownHeight[LAVA] = 8 / 9.0F;
        BlockTable t = new BlockTable(n, flags, friction, speed, jump, bounce, amount, ownHeight, facing, boxes, yCoords,
                names, AIR, WATER, new byte[n], new float[n], new float[n]);
        int[] flags2 = new int[n];
        byte[] sturdy = new byte[n];
        flags2[STONE] = BlockTable.G_BLOCKS_MOTION | BlockTable.G_FULL_COLLISION | BlockTable.G_SUFFOCATING;
        flags2[ICE] = BlockTable.G_BLOCKS_MOTION | BlockTable.G_FULL_COLLISION | BlockTable.G_SUFFOCATING;
        sturdy[STONE] = 0x3F;
        sturdy[ICE] = 0x3F;
        t.setSecondary(flags2, sturdy);
        return t;
    }

    /** Stone below y=64, air above. */
    static BlockView flat() {
        return (x, y, z) -> y < 64 ? STONE : AIR;
    }

    /** Stone below y=60, a still pool of the given fluid in y=60..63, air above. */
    static BlockView pool(int fluid) {
        return (x, y, z) -> y < 60 ? STONE : y < 64 ? fluid : AIR;
    }

    static CollisionWorld world(BlockView view) {
        return new CollisionWorld(view, TABLE, List.of());
    }
}
