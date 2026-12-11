package dev.relaxedac.bukkit.nms;

import dev.relaxedac.bukkit.compensation.EntityTracker;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.decoration.painting.PaintingVariant;
import net.minecraft.world.item.ItemStack;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The hitbox the client gives an entity, from what the server told it: its type, and the synced state that
 * changes its size or place (slime size, baby, pose, a shulker's lid, the wall a frame hangs on ...).
 * <p>
 * The size of a mob in each pose, grown-up and baby, is read once from the server's own entity classes, so it
 * is the size vanilla uses. Everything that makes a box <em>larger</em> than its type's size is computed here
 * from the rule in the vanilla class, and does not depend on that table.
 */
public final class EntityDims {
    private static final Pose[] POSES = Pose.values();
    private static final int STANDING = Pose.STANDING.ordinal();

    /** Which synced field says "baby" for this type. */
    private static final int BABY_NONE = -1;

    private record Sizes(float[][][] rows, int babyId) {
    }

    /** type -> [grown-up, baby][pose] -> {width, height, fixed (1) or scaled by the scale attribute (0)}. */
    private static volatile Map<String, Sizes> table = Map.of();
    private static volatile float defaultPaintingW = 1, defaultPaintingH = 1;

    private static final int ZOMBIE_BABY_ID, PIGLIN_BABY_ID, ZOGLIN_BABY_ID, CUBE_SIZE_ID, PHANTOM_SIZE_ID, SALMON_TYPE_ID,
            PUFF_STATE_ID, POLAR_STANDING_ID, SHULKER_FACE_ID, SHULKER_PEEK_ID, STAND_FLAGS_ID, INTERACTION_W_ID,
            INTERACTION_H_ID, HANGING_DIR_ID, FRAME_ITEM_ID, PAINTING_VARIANT_ID;

    static {
        ZOMBIE_BABY_ID = id(net.minecraft.world.entity.monster.zombie.Zombie.class, "DATA_BABY_ID");
        PIGLIN_BABY_ID = id(net.minecraft.world.entity.monster.piglin.Piglin.class, "DATA_BABY_ID");
        ZOGLIN_BABY_ID = id(net.minecraft.world.entity.monster.Zoglin.class, "DATA_BABY_ID");
        CUBE_SIZE_ID = id(net.minecraft.world.entity.monster.cubemob.AbstractCubeMob.class, "ID_SIZE");
        PHANTOM_SIZE_ID = id(net.minecraft.world.entity.monster.Phantom.class, "ID_SIZE");
        SALMON_TYPE_ID = id(net.minecraft.world.entity.animal.fish.Salmon.class, "DATA_TYPE");
        PUFF_STATE_ID = id(net.minecraft.world.entity.animal.fish.Pufferfish.class, "PUFF_STATE");
        POLAR_STANDING_ID = id(net.minecraft.world.entity.animal.polarbear.PolarBear.class, "DATA_STANDING_ID");
        SHULKER_FACE_ID = id(net.minecraft.world.entity.monster.Shulker.class, "DATA_ATTACH_FACE_ID");
        SHULKER_PEEK_ID = id(net.minecraft.world.entity.monster.Shulker.class, "DATA_PEEK_ID");
        STAND_FLAGS_ID = id(net.minecraft.world.entity.decoration.ArmorStand.class, "DATA_CLIENT_FLAGS");
        INTERACTION_W_ID = id(net.minecraft.world.entity.Interaction.class, "DATA_WIDTH_ID");
        INTERACTION_H_ID = id(net.minecraft.world.entity.Interaction.class, "DATA_HEIGHT_ID");
        HANGING_DIR_ID = id(net.minecraft.world.entity.decoration.HangingEntity.class, "DATA_DIRECTION");
        FRAME_ITEM_ID = id(net.minecraft.world.entity.decoration.ItemFrame.class, "DATA_ITEM");
        PAINTING_VARIANT_ID = id(net.minecraft.world.entity.decoration.painting.Painting.class, "DATA_PAINTING_VARIANT_ID");
    }

    private EntityDims() {
    }

    /** A synced field this build does not have is simply never matched. */
    private static int id(Class<?> owner, String field) {
        try {
            Field f = owner.getDeclaredField(field);
            f.setAccessible(true);
            return ((EntityDataAccessor<?>) f.get(null)).id();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -2;
        }
    }

    /**
     * Reads the size of every mob type in every pose from the server's entity classes. Called once on the
     * server thread while the plugin starts. A type that cannot be read keeps its type size, which is never
     * smaller than the real one.
     */
    public static void init(Logger log) {
        Map<String, Sizes> out = new HashMap<>();
        int failed = 0;
        try {
            Object craft = org.bukkit.Bukkit.getServer();
            MinecraftServer server = (MinecraftServer) craft.getClass().getMethod("getServer").invoke(craft);
            ServerLevel level = server.overworld();
            if (level == null) return;
            server.registryAccess().lookup(Registries.PAINTING_VARIANT).flatMap(r -> r.getAny()).ifPresent(h -> {
                defaultPaintingW = h.value().width();
                defaultPaintingH = h.value().height();
            });
            for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
                String name = VanillaData.typeName(type);
                if (!VanillaData.isLiving(type) || name.equals("player")) continue;
                try {
                    Entity made = type.create(level, EntitySpawnReason.LOAD);
                    if (!(made instanceof LivingEntity living)) continue;
                    float[][][] rows = new float[2][][];
                    rows[0] = poses(living);
                    int babyId = BABY_NONE;
                    if (living instanceof AgeableMob) babyId = VanillaData.BABY_ID;
                    else if (living instanceof net.minecraft.world.entity.monster.zombie.Zombie) babyId = ZOMBIE_BABY_ID;
                    else if (living instanceof net.minecraft.world.entity.monster.piglin.Piglin) babyId = PIGLIN_BABY_ID;
                    else if (living instanceof net.minecraft.world.entity.monster.Zoglin) babyId = ZOGLIN_BABY_ID;
                    if (babyId >= 0 && living instanceof Mob mob) {
                        mob.setBaby(true);
                        if (living.isBaby()) rows[1] = poses(living);
                    }
                    out.put(name, new Sizes(rows, rows[1] == null ? BABY_NONE : babyId));
                } catch (Throwable t) {
                    failed++;
                }
            }
        } catch (Throwable t) {
            log.log(Level.WARNING, "Entity sizes could not be read from the server; type sizes are used", t);
        }
        table = out;
        if (failed > 0) log.info("Entity sizes: " + failed + " types keep their type size");
    }

    private static float[][] poses(LivingEntity e) {
        float[][] rows = new float[POSES.length][];
        for (Pose p : POSES) {
            EntityDimensions d = e.getDimensions(p);
            rows[p.ordinal()] = new float[]{d.width(), d.height(), d.fixed() ? 1 : 0};
        }
        return rows;
    }

    // players are not made from their type: Avatar.POSES
    private static final float[][] PLAYER = new float[POSES.length][];

    static {
        for (Pose p : POSES) {
            PLAYER[p.ordinal()] = switch (p) {
                case SLEEPING, DYING -> new float[]{0.2F, 0.2F, 1};
                case FALL_FLYING, SWIMMING, SPIN_ATTACK -> new float[]{0.6F, 0.6F, 0};
                case CROUCHING -> new float[]{0.6F, 1.5F, 0};
                default -> new float[]{0.6F, 1.8F, 0};
            };
        }
    }

    /**
     * Takes one synced value. Returns -1 when it does not change the hitbox, else the number of client ticks
     * the change takes to play out on the client (0: at once).
     */
    public static int onData(EntityTracker.Tracked t, SynchedEntityData.DataValue<?> v) {
        int id = v.id();
        Object o = v.value();
        if (id == VanillaData.POSE_ID && o instanceof Pose pose) {
            if (!t.living) return -1;
            t.shapePose = pose.ordinal();
            return 0;
        }
        switch (t.type) {
            case "slime", "magma_cube" -> {
                if (id == CUBE_SIZE_ID && o instanceof Integer size) {
                    t.shapeSize = Math.max(1, Math.min(127, size));
                    return 0;
                }
            }
            case "phantom" -> {
                if (id == PHANTOM_SIZE_ID && o instanceof Integer size) {
                    t.shapeSize = Math.max(0, Math.min(64, size));
                    return 0;
                }
            }
            case "salmon" -> {
                if (id == SALMON_TYPE_ID && o instanceof Integer variant) {
                    t.shapeSize = variant;
                    return 0;
                }
            }
            case "pufferfish" -> {
                if (id == PUFF_STATE_ID && o instanceof Integer puff) {
                    t.shapeSize = puff;
                    return 0;
                }
            }
            case "polar_bear" -> {
                if (id == POLAR_STANDING_ID && o instanceof Boolean standing) {
                    t.shapeFlag = standing;
                    return 8; // six ticks of rearing up or coming down
                }
            }
            case "shulker" -> {
                if (id == SHULKER_FACE_ID && o instanceof Direction face) {
                    t.shapeFacing = face.get3DDataValue();
                    return 0;
                }
                if (id == SHULKER_PEEK_ID && o instanceof Byte peek) {
                    t.shapePeek = peek;
                    return 25; // the lid moves 0.05 of its way a tick
                }
            }
            case "armor_stand" -> {
                if (id == STAND_FLAGS_ID && o instanceof Byte flags) {
                    t.shapeSize = flags;
                    return 0;
                }
            }
            case "interaction" -> {
                if (id == INTERACTION_W_ID && o instanceof Float w) {
                    t.shapeW = w;
                    return 0;
                }
                if (id == INTERACTION_H_ID && o instanceof Float h) {
                    t.shapeH = h;
                    return 0;
                }
            }
            case "item_frame", "glow_item_frame" -> {
                if (id == HANGING_DIR_ID && o instanceof Direction dir) {
                    t.shapeFacing = dir.get3DDataValue();
                    return 0;
                }
                if (id == FRAME_ITEM_ID && o instanceof ItemStack stack) {
                    t.shapeFlag = stack.has(DataComponents.MAP_ID);
                    return 0;
                }
            }
            case "painting" -> {
                if (id == HANGING_DIR_ID && o instanceof Direction dir) {
                    t.shapeFacing = dir.get3DDataValue();
                    return 0;
                }
                if (id == PAINTING_VARIANT_ID && o instanceof Holder<?> h && h.value() instanceof PaintingVariant variant) {
                    t.shapeW = variant.width();
                    t.shapeH = variant.height();
                    return 0;
                }
            }
            default -> {
            }
        }
        Sizes s = table.get(t.type);
        if (s != null && s.babyId >= 0 && id == s.babyId && o instanceof Boolean baby) {
            t.shapeBaby = baby;
            return 0;
        }
        return -1;
    }

    /** What a new entity starts with before any synced value arrives. */
    public static void defaults(EntityTracker.Tracked t, int addData) {
        switch (t.type) {
            case "slime", "magma_cube" -> t.shapeSize = 1;
            case "salmon" -> t.shapeSize = 1;
            case "interaction" -> t.shapeW = t.shapeH = 1;
            case "shulker" -> t.shapeFacing = Direction.DOWN.get3DDataValue();
            case "leash_knot" -> t.shapeByBlock = true;
            case "item_frame", "glow_item_frame" -> {
                t.shapeByBlock = true;
                t.shapeFacing = addData;
            }
            case "painting" -> {
                t.shapeByBlock = true;
                t.shapeFacing = addData;
                t.shapeW = defaultPaintingW;
                t.shapeH = defaultPaintingH;
            }
            default -> {
            }
        }
    }

    /** True for the entities whose place is the centre of their box (frames and paintings on a wall). */
    public static boolean centred(String type) {
        return type.equals("item_frame") || type.equals("glow_item_frame") || type.equals("painting");
    }

    /** Writes the box around the entity's position ({@code x0,y0,z0,x1,y1,z1}) for the state the tracker holds. */
    public static void shape(EntityTracker.Tracked t, float[] out) {
        float w = t.baseWidth, h = t.baseHeight;
        float scale = Float.isNaN(t.shapeScale) ? 1 : t.shapeScale;
        switch (t.type) {
            case "item_frame", "glow_item_frame" -> {
                frame(t, out, t.shapeFlag ? 1 : 0.75, t.shapeFlag ? 1 : 0.75, 0, 0);
                return;
            }
            case "painting" -> {
                frame(t, out, t.shapeW, t.shapeH, ((int) t.shapeW) % 2 == 0 ? 0.5 : 0, ((int) t.shapeH) % 2 == 0 ? 0.5 : 0);
                return;
            }
            case "leash_knot" -> {
                double cx = Math.floor(t.x) + 0.5 - t.x, cy = Math.floor(t.y) + 0.375 - t.y, cz = Math.floor(t.z) + 0.5 - t.z;
                set(out, cx - w / 2.0, cy, cz - w / 2.0, cx + w / 2.0, cy + h, cz + w / 2.0);
                return;
            }
            case "shulker" -> {
                float s = Math.min(scale, 3.0F);
                Direction open = Direction.from3DDataValue(t.shapeFacing).getOpposite();
                float amount = Math.max(0, Math.min(100, t.shapePeek)) * 0.01F;
                double lift = (0.5 - Math.sin((0.5 + amount) * Math.PI) * 0.5) * s;
                double x0 = -s * 0.5, y0 = 0, z0 = -s * 0.5, x1 = s * 0.5, y1 = s, z1 = s * 0.5;
                double ex = open.getStepX() * lift, ey = open.getStepY() * lift, ez = open.getStepZ() * lift;
                set(out, x0 + Math.min(0, ex), y0 + Math.min(0, ey), z0 + Math.min(0, ez),
                        x1 + Math.max(0, ex), y1 + Math.max(0, ey), z1 + Math.max(0, ez));
                return;
            }
            case "wind_charge", "breeze_wind_charge" -> {
                float r = t.shapeSlack;
                set(out, -w / 2.0 - r, -0.15F - r, -w / 2.0 - r, w / 2.0 + r, -0.15F + h + r, w / 2.0 + r);
                return;
            }
            case "interaction" -> {
                w = t.shapeW;
                h = t.shapeH;
                scale = 1;
            }
            case "slime", "magma_cube" -> {
                w *= t.shapeSize;
                h *= t.shapeSize;
            }
            case "phantom" -> {
                float f = 1.0F + 0.15F * t.shapeSize;
                w *= f;
                h *= f;
            }
            case "salmon" -> {
                float f = t.shapeSize == 0 ? 0.5F : t.shapeSize == 2 ? 1.5F : 1.0F;
                w *= f;
                h *= f;
            }
            case "pufferfish" -> {
                float f = t.shapeSize == 0 ? 0.5F : t.shapeSize == 1 ? 0.7F : 1.0F;
                w *= f;
                h *= f;
            }
            case "armor_stand" -> {
                if ((t.shapeSize & 16) != 0) { // marker: nothing to hit
                    w = h = 0;
                    scale = 1;
                } else if ((t.shapeSize & 1) != 0) {
                    w *= 0.5F;
                    h *= 0.5F;
                }
            }
            case "ender_dragon" -> scale = 1;
            case "player" -> {
                float[] row = PLAYER[t.shapePose >= 0 && t.shapePose < PLAYER.length ? t.shapePose : STANDING];
                w = row[0];
                h = row[1];
                if (row[2] != 0) scale = 1;
            }
            default -> {
                if (t.type.equals("happy_ghast")) scale = Math.min(scale, 1.0F);
                if (!t.living) {
                    scale = 1;
                    break;
                }
                Sizes s = table.get(t.type);
                float[] row = null;
                if (s != null) {
                    float[][] rows = t.shapeBaby && s.rows[1] != null ? s.rows[1] : s.rows[0];
                    row = rows[t.shapePose >= 0 && t.shapePose < rows.length ? t.shapePose : STANDING];
                } else if (t.shapePose == Pose.SLEEPING.ordinal()) {
                    row = PLAYER[t.shapePose];
                }
                if (row != null) {
                    w = row[0];
                    h = row[1];
                    if (row[2] != 0) scale = 1;
                }
                if (t.type.equals("warden") && (t.shapePose == Pose.DIGGING.ordinal() || t.shapePose == Pose.EMERGING.ordinal())) {
                    h = 1.0F;
                    scale = 1;
                }
                if (t.type.equals("polar_bear") && t.shapeFlag) h *= 2.0F;
            }
        }
        w *= scale;
        h *= scale;
        float r = t.shapeSlack;
        set(out, -w / 2.0 - r, -r, -w / 2.0 - r, w / 2.0 + r, h + r, w / 2.0 + r);
    }

    /** A frame or painting flat against the wall behind the block it is in. */
    private static void frame(EntityTracker.Tracked t, float[] out, double width, double height, double sideways, double up) {
        Direction dir = Direction.from3DDataValue(t.shapeFacing);
        double cx = Math.floor(t.x) + 0.5 - dir.getStepX() * 0.46875;
        double cy = Math.floor(t.y) + 0.5 - dir.getStepY() * 0.46875;
        double cz = Math.floor(t.z) + 0.5 - dir.getStepZ() * 0.46875;
        if (dir.getAxis().isHorizontal()) {
            Direction left = dir.getCounterClockWise();
            cx += left.getStepX() * sideways;
            cz += left.getStepZ() * sideways;
            cy += up;
        }
        double sx = dir.getAxis() == Direction.Axis.X ? 0.0625 : width;
        double sy = dir.getAxis() == Direction.Axis.Y ? 0.0625 : height;
        double sz = dir.getAxis() == Direction.Axis.Z ? 0.0625 : width;
        set(out, cx - sx / 2 - t.x, cy - sy / 2 - t.y, cz - sz / 2 - t.z, cx + sx / 2 - t.x, cy + sy / 2 - t.y, cz + sz / 2 - t.z);
    }

    private static void set(float[] out, double x0, double y0, double z0, double x1, double y1, double z1) {
        // outwards, so the box never loses a float's worth of what the client has
        out[0] = Math.nextDown((float) x0);
        out[1] = Math.nextDown((float) y0);
        out[2] = Math.nextDown((float) z0);
        out[3] = Math.nextUp((float) x1);
        out[4] = Math.nextUp((float) y1);
        out[5] = Math.nextUp((float) z1);
    }
}
