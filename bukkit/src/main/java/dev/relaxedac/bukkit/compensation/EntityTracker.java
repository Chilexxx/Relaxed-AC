package dev.relaxedac.bukkit.compensation;

import dev.relaxedac.bukkit.engine.math.Box;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.List;

/**
 * The client's view of other entities, built from outbound packets and latency-compensated with
 * transactions. For every entity we keep the set of positions the client could currently be rendering
 * (union of interpolation start and target while a move is uncertain or still being interpolated), so
 * reach/hitbox checks never false-flag because of latency or interpolation.
 * <p>
 * Confined to the player's Netty event loop.
 */
public final class EntityTracker {
    /** Client-side interpolation length (vanilla InterpolationHandler default). */
    public static final int LERP_STEPS = 3;

    public static final class Tracked {
        public final int id;
        public final String type;
        public float width, height;
        public boolean living;
        public boolean collidable; // boats, shulkers, happy ghasts
        public boolean player;
        /** Last position the server sent (the interpolation target). */
        public double x, y, z;
        /** All positions (feet) the client could currently have, as a box of feet positions. */
        public double minX, minY, minZ, maxX, maxY, maxZ;
        public int lerpTicks;
        public int vehicleId = -1;
        public boolean removedPending;
        // vehicle-relevant synced state (NaN / false until the server sends it)
        public double movementSpeed = Double.NaN, jumpStrength = Double.NaN, stepHeight = Double.NaN, flyingSpeed = Double.NaN,
                scale = Double.NaN;
        /** Strider only: movement speed while it is cold ({@link #movementSpeed} is then the warm value). */
        public double movementSpeedCold = Double.NaN;
        public boolean saddled, harnessed, baby, noGravity;
        /** Camel LAST_POSE_CHANGE_TICK (negative = sitting), camel SITTING pose, camel/nautilus DASH, horse rearing. */
        public long poseChangeTick;
        public boolean sittingPose, dashing, rearing;
        /**
         * The same values as they arrived, for whoever steers this entity: each is handed to the vehicle
         * physics once (an arrival has effects of its own on the client, whatever the value).
         */
        public Long poseChangeTickSync;
        public Boolean sittingPoseSync, dashSync, rearingSync;
        public Integer boostSync;
        public boolean firework;

        Tracked(int id, String type, float width, float height, double x, double y, double z) {
            this.id = id;
            this.type = type;
            this.width = width;
            this.height = height;
            this.x = x;
            this.y = y;
            this.z = z;
            minX = maxX = x;
            minY = maxY = y;
            minZ = maxZ = z;
        }

        void widen(double nx, double ny, double nz) {
            minX = Math.min(minX, nx); maxX = Math.max(maxX, nx);
            minY = Math.min(minY, ny); maxY = Math.max(maxY, ny);
            minZ = Math.min(minZ, nz); maxZ = Math.max(maxZ, nz);
        }

        void collapse() {
            minX = maxX = x;
            minY = maxY = y;
            minZ = maxZ = z;
        }

        /** Union of every hitbox the client could be targeting. */
        public Box possibleBox() {
            double hw = width / 2.0;
            return new Box(minX - hw, minY, minZ - hw, maxX + hw, maxY + height, maxZ + hw);
        }

        public Box currentBox() {
            double hw = width / 2.0;
            return new Box(x - hw, y, z - hw, x + hw, y + height, z + hw);
        }
    }

    private final Int2ObjectOpenHashMap<Tracked> entities = new Int2ObjectOpenHashMap<>();
    private final Latency latency;

    public EntityTracker(Latency latency) {
        this.latency = latency;
    }

    public Tracked get(int id) { return entities.get(id); }

    public int size() { return entities.size(); }

    public void clear() { entities.clear(); }

    public Tracked add(int id, String type, float width, float height, double x, double y, double z) {
        Tracked t = new Tracked(id, type, width, height, x, y, z);
        entities.put(id, t);
        return t;
    }

