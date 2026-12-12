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
        int movesPending;
        public int vehicleId = -1;
        /** The level it was added in (see {@link EntityTracker#newLevel}). */
        public int generation;
        public boolean removedPending;
        /**
         * The entity this one sits on. The server sends no positions for a passenger: the client carries it
         * along with its vehicle, so it is somewhere on that vehicle, wherever that is.
         */
        public Tracked riding;
        /** A mount or dismount the client has not confirmed yet: it is at its own place or on the vehicle. */
        public boolean rideUncertain;
        int rideChange;
        // vehicle-relevant synced state (NaN / false until the server sends it)
        public double movementSpeed = Double.NaN, jumpStrength = Double.NaN, stepHeight = Double.NaN, flyingSpeed = Double.NaN,
                scale = Double.NaN;
        /** Strider only: movement speed while it is cold ({@link #movementSpeed} is then the warm value). */
        public double movementSpeedCold = Double.NaN;
        /** More synced attributes a ridden mob moves by (NaN until sent). */
        public double gravity = Double.NaN, movementEfficiency = Double.NaN, waterMovementEfficiency = Double.NaN;
        /** Effects of a mob the player rides: vanilla sends them to its controlling rider (-1 / false = none). */
        public int jumpBoost = -1, levitation = -1;
        public boolean slowFalling, dolphinsGrace;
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
        // ---- hitbox: the synced state that sizes or places it, as last sent (EntityDims) ----
        /** The type's own size. */
        public final float baseWidth, baseHeight;
        public int shapePose, shapeSize, shapeFacing, shapePeek;
        public boolean shapeBaby, shapeFlag;
        /** A frame, painting or leash knot: placed by the block it is in, not by its coordinates. */
        public boolean shapeByBlock;
        public float shapeW, shapeH, shapeScale = Float.NaN;
        /** Added on every side: the pick radius of a projectile that can be hit back, and room for one the client moves itself. */
        public float shapeSlack;
        /** The box around the position ({@code x0,y0,z0,x1,y1,z1}) for the state last sent. */
        public final float[] shape = new float[6];
        /** Every box the client may have right now: also the ones before changes it has not confirmed or is still playing out. */
        public final float[] cover = new float[6];
        int shapePending, shapeHold;

        Tracked(int id, String type, float width, float height, double x, double y, double z) {
            this.id = id;
            this.type = type;
            this.width = width;
            this.height = height;
            this.baseWidth = width;
            this.baseHeight = height;
            shape[0] = shape[2] = cover[0] = cover[2] = -width / 2.0F;
            shape[3] = shape[5] = cover[3] = cover[5] = width / 2.0F;
            shape[4] = cover[4] = height;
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

        /**
         * Where the client certainly has this entity: the part its box covers at every position it may be at
         * (null when it is riding, interpolating or could be anywhere wider than its own box).
         */
        public Box certainBox() {
            if (riding != null) return null; // while it interpolates the client has it somewhere inside min..max
            Box b = new Box(maxX + shape[0], maxY + shape[1], maxZ + shape[2], minX + shape[3], minY + shape[4], minZ + shape[5]);
            return b.minX() < b.maxX() && b.minY() < b.maxY() && b.minZ() < b.maxZ() ? b : null;
        }

        /** Union of every hitbox the client could be targeting. */
        public Box possibleBox() {
            if (riding == null) return ownBox();
            Box seat = seatBox(0);
            return rideUncertain ? ownBox().union(seat) : seat;
        }

        private Box ownBox() {
            return new Box(minX + cover[0], minY + cover[1], minZ + cover[2], maxX + cover[3], maxY + cover[4], maxZ + cover[5]);
        }

        /** The shape was recomputed for a new entity: that is all the client has. */
        public void settle() {
            System.arraycopy(shape, 0, cover, 0, 6);
            size();
        }

        void widenCover() {
            for (int i = 0; i < 3; i++) {
                cover[i] = Math.min(cover[i], shape[i]);
                cover[i + 3] = Math.max(cover[i + 3], shape[i + 3]);
            }
            size();
        }

        private void size() {
            width = Math.max(cover[3] - cover[0], cover[5] - cover[2]);
            height = cover[4] - Math.min(0, cover[1]);
        }

        /** Every place a seat on the vehicle can put this entity: centred within the vehicle, feet near its height. */
        private Box seatBox(int depth) {
            Tracked v = riding;
            Box carrier = v.riding != null && depth < 4 ? v.seatBox(depth + 1) : v.ownBox();
            double hw = width / 2.0;
            return new Box(carrier.minX() - hw, carrier.minY() - 0.5, carrier.minZ() - hw,
                    carrier.maxX() + hw, carrier.maxY() + 0.5 + height, carrier.maxZ() + hw);
        }

        /** Left its vehicle (or the vehicle is gone): it stays where the seat was until the server sends its position. */
        void leaveSeat() {
            if (riding == null) return;
            Box seat = seatBox(0);
            double hw = width / 2.0;
            minX = seat.minX() + hw; maxX = seat.maxX() - hw;
            minZ = seat.minZ() + hw; maxZ = seat.maxZ() - hw;
            minY = seat.minY(); maxY = seat.maxY() - height;
            riding = null;
            rideUncertain = false;
            lerpTicks = LERP_STEPS + 1; // unknown until the next position packet is confirmed
        }

        // ---- recent server positions (Bedrock: when the client got them is not known exactly) ----
        private static final int HIST = 16;
        private final long[] histNanos = new long[HIST];
        private final double[] histX = new double[HIST], histY = new double[HIST], histZ = new double[HIST];
        private int histHead, histSize;

        void record(double px, double py, double pz) {
            int i = (histHead + histSize) % HIST;
            if (histSize == HIST) histHead = (histHead + 1) % HIST;
            else histSize++;
            histNanos[i] = System.nanoTime();
            histX[i] = px;
            histY[i] = py;
            histZ[i] = pz;
        }

        /**
         * Every hitbox the entity had on the server within the last {@code windowMillis}, the one it had when
         * the window began included, together with {@link #possibleBox()}.
         */
        public Box recentBox(long windowMillis) {
            Box b = possibleBox();
            if (riding != null) return b;
            long from = System.nanoTime() - windowMillis * 1_000_000L;
            double x0 = b.minX(), y0 = b.minY(), z0 = b.minZ(), x1 = b.maxX(), y1 = b.maxY(), z1 = b.maxZ();
            for (int k = histSize - 1; k >= 0; k--) {
                int i = (histHead + k) % HIST;
                x0 = Math.min(x0, histX[i] + cover[0]); y0 = Math.min(y0, histY[i] + cover[1]); z0 = Math.min(z0, histZ[i] + cover[2]);
                x1 = Math.max(x1, histX[i] + cover[3]); y1 = Math.max(y1, histY[i] + cover[4]); z1 = Math.max(z1, histZ[i] + cover[5]);
                if (histNanos[i] < from) break; // the position the window began with
            }
            return new Box(x0, y0, z0, x1, y1, z1);
        }

        public Box currentBox() {
            return new Box(x + shape[0], y + shape[1], z + shape[2], x + shape[3], y + shape[4], z + shape[5]);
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

    /** Counts levels: entities are added when their packet is written, which may be before a respawn's answer. */
    private int generation;

    /** A new level was written to the client: entities added from now on belong to it. Returns its number. */
    public int newLevel() { return ++generation; }

    /** The client entered level {@code gen}: it dropped every entity of the levels before it. */
    public void clearBefore(int gen) {
        entities.values().removeIf(t -> t.generation - gen < 0);
    }

    public Tracked add(int id, String type, float width, float height, double x, double y, double z) {
        Tracked t = new Tracked(id, type, width, height, x, y, z);
        t.generation = generation;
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
        t.record(nx, ny, nz);
        t.widen(nx, ny, nz);
        t.lerpTicks = LERP_STEPS + 1; // uncertain until confirmed, then interpolating
        t.movesPending++;
        latency.onAnswer(postPing, () -> {
            // with a later one still on its way the client is not heading for the newest place yet
            if (--t.movesPending == 0 && entities.get(id) == t) t.lerpTicks = LERP_STEPS;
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
            for (Tracked r : entities.values()) if (r.riding == t) r.leaveSeat();
        });
    }

    /**
     * The passenger list of a vehicle changed. Passengers get no position packets while they ride, so from
     * here on they are tracked as "on that vehicle"; the ones no longer listed got off.
     */
    public void setPassengers(int vehicle, int[] passengers, int postPing) {
        Tracked v = entities.get(vehicle);
        if (v == null) return;
        for (Tracked t : entities.values()) {
            if (t.riding != v) continue;
            boolean still = false;
            for (int id : passengers) if (id == t.id) { still = true; break; }
            if (still) continue;
            int change = ++t.rideChange;
            t.rideUncertain = true;
            latency.onAnswer(postPing, () -> {
                if (t.rideChange == change) t.leaveSeat();
            });
        }
        for (int id : passengers) {
            Tracked t = entities.get(id);
            if (t == null || t == v || t.riding == v) continue;
            if (t.riding != null) t.leaveSeat(); // changed vehicle: covered by both until confirmed
            int change = ++t.rideChange;
            t.riding = v;
            t.rideUncertain = true;
            latency.onAnswer(postPing, () -> {
                if (t.rideChange == change && t.riding == v) t.rideUncertain = false;
            });
        }
    }

    /**
     * {@link Tracked#shape} was recomputed from a synced value just sent. Until the client confirms it, and for
     * {@code hold} client ticks after (a change the client plays out over time), it may have the old box, the
     * new one, or one in between.
     */
    public void reshaped(Tracked t, int postPing, int hold) {
        t.widenCover();
        t.shapePending++;
        latency.onAnswer(postPing, () -> {
            t.shapePending--;
            if (hold > t.shapeHold) t.shapeHold = hold;
            if (t.shapePending == 0 && t.shapeHold == 0) t.settle();
        });
    }

    /**
     * An Ender dragon is hit on one of its eight parts, which have ids of their own right after the dragon's
     * and which only the client places. Returns the dragon a part id belongs to.
     */
    public Tracked partOwner(int id) {
        for (int i = 1; i <= 8; i++) {
            Tracked t = entities.get(id - i);
            if (t != null && t.type.equals("ender_dragon")) return t;
        }
        return null;
    }

    /** Called once per client tick: interpolation progresses. */
    public void tick() {
        for (Tracked t : entities.values()) {
            if (t.shapeHold > 0 && --t.shapeHold == 0 && t.shapePending == 0) t.settle();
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
            if (t.riding != null) continue; // somewhere on its vehicle: an uncertain collider, see below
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
            if (t.collidable && (t.lerpTicks > 0 || t.riding != null) && t.possibleBox().intersects(area.inflate(1.0))) return true;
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

    /** How many living entities certainly overlap this area on the client (each one pushes the player). */
    public int certainPushersIn(Box area, int selfId, int selfVehicle) {
        int n = 0;
        for (Tracked t : entities.values()) {
            if (!t.living || t.id == selfId || t.id == selfVehicle || t.removedPending) continue;
            Box c = t.certainBox();
            if (c != null && c.intersects(area)) n++;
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