    /**
     * Records a new server position for an entity. {@code postPing} is the transaction that confirms
     * the client received it.
     */
    public void moveTo(int id, double nx, double ny, double nz, int postPing) {
        Tracked t = entities.get(id);
        if (t == null) return;
        t.x = nx;
        t.y = ny;
        t.z = nz;
        t.widen(nx, ny, nz);
        t.lerpTicks = LERP_STEPS + 1; // uncertain until confirmed, then interpolating
        latency.onAnswer(postPing, () -> {
            Tracked cur = entities.get(id);
            if (cur == t) cur.lerpTicks = LERP_STEPS;
        });
    }

    public void moveRelative(int id, double dx, double dy, double dz, int postPing) {
        Tracked t = entities.get(id);
        if (t == null) return;
        moveTo(id, t.x + dx, t.y + dy, t.z + dz, postPing);
    }

    public void remove(int id, int postPing) {
        Tracked t = entities.get(id);
        if (t == null) return;
        t.removedPending = true;
        latency.onAnswer(postPing, () -> {
            if (entities.get(id) == t) entities.remove(id);
        });
    }

    /** Called once per client tick: interpolation progresses. */
    public void tick() {
        for (Tracked t : entities.values()) {
            if (t.lerpTicks > 0 && t.lerpTicks <= LERP_STEPS) {
                if (--t.lerpTicks == 0) t.collapse();
            }
        }
    }

    /** Collidable entity boxes near an area (boats, shulkers, happy ghasts) for the physics engine. */
    public List<Box> collidersNear(Box area, int selfVehicle) {
        return collidersNear(area, selfVehicle, Integer.MIN_VALUE);
    }

    /** Collidable entity boxes near an area, excluding the player's vehicle and one more entity. */
    public List<Box> collidersNear(Box area, int selfVehicle, int exclude) {
        List<Box> out = null;
        for (Tracked t : entities.values()) {
            if (!t.collidable || t.id == selfVehicle || t.id == exclude) continue;
            Box b = t.possibleBox();
            if (!b.intersects(area.inflate(2.0))) continue;
            if (out == null) out = new ArrayList<>(2);
            // only certain positions collide deterministically; uncertain ones are handled as an exemption
            out.add(t.currentBox());
        }
        return out == null ? List.of() : out;
    }

    /** True when an uncertain or interpolating collidable entity overlaps the area. */
    public boolean uncertainColliderNear(Box area) {
        return uncertainColliderNear(area, Integer.MIN_VALUE);
    }

    /** As above, leaving out one entity (the vehicle the player steers: it is where the client says). */
    public boolean uncertainColliderNear(Box area, int exclude) {
        for (Tracked t : entities.values()) {
            if (t.id == exclude) continue;
            if (t.collidable && t.lerpTicks > 0 && t.possibleBox().intersects(area.inflate(1.0))) return true;
        }
        return false;
    }

    public Iterable<Tracked> all() { return entities.values(); }

    /**
     * Client-side entity pushing ({@code LivingEntity#pushEntities}: on the client every living entity
     * pushes players whose box it overlaps, and the local player pushes other players). True when any
     * living entity could overlap the area, so the push cannot be ruled out.
     */
    /** How many living entities may overlap this area (each can push the player by up to 0.05 per axis). */
    public int pushCandidatesNear(Box area, int selfId, int selfVehicle) {
        int n = 0;
        for (Tracked t : entities.values()) {
            if (!t.living || t.id == selfId || t.id == selfVehicle || t.removedPending) continue;
            if (t.possibleBox().intersects(area)) n++;
        }
        return n;
    }

    public boolean pushCandidateNear(Box area, int selfId, int selfVehicle) {
        for (Tracked t : entities.values()) {
            if (!t.living || t.id == selfId || t.id == selfVehicle || t.removedPending) continue;
            if (t.possibleBox().intersects(area)) return true;
        }
        return false;
    }
}
