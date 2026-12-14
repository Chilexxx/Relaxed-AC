package dev.relaxedac.bukkit.data;

import dev.relaxedac.bukkit.compensation.EntityAllowance;
import dev.relaxedac.bukkit.compensation.Compensated;
import dev.relaxedac.bukkit.engine.math.Box;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.engine.math.Vec3d;
import dev.relaxedac.bukkit.engine.physics.CollisionWorld;
import dev.relaxedac.bukkit.engine.player.PlayerBody;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.player.PlayerSimulator;
import dev.relaxedac.bukkit.engine.player.TickInput;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import dev.relaxedac.bukkit.perm.Behaviour;
import java.util.Set;

/**
 * Drives the player simulation once per client tick: picks the candidate interpretation of the tick
 * that best explains what the client reported, then decides whether the movement was legitimate.
 * Candidates are only multiplied along dimensions that are genuinely uncertain this tick (in-flight
 * knockback or ability changes, item-use state, attack slowdown, unconfirmed blocks), so a normal tick
 * costs exactly one simulation.
 * <p>
 * Confined to the player's Netty event loop.
 */
public final class MovementProcessor {
    /** Offsets below this are treated as exact (floating point noise). */
    static final double EXACT = 1.0E-5;
    /** Offsets below this are accepted without counting towards the buffer. */
    static final double TOLERANCE = 1.0E-4;
    /**
     * Translated modern clients (1.21.2+ behind ViaVersion): the physics code is the same generation as
     * 26.2 but not proven identical for every version, so only clear advantages count.
     */
    static final double TOLERANT_OFFSET = 0.1;
    /**
     * Entity.push moves the pushed entity by at most 0.05 on x and on z (0.0708 in all). A mob pushes the player
     * once a tick; another player twice (its own pushEntities and the local player's both call push).
     */
    static final double PUSH_PER_ENTITY = 0.15;

    private final RacPlayer p;
    private final PlayerSimulator sim;
    public PlayerBody body = new PlayerBody();
    public boolean initialized;
    public double lastX, lastY, lastZ;
    public float yaw, pitch;
    public int ticksWithoutPos;
    public int graceTicks = 20;

    // input state (from ServerboundPlayerInputPacket, persistent: only sent on change)
    public boolean kForward, kBackward, kLeft, kRight, kJump, kShift, kSprint;
    public boolean pJump, pShift;
    public boolean sprinting;
    public boolean flyingClient;

    // item use
    public boolean usingItem;
    public int useUncertainTicks;
    /** Server tick count when the last use was asked for (-1: answered), and the client tick of that moment. */
    private long useAskedAt = -1;
    private int useAskedTick;

    /** The client asked to use an item: until the server had ticks to answer, only the movement can tell. */
    public void useAsked() {
        useAskedAt = p.plugin().serverTicks();
        useAskedTick = p.clientTicks();
    }

    /** A slow server answers later than any fixed number of client ticks (at most two seconds are waited for). */
    private boolean useAnswerOpen() {
        if (useAskedAt < 0) return false;
        int waited = p.clientTicks() - useAskedTick;
        if (p.plugin().serverTicks() - useAskedAt < 2 && waited < 40) return true;
        useAskedAt = -1;
        // the answer is on its way: a round trip more
        if (waited > 3) useUncertainTicks = Math.max(useUncertainTicks, 3 + (int) (p.latency().rttMillis() / 50));
        return false;
    }
    public float useSpeed = 0.2F;
    /** Client tick of the last use-item packet: the earliest the use the server confirms next can have started. */
    public int useStartTick = Integer.MIN_VALUE / 2;
    /**
     * While the client tick is below this, a use the server confirmed cannot have ended without a packet we see:
     * the client's own flag follows the server's (LocalPlayer.onSyncedDataUpdated), and it only drops it on a
     * release, a slot change, a change of the item in that hand, or the server's flag going back.
     */
    public int usePinnedUntil = Integer.MIN_VALUE;

    /**
     * Packets on their way that end the item use on the client (the "finished using" entity event, the using
     * flag going off): the client stops when it reads them, which is before it answers the transaction after.
     */
    public int useEndPending;

    /** The item in use is in the off hand: a change of hotbar slot does not end the use. */
    public boolean useOffhand;
    /**
     * A tick only fits with the main-hand use over, and nothing we saw ended it. A hotbar key does that: the
     * client picks the slot in Minecraft.handleKeybinds, its player tick sees another item in the hand and
     * drops the use (LivingEntity.updatingUsingItem), and the server hears of the slot only at the start of
     * the next client tick (MultiPlayerGameMode.tick). That tick is owed the slot change: without it the
     * verdict kept here is given after all.
     */
    private boolean slotKeyOwed;
    private double owedOffset;
    private String owedType, owedLabel;
    private int owedPinnedUntil;
    private PlayerBody owedBody;

    /** Id of the item in use, when we know what the client holds there ({@code null}: not sure). */
    public String useItemId;
    /** The using flag as the server last sent it: what the server itself holds. */
    public boolean serverUsing;
    /** A click in a menu may have moved the item in use: the client then stops while the server may not. */
    public boolean inferExempt;
    /**
     * "Not using" was concluded from the movement alone while the server has the use on. The client drops a
     * use by itself only for reasons the server shares within a tick or two (another item in the hand, a
     * release): if its flag is still on a few server ticks later, the client never stopped, and what it
     * walked meanwhile was walked without the slowdown.
     */
    private boolean inferredEnd;
    private long inferredAt;
    private int inferredStart;
    private double inferredFirst;

    private PlayerBody inferredFrom;
    /** Client tick of the last item drop. */
    public int dropTick = Integer.MIN_VALUE / 2;

    /** The use ended for a reason we saw: nothing left to confirm. */
    public void endKnown() {
        inferredEnd = false;
        inferredFrom = null;
        inferExempt = false;
    }

    /** An end concluded from the movement is excused. */
    public void endKnown0() {
        inferredEnd = false;
        inferredFrom = null;
    }

    /** Using an item beyond doubt: nothing it does this tick can be explained by the use having ended. */
    public boolean certainlyUsing() { return usingItem && useUncertainTicks == 0 && useEndPending == 0; }

    public boolean usePinned() {
        return usingItem && p.clientTicks() < usePinnedUntil;
    }

    /** The use ended, or may have: its state is open again. */
    public void unpinUse() {
        usePinnedUntil = Integer.MIN_VALUE;
    }

    // setback / teleports
    private final ArrayDeque<Object[]> teleports = new ArrayDeque<>(); // {id, PositionMoveRotation, Set<Relative>}
    public boolean expectEcho;
    public boolean pendingSetback;
    public long setbackAt;
    private double setbackX, setbackY, setbackZ;
    private final ArrayDeque<Long> setbackTimes = new ArrayDeque<>();

    // stats
    public double lastOffset;
    public String lastCandidate = "";
    public long simNanos;
    public long simCount;
    private int bruteForceCooldown;

    public MovementProcessor(RacPlayer p) {
        this.p = p;
        this.sim = new PlayerSimulator(p.plugin().blockTable());
    }

    // ------------------------------------------------------------------------------------------
    // teleports
    // ------------------------------------------------------------------------------------------

    /** The first teleport id seen on this connection: accepts for earlier ids answer teleports from before it was watched. */
    private int firstTeleportId = Integer.MIN_VALUE;
    private boolean teleportSeen;

    /** The newest teleport dropped from the full queue (its accept, and older ones, are not ours to judge). */
    private int droppedTeleportId;
    private boolean teleportDropped;

    /**
     * Whether an accept for this id could answer a teleport we did not keep: one sent before we were watching, or
     * one pushed out of the queue by newer teleports (a plugin teleporting every tick while the client lags).
     */
    public boolean teleportFromBeforeWatch(int id) {
        return !teleportSeen || id - firstTeleportId < 0 || (teleportDropped && id - droppedTeleportId <= 0);
    }

    public void onOutboundTeleport(int id, PositionMoveRotation change, Set<Relative> relatives) {
        if (!teleportSeen) {
            teleportSeen = true;
            firstTeleportId = id;
        }
        teleports.addLast(new Object[]{id, change, relatives});
        if (teleports.size() > 64) {
            droppedTeleportId = (int) teleports.pollFirst()[0];
            teleportDropped = true;
        }
        if (!relatives.contains(Relative.X) && !relatives.contains(Relative.Y) && !relatives.contains(Relative.Z)) {
            double[] to = recentTeleports[recentTeleportAt++ & 3];
            to[0] = change.position().x;
            to[1] = change.position().y;
            to[2] = change.position().z;
            to[3] = System.currentTimeMillis();
        }
    }

    private final double[][] recentTeleports = new double[4][4];
    private int recentTeleportAt;

    /**
     * The position is where the server sent the player in the last seconds. A translated client (Geyser
     * accepts teleports on a Bedrock player's behalf) may keep reporting the old place for a while after
     * the accept and then appear there: that is the teleport arriving, not movement.
     */
    public boolean arrivedAtTeleport(double x, double y, double z) {
        long now = System.currentTimeMillis();
        for (double[] to : recentTeleports) {
            if (now - to[3] > 10_000) continue;
            double dx = x - to[0], dy = y - to[1], dz = z - to[2];
            if (dx * dx + dz * dz <= 4.0 && Math.abs(dy) <= 3.0) return true;
        }
        return false;
    }

    /**
     * The move ended at a recent server teleport's target, give or take the first tick of motion after it (Geyser
     * accepts a teleport only after a latency round trip, so the client's first move there can come before the accept).
     * Ending up where the server put you gains nothing, so this is no way around a check.
     */
    public boolean landedOnTeleport(double x, double y, double z) {
        long now = System.currentTimeMillis();
        for (double[] to : recentTeleports) {
            if (now - to[3] > 10_000) continue;
            if (Math.abs(x - to[0]) < 0.3 && Math.abs(z - to[2]) < 0.3 && Math.abs(y - to[1]) < 0.5) return true;
        }
        return false;
    }

    /** The client accepted a teleport: it applied it before the next tick. Returns false if unknown. */
    public boolean onAcceptTeleport(int id) {
        // An accept for a teleport we never saw (sent before this connection was watched) must leave the
        // ones we did see in the queue: their accepts are still to come.
        boolean known = false;
        for (Object[] t : teleports) {
            if ((int) t[0] == id) {
                known = true;
                break;
            }
        }
        if (!known) return false;
        while (!teleports.isEmpty()) {
            Object[] t = teleports.pollFirst();
            if ((int) t[0] != id) continue;
            PositionMoveRotation change = (PositionMoveRotation) t[1];
            @SuppressWarnings("unchecked") Set<Relative> rel = (Set<Relative>) t[2];
            PositionMoveRotation current = new PositionMoveRotation(new Vec3(body.x, body.y, body.z),
                    new Vec3(body.delta.x(), body.delta.y(), body.delta.z()), body.yRot, body.xRot);
            PositionMoveRotation abs = PositionMoveRotation.calculateAbsolute(current, change, rel);
            body.setPos(abs.position().x, abs.position().y, abs.position().z);
            body.delta = new Vec3d(abs.deltaMovement().x, abs.deltaMovement().y, abs.deltaMovement().z);
            body.yRot = abs.yRot();
            body.xRot = abs.xRot();
            alternates.clear();
            yaw = abs.yRot();
            pitch = abs.xRot();
            if (!initialized) {
                initialized = true;
                body.onGround = false;
                body.fallDistance = 0;
            }
            lastX = body.x;
            lastY = body.y;
            lastZ = body.z;
            lastTeleportTick = p.clientTicks();
            expectEcho = true;
            // Our own setback puts the client on a state we chose ourselves (position and velocity both known):
            // nothing there needs solving. Excusing its next ticks let a fly cheat climb: the excused tick took
            // any rise as the start, and the next setback went back to a place predicted from that higher spot.
            boolean ownSetback = pendingSetback && Math.abs(abs.position().x - setbackX) < 1.0E-4
                    && Math.abs(abs.position().y - setbackY) < 1.0E-4 && Math.abs(abs.position().z - setbackZ) < 1.0E-4;
            pendingSetback = false;
            ticksWithoutPos = 0;
            if (!ownSetback) graceTicks = Math.max(graceTicks, 2);
            return true;
        }
        return false;
    }

    public boolean hasPendingTeleport() { return !teleports.isEmpty(); }

    private int lastTeleportTick = -1000;

    public int ticksSinceTeleport() { return p.clientTicks() - lastTeleportTick; }

    /**
     * The server turned the player's view (/rotate, a plugin's setRotation). A vanilla client answers each such
     * packet with one extra rotation-only move packet (never on ground) in between its ticks.
     */
    public int rotationEchoes;
    public int rotationEchoExpiry = Integer.MAX_VALUE;

    public void onServerRotation() {
        if (rotationEchoes < 20) rotationEchoes++;
        rotationEchoExpiry = Integer.MAX_VALUE;
    }

    /** The client has the rotation packet: its answer is in this tick or the next few, or it never comes. */
    public void onServerRotationConfirmed() {
        rotationEchoExpiry = p.clientTicks() + 5;
    }

    public boolean consumeRotationEcho(boolean rotationOnly, boolean onGround, boolean horizontalCollision, float yRot, float xRot) {
        if (rotationEchoes <= 0) return false;
        if (p.clientTicks() > rotationEchoExpiry) {
            rotationEchoes = 0;
            return false;
        }
        if (!rotationOnly || onGround || horizontalCollision) return false;
        rotationEchoes--;
        yaw = yRot;
        pitch = xRot;
        body.yRot = yRot;
        body.xRot = xRot;
        return true;
    }

    /** Consumes the PosRot the client sends right after accepting a teleport. */
    public boolean consumeEcho() {
        if (!expectEcho) return false;
        expectEcho = false;
        return true;
    }

    // ------------------------------------------------------------------------------------------
    // per tick
    // ------------------------------------------------------------------------------------------

    /** Result of processing one client tick. */
    public static final class Result {
        public boolean dropMove;
        public int groundOverride = -1; // -1 keep, 0 false, 1 true
    }

    /**
     * {@code uncertain}: the tick touched something we cannot place exactly. {@code hard}: of a kind that
     * can move the player by itself (pushed out of a block, an unloaded chunk); otherwise it is only
     * something that may or may not be in the way (a shulker box lid, a block change still in flight).
     */
    private record Candidate(PlayerBody body, String label, double offset, boolean uncertain, boolean hard, int mask, PlayerEnv env,
                             TickInput input, PlayerBody start) {
    }

    /**
     * Other states the client may be in. When a server change (effect, ability, attribute) arrives
     * between our pings, its first tick often moves the player identically either way and only the
     * velocity carried into the next tick differs (slow falling, levitation and flying all act after
     * the move). Both explanations are kept until a later tick tells them apart.
     */
    private final List<PlayerBody> alternates = new ArrayList<>(2);
    private static final int MAX_ALTERNATES = 2;

    public Result tick(TickData d, Result out) {
        out.dropMove = false;
        out.groundOverride = -1;
        if (d.hasPos && !(Double.isFinite(d.x) && Double.isFinite(d.y) && Double.isFinite(d.z))) {
            d.hasPos = false; // never reached: BadPackets rejects these first; a NaN must not reach the simulation
            d.x = lastX; d.y = lastY; d.z = lastZ;
        }
        if (!(Double.isFinite(body.delta.x()) && Double.isFinite(body.delta.y()) && Double.isFinite(body.delta.z()))) {
            body.delta = Vec3d.ZERO;
        }
        if (d.hasRot) {
            yaw = d.yaw;
            pitch = d.pitch;
        }
        if (d.hasPos) ticksWithoutPos = 0;
        else ticksWithoutPos++;

        if (pendingSetback) {
            // Until the client accepts our setback, nothing it sends moves it on the server.
            out.dropMove = d.hasMove;
            if (System.currentTimeMillis() - setbackAt > 3000) pendingSetback = false; // lost: allow a new one
            return out;
        }

        if (d.hasPos) p.lieDown(d.x, d.y, d.z);
        boolean skip = !initialized || !p.clientLoaded() || p.vehicleId() >= 0 || !p.vehicleSettled() || p.dead() || p.sleeping()
                || p.compensated().env().spectator || p.exempt() || !p.predicts();
        if (skip) {
            slotKeyOwed = false;
            if (d.hasPos && initialized && !p.dead()) p.movedWhileLoading();
            if (d.hasPos && ++skippedMoves % 100 == 40 && p.traced()) {
                p.plugin().getLogger().info("[trace-skip] " + p.name + " not judged: initialized=" + initialized + " loaded=" + p.clientLoaded()
                        + " vehicle=" + p.vehicleId() + "/" + p.vehicleSettled() + " dead=" + p.dead() + " sleeping=" + p.sleeping()
                        + " spectator=" + p.compensated().env().spectator + " exempt=" + p.exempt() + " predicts=" + p.predicts());
            }
            p.compensated().dropAnswered(); // nothing else consumes them while ticks are not simulated
            endKnown0();
            resync(d);
            return out;
        }
        skippedMoves = 0;
        if (slotKeyOwed) {
            slotKeyOwed = false;
            PlayerBody slow = owedBody;
            owedBody = null;
            if (!d.slotChanged) {
                // no slot change came: the use was still on, and the tick before moved without its slowdown
                if (!d.releasedItem && !usingItem) {
                    usingItem = true;
                    usePinnedUntil = owedPinnedUntil;
                }
                boolean setback = p.checks().simulation.handle(owedOffset, owedType, owedLabel, true);
                if (setback && allowSetback()) {
                    setback(slow); // where that tick ends with the slowdown
                    out.dropMove = d.hasMove;
                    return out;
                }
            }
        }
        if (inferredEnd) {
            if (!serverUsing || usingItem || inferExempt) {
                endKnown0();
            } else if (p.plugin().serverTicks() - inferredAt >= 4 && useEndPending == 0) {
                PlayerBody from = inferredFrom;
                endKnown0();
                usingItem = true;
                useUncertainTicks = 0;
                double gained = Math.min(1.0, inferredFirst * Math.max(1, p.clientTicks() - inferredStart));
                boolean setback = p.checks().simulation.handle(gained, "NoSlow", "use kept by the server", true);
                if (setback && allowSetback()) {
                    setback(from != null ? from : body); // back to where the use was last known to be on
                    out.dropMove = d.hasMove;
                    return out;
                }
            }
        }

        long t0 = System.nanoTime();
        Compensated comp = p.compensated();
        String trace = p.plugin().traceMovementPrefix;
        boolean tracing = trace != null && p.name.startsWith(trace);
        String pendingBefore = tracing ? comp.describePending() : null;
        int altsBefore = alternates.size();
        comp.applyCertain(body, alternates);
        PlayerBody before = body.clone();
        List<Compensated.Change> uncertain = comp.uncertain();
        PlayerEnv env = comp.env();
        // a quick look for an active geyser under the player, so the simulator only searches its column then
        env.geyserNear = geyserNear(body);
        PlayerEnv envMaybe = comp.maybeEnv(uncertain);
        if (envMaybe != null) envMaybe.geyserNear = env.geyserNear;
        if (p.bootsUnsure()) {
            if (envMaybe == null) envMaybe = env.clone();
            envMaybe.leatherBoots = !env.leatherBoots;
        }
        if (p.glideUnsure() && d.startFallFlying) {
            // the client says it starts to glide: with the elytra it may or may not be wearing right now
            if (envMaybe == null) envMaybe = env.clone();
            envMaybe.canGlide = !env.canGlide;
        }
        boolean bodyMaybe = Compensated.hasBody(uncertain);
        boolean serverUncertain = envMaybe != null || bodyMaybe;

        TickInput base = baseInput(d);
        boolean useUncertain = useAnswerOpen() | useUncertainTicks > 0 | useEndPending > 0;
        boolean attackUncertain = d.attacks > 0;
        boolean worldUncertain = p.world().hasPending();
        boolean riptideUncertain = d.riptideRelease;

        // dimension bits: 1 server state, 2 item use toggled, 4 attack slowdown, 8 optimistic world,
        // 16 riptide launch did not happen (not in water/rain, or released too early)
        int dims = (serverUncertain ? 1 : 0) | (useUncertain ? 2 : 0) | (attackUncertain ? 4 : 0) | (worldUncertain ? 8 : 0)
                | (riptideUncertain ? 16 : 0);
        Candidate best = null;
        List<Candidate> perStart = alternates.isEmpty() ? null : new ArrayList<>(alternates.size() + 1);
        for (int s = 0; s <= alternates.size(); s++) {
            PlayerBody start = s == 0 ? body : alternates.get(s - 1);
            Candidate startBest = null;
            for (int mask : masksByPopularity(dims)) {
                Candidate c = evaluate(start, d, base, mask, env, envMaybe, uncertain);
                if (startBest == null || fitsBetter(c, startBest, d)) startBest = c;
                if (startBest.offset < EXACT && groundFits(startBest, d)) break;
            }
            if (perStart != null) perStart.add(startBest);
            if (best == null || fitsBetter(startBest, best, d)) best = startBest;
        }
        // Flying ends in two ways: by a double press of jump, before the move of that tick, or by touching the ground
        // at the end of it. In the second case the move itself was still flown.
        if (best.offset > EXACT && d.flyingToggle == 0 && !base.flying) {
            TickInput flown = base.clone();
            flown.flying = true;
            for (int s = 0; s <= alternates.size(); s++) {
                PlayerBody start = s == 0 ? body : alternates.get(s - 1);
                if (!start.flying) continue;
                for (int mask : masksByPopularity(dims)) {
                    Candidate c = evaluate(start, d, flown, mask, env, envMaybe, uncertain);
                    if (!c.body.flying && c.body.onGround && c.offset < best.offset) best = c;
                }
            }
        }

        // An entity overlapped us at the end of the last tick: LivingEntity.pushEntities (after travel) added
        // up to 0.05 per axis per entity to the velocity this tick starts with, from a position we only
        // know approximately (the client interpolates mobs). Solve for the push the movement implies.
        // NoPush: with a mob certainly inside the player's box the client must have been pushed. A tick that
        // needs no push at all is a sample against it; many in a row is a client that ignores pushes.
        if (p.traced() && pushersLastTick > 0 && certainPushersLastTick == 0) {
            p.plugin().getLogger().info("[trace-push] " + p.name + " t=" + p.clientTicks() + " near=" + pushersLastTick
                    + " certain=0 offset=" + best.offset);
        }
        if (certainPushersLastTick > 0 && d.hasPos && !best.label.startsWith("bruteforce") && p.vehicleId() < 0) {
            if (best.offset <= EXACT) noPushSamples(false);
            else {
                Candidate pc = pushed(best, d, base, env, envMaybe, uncertain, Math.min(pushersLastTick, 4) * 0.05);
                if (pc.offset <= EXACT) noPushSamples(true);
            }
        }
        if (pushersLastTick > 0 && best.offset > EXACT && d.hasPos && !best.label.startsWith("bruteforce")) {
            Candidate pc = pushed(best, d, base, env, envMaybe, uncertain, Math.min(pushersLastTick, 4) * 0.05);
            if (pc.offset < best.offset) best = pc;
        }

        // The last tick was explained by a piston, with a velocity that was only one of the possible ones (a slime block
        // may have launched the player or not): when it does not go on that way, the movement tells the real one.
        boolean velocityGuessed = false;
        if (pistonGuess && best.offset > EXACT && best.offset <= PISTON_PUSH && d.hasPos && graceTicks == 0) {
            Candidate sc = solved(best, d, base, env, envMaybe, uncertain);
            if (sc.offset < best.offset) {
                best = sc;
                velocityGuessed = true;
            }
        }

        // A piston moved the player after its last tick (PistonMovingBlockEntity.moveCollidedEntities runs with
        // the block entities, after the player; it uses Entity.move, which leaves the velocity alone, and a
        // slime block on the piston sets the velocity to 1 along the push). This tick then starts from a place
        // we do not know with a velocity we do: solve for the place along the piston's axis, so the velocity
        // carried on is the real one. That Entity.move also leaves the player off the ground unless it was
        // pushed down onto something (no downward collision), so this tick may be an airborne one.
        int pistonAxes = best.offset > EXACT && d.hasPos && !best.label.startsWith("bruteforce")
                ? p.pistonAxes(body.box((float) env.scale).inflate(1.0)) : 0;
        if (pistonAxes != 0) {
            Candidate pc = null;
            for (int air = 0; air < 2 && (pc == null || pc.offset > EXACT); air++) {
                if (air == 1 && !best.start.onGround) break;
                Candidate c = displaced(best, d, base, env, envMaybe, uncertain, pistonAxes, air == 1, -1, 0);
                if (pc == null || c.offset < pc.offset) pc = c;
            }
            for (int axis = 0; axis < 3 && pc.offset > TOLERANCE; axis++) {
                if ((pistonAxes & 1 << axis) == 0) continue;
                for (int k = 0; k < 4 && pc.offset > TOLERANCE; k++) {
                    if (k >= 2 && !best.start.onGround) break;
                    Candidate launched = displaced(best, d, base, env, envMaybe, uncertain, pistonAxes, k >= 2, axis, (k & 1) == 0 ? 1 : -1);
                    if (launched.offset < pc.offset) pc = launched;
                }
            }
            if (pc.offset < best.offset) best = pc;
        }

        pistonGuess = best.label.contains("+piston");

        // Right after a stretch we did not simulate (spectator, vehicle, exemption, respawn...) the velocity
        // the client carries is unknown: the estimate from positions is only approximate (spectator fly speed
        // is changed client-side with the scroll wheel). These ticks are not judged; solve the velocity from
        // the movement so the first judged tick starts from the client's real state.
        // A chunk sent again around the player (the underground shown or hidden) that the client may already
        // have read: until it answers, the ground under it may be either copy. Not judged, like a teleport.
        if (p.replica().swapPendingNear(lastX - 2, lastZ - 2, lastX + 2, lastZ + 2)) graceTicks = Math.max(graceTicks, 1);
        if (graceTicks > 0) best = solved(best, d, base, env, envMaybe, uncertain);

        // Nothing explains the movement with the reported keys: brute-force the inputs (rare for legit
        // players; bounded for cheaters so it cannot be used to burn CPU).
        keylessJump = false;
        if (best.offset > 1.0E-3 && bruteForceCooldown-- <= 0) {
            Candidate bf = bruteForce(d, base, best, env, envMaybe, uncertain);
            // The game itself never leaves the ground without the jump key (its auto-jump presses it): a program did.
            // The jump is not accepted, the tick is judged as the one without it.
            keylessJump = bf != null && bf.offset < EXACT && bf.input.jump && !base.jump && !bf.uncertain && !best.uncertain
                    && graceTicks == 0 && dims == 0 && d.hasPos && bf.start.onGround && d.y - lastY > 0.3
                    && comp.uncertain().isEmpty() && pushersLastTick == 0 && p.clientTicks() - lastPistonTick > 10;
            if (bf != null && bf.offset < best.offset && !keylessJump) {
                // only meaningful on fully certain ticks (no pending blocks, server changes or collisions)
                if (bf.offset < TOLERANCE && !bf.uncertain && !best.uncertain && graceTicks == 0 && dims == 0
                        && d.hasPos) { // without a position: see Blink
                    p.checks().badPackets.inputMismatch(base.describe(), bf.input.describe());
                }
                best = bf;
            }
            if (best.offset > 1.0E-3) bruteForceCooldown = 5;
        }
        collectAlternates(best, perStart, d, base, env, envMaybe, uncertain, bodyMaybe);
        simNanos += System.nanoTime() - t0;
        simCount++;

        if ((best.mask & 1) != 0) Compensated.consumeBody(uncertain);
        // the other use state was observed; a use the server confirmed stays (walking at full speed with it is NoSlow)
        if (graceTicks > 0 && useUncertain) {
            // A tick that is not judged fits either way (its velocity is solved from the movement): it says
            // nothing about the use. The question stays open for the first tick that is judged.
            useUncertainTicks = Math.max(useUncertainTicks, 1);
        } else {
            if ((best.mask & 2) != 0 && !usePinned()) {
                if (usingItem && serverUsing && !inferExempt && !inferredEnd && graceTicks == 0 && d.hasPos) {
                    inferredEnd = true;
                    inferredAt = p.plugin().serverTicks();
                    inferredStart = p.clientTicks();
                    inferredFrom = body.clone();
                    inferredFirst = evaluate(body, d, base, best.mask & ~2, env, envMaybe, uncertain).offset;
                }
                usingItem = !usingItem;
                unpinUse();
            }
            if (useUncertainTicks > 0) useUncertainTicks--;
        }

        lastOffset = best.offset;
        lastCandidate = best.label;
        Box predictedBox = best.body.box((float) env.scale);
        pushersLastTick = p.entities().pushCandidatesNear(predictedBox.inflate(0.2), p.entityId(), p.vehicleId());
        certainPushersLastTick = p.entities().certainPushersIn(predictedBox.deflate(0.05), p.entityId(), p.vehicleId());
        double tolerance = p.strictMovement() ? TOLERANCE : TOLERANT_OFFSET;
        // A piston and the blocks it moves carry and block the player in ways we only bound: it cannot move
        // anything further than a block a tick on each axis.
        boolean pistonUncertain = best.offset <= PISTON_PUSH * 2.0 && p.pistonNear(predictedBox);
        // Whether the player stood on something, and when it jumped, can be unknown for a moment after the piston is
        // done as well: up to three ticks are let go for every piston, no more than a jump each.
        if (p.pistonNear(predictedBox.inflate(1.0))) {
            if (p.clientTicks() - lastPistonTick > 10) pistonSlack = 3;
            lastPistonTick = p.clientTicks();
        }
        if (!pistonUncertain && best.offset > tolerance && best.offset <= 0.6 && d.hasPos && pistonSlack > 0
                && p.clientTicks() - lastPistonTick <= 10) {
            pistonSlack--;
            pistonUncertain = true;
            if (p.traced()) p.plugin().getLogger().info("[trace-piston] " + p.name + " t=" + p.clientTicks() + " let go " + best.offset + " " + best.label);
        }
        boolean hardUncertain = best.hard || graceTicks > 0 || p.effectExpiring() || p.fireworkUncertain()
                || pistonUncertain || velocityGuessed;
        // Something that may or may not be in the way: an entity the client is still interpolating, a player
        // or mob overlapping us (vanilla entity pushing), a shulker box lid, a block change still in flight.
        // That explains being stopped or held up, not moving further than the prediction: anything beyond
        // comes out of a small budget, so none of these can be used as cover for flying or speeding.
        boolean blockerUncertain = (best.uncertain && !best.hard) || p.entities().uncertainColliderNear(predictedBox.inflate(1.0))
                || p.nearWorldBorder(predictedBox, 1.0);
        boolean entityUncertain = blockerUncertain || pushersLastTick > 0;
        // A boat or a shulker may stop the player dead. A player or mob only pushes: 0.05 a tick on each axis
        // for every one that overlaps (Entity.push), in a direction we cannot know. An offset beyond that is
        // not theirs (standing still through a knockback next to the attacker is not being pushed).
        if (entityUncertain && !blockerUncertain && best.offset > tolerance + PUSH_PER_ENTITY * Math.min(pushersLastTick, 8)) {
            entityUncertain = false;
        }
        boolean bounded = false;
        entityAllowance.tick();
        if (entityUncertain && !hardUncertain && best.offset > tolerance && d.hasPos) {
            double gain = EntityAllowance.gain(d.x - lastX, d.y - lastY, d.z - lastZ,
                    best.body.x - lastX, best.body.y - lastY, best.body.z - lastZ);
            if (entityAllowance.take(gain)) bounded = true;
            else entityUncertain = false; // more than something in the way explains: judged like any tick
        }
        boolean uncertainTick = hardUncertain || entityUncertain;
        if (graceTicks > 0) graceTicks--;

        double offset = best.offset;
        if (tracing) {
            p.plugin().getLogger().info(String.format(Locale.ROOT,
                    "[trace] %s t=%d off=%.6f use=%b/%b/%d/%d in=%s cand=%s start=%s alts=%d->%d unc=%s dims=%d d=(%.5f,%.5f,%.5f) v=(%.5f,%.5f,%.5f) pend=[%s]",
                    p.name, p.clientTicks(), best.offset, usingItem, serverUsing, useUncertainTicks, useEndPending, best.input.describe() + (best.input.attackSlowdown ? " atk" : "") + (best.body.onGround ? " g" : ""), best.label, best.start == body ? "main" : "alt", altsBefore, alternates.size(),
                    uncertainTick ? "true:" + (best.hard ? "h" : "") + (graceTicks > 0 ? "g" : "") + (p.effectExpiring() ? "e" : "")
                            + (p.fireworkUncertain() ? "f" : "") + (best.uncertain ? "c" : "") + (blockerUncertain ? "b" : "")
                            + (pushersLastTick > 0 ? "p" + pushersLastTick : "") : "false", dims, d.x - lastX, d.y - lastY, d.z - lastZ, best.body.delta.x(), best.body.delta.y(),
                    best.body.delta.z(), pendingBefore));
        }
        // Allowed to fly (permission): whatever the player does off the ground is theirs to do. Walking on
        // the ground is still judged, so a speed hack is caught unless speed is allowed too.
        boolean flyAllowed = p.allows(Behaviour.FLY) && !(d.onGround && best.body.onGround);
        String type = offset <= tolerance || uncertainTick || flyAllowed ? null : classify(best.body, d, best.mask);
        if (type != null && silentUse(d, base, env, envMaybe, uncertain, dims)) type = "DelayPackets";
        if (type != null && p.checks().simulation.allowed(type)) type = null; // allowed by permission
        if (type != null && usingItem && !useUncertain && !useOffhand && d.hasPos) {
            // the use may have ended on a hotbar key the server hears of next tick (see slotKeyOwed)
            Candidate free = null;
            for (int mask : masksByPopularity(dims | 2)) {
                if ((mask & 2) == 0) continue;
                Candidate c = evaluate(body, d, base, mask, env, envMaybe, uncertain);
                if (free == null || c.offset < free.offset) free = c;
                if (free.offset < EXACT) break;
            }
            if (free != null && free.offset <= tolerance && !free.hard) {
                slotKeyOwed = true;
                owedOffset = offset;
                owedType = type;
                owedLabel = best.label;
                owedPinnedUntil = usePinnedUntil;
                owedBody = best.body;
                usingItem = false;
                unpinUse();
                if ((free.mask & 1) != 0 && (best.mask & 1) == 0) Compensated.consumeBody(uncertain);
                best = free;
                offset = free.offset;
                type = null;
                lastOffset = offset;
                lastCandidate = best.label + "+slotkey";
                alternates.clear();
                pushersLastTick = p.entities().pushCandidatesNear(best.body.box((float) env.scale).inflate(0.2), p.entityId(), p.vehicleId());
            }
        }
        // the predicted ground state only says something while the prediction follows the client
        if (offset > tolerance) explainedTicks = 0;
        else if (explainedTicks < 100) explainedTicks++;
        if (type == null) {
            // allowed movement that vanilla does not explain: carry on from the velocity it implies
            if (offset > tolerance) {
                // A fall that did not happen next to a moving piston: its head (or a block it moves) still
                // carries the player on the client while it travels. That is standing on it.
                boolean held = pistonUncertain && !best.body.onGround && (d.hasMove ? d.onGround : before.onGround)
                        && best.body.y < (d.hasPos ? d.y : lastY) - 1.0E-7 && (!d.hasPos || d.y <= lastY + 1.0E-7);
                if (d.hasPos) {
                    // A fall that ended early on something that may be there (a slab the client just placed, a
                    // boat still gliding into place): that is landing on it, as the client says it did.
                    boolean landed = bounded && blockerUncertain && d.onGround && !best.body.onGround
                            && best.body.y < d.y - 1.0E-7 && d.y <= lastY + 1.0E-7;
                    if (!uncertainTick || bounded) best = solved(best, d, base, env, envMaybe, uncertain);
                    if (landed && !best.body.onGround) {
                        best.body.onGround = true;
                        best.body.fallDistance = 0;
                    }
                } else {
                    // no position sent: the client did not move, whatever the prediction did
                    best.body.setPos(lastX, lastY, lastZ);
                    best.body.delta = Vec3d.ZERO;
                }
                if (held) {
                    best.body.onGround = true;
                    best.body.fallDistance = 0;
                    best.body.delta = best.body.delta.with(1, -env.gravity * 0.98);
                }
                unjumped(best, d);
            }
            accept(best.body, d);
        } else {
            boolean setback = p.checks().simulation.handle(offset, type, best.label, d.hasPos);
            keepJumpDelay(before, best.body, d);
            if (setback && allowSetback()) {
                setback(best.body);
                out.dropMove = d.hasMove;
                return out;
            }
            // Flagged, and the client goes on from where it is. A small error is followed (the next tick starts from
            // the velocity the movement implies): judged from our own, the same error would be flagged again on every
            // tick until friction has worn it off. A cheat that keeps adding speed is off again on the next tick.
            if (d.hasPos && offset < FOLLOW_OFFSET) best = solved(best, d, base, env, envMaybe, uncertain);
            if (!d.hasPos) {
                // it did not move: without this the predicted place drifts further away from it every tick
                best.body.setPos(lastX, lastY, lastZ);
                best.body.delta = Vec3d.ZERO;
            }
            accept(best.body, d);
        }

        // After movement vanilla does not explain (a speed or fly cheat, or one allowed by permission or with the movement
        // checks off) the predicted ground and collision are guesses: a status packet "missing" then only echoes that
        // movement. A client that holds back its status packets moves like vanilla, so it is still found.
        if (!d.hasMove && !uncertainTick && explainedTicks >= 10 && !p.checks().groundSpoof.claimedAirRecently()) {
            p.checks().badPackets.missingStatus(best.body.onGround, best.body.horizontalCollision);
        }
        if (before.onGround) groundTicks++;
        else groundTicks = 0;
        if (before.onGround && best.input.jump && !best.body.onGround && best.body.delta.y() > 0 && !uncertainTick) {
            int walkOff = reportJump(before, best);
            if (!pJump && kJump && p.strictMovement()) {
                tapFrom = before.clone();
                tapTick = p.clientTicks();
                tapWalkOff = best.input.shift ? 3 : walkOff;
            }
        } else if (tapFrom != null) {
            PlayerBody from = tapFrom;
            tapFrom = null;
            if (p.clientTicks() - tapTick == 1 && edgeTaps.jump(tapWalkOff, !kJump)) {
                boolean back = p.checks().simulation.flag("Parkour", 1.0, "presses jump for a single tick right at the edge, again and again");
                if (back && d.hasPos && allowSetback()) {
                    pJump = kJump;
                    pShift = kShift;
                    from.delta = Vec3d.ZERO;
                    from.onGround = false; // a teleport leaves the client as it was: in the air for one more tick
                    from.noJumpDelay = 0;
                    setback(from); // where it jumped off
                    out.dropMove = d.hasMove;
                    return out;
                }
            }
        }

        // Ground spoof: the server trusts onGround for fall damage; rewrite it to the simulated value.
        if (d.hasMove && d.onGround != best.body.onGround && !uncertainTick) {
            if (p.checks().groundSpoof.handle(d.onGround, best.body.onGround, best.body.fallDistance)) {
                out.groundOverride = best.body.onGround ? 1 : 0;
            }
        }
        pJump = kJump;
        pShift = kShift;
        return out;
    }

    /**
     * Keeps, for the next tick, every other end state that explains this tick as well as the best one but
     * carries a different velocity: the same keys from another kept state, or the other side of an
     * uncertain server change.
     */
    private void collectAlternates(Candidate best, List<Candidate> perStart, TickData d, TickInput base, PlayerEnv env,
                                   PlayerEnv envMaybe, List<Compensated.Change> uncertain, boolean bodyMaybe) {
        alternates.clear();
        if (best.label.startsWith("bruteforce")) return;
        if (perStart != null) {
            for (Candidate c : perStart) {
                if (c == best || (c.mask & ~1) != (best.mask & ~1)) continue;
                addAlternate(best, c);
            }
        }
        // the other side of an uncertain environment change (body changes move the player at once)
        // Flying that was switched off shows one tick later only: until then both have moved the same. Not when the
        // change was seen in the movement already, the other side would go on flying.
        if (bodyMaybe ? (best.mask & 1) == 0 && Compensated.repeatable(uncertain) : envMaybe != null) {
            addAlternate(best, evaluate(best.start, d, base, best.mask ^ 1, env, envMaybe, uncertain));
        }
        // the other side of block changes still on their way to the client: water poured around a player who was
        // just teleported in does not move them on the first tick either way, only the velocity carried on differs
        // (sinking at 0.005, not falling at 0.08). Both are kept until the next tick shows which one it was.
        if (best.offset < EXACT && p.world().hasPending()) {
            addAlternate(best, evaluate(best.start, d, base, best.mask ^ 8, env, envMaybe, uncertain));
        }
    }

    /**
     * Two explanations can move the player the same way and still end differently: in a berry bush or a cobweb the
     * velocity is gone after every tick, so a hit's knockback that has or has not arrived only shows in whether the
     * player came down on the ground. What the client says about that decides between explanations that both fit.
     */
    private static boolean fitsBetter(Candidate c, Candidate than, TickData d) {
        if (c.offset < EXACT && than.offset < EXACT) return groundFits(c, d) && !groundFits(than, d);
        return c.offset < than.offset;
    }

    private static boolean groundFits(Candidate c, TickData d) { return !d.hasMove || c.body.onGround == d.onGround; }

    private void addAlternate(Candidate best, Candidate c) {
        if (alternates.size() >= MAX_ALTERNATES) return;
        boolean tie = best.offset < EXACT ? c.offset < EXACT : c.offset - best.offset < 1.0E-7;
        if (!tie) return;
        Vec3d a = best.body.delta, b = c.body.delta;
        if (Math.abs(a.x() - b.x()) + Math.abs(a.y() - b.y()) + Math.abs(a.z() - b.z()) < 1.0E-9
                && best.body.onGround == c.body.onGround && best.body.fallFlying == c.body.fallFlying && best.body.flying == c.body.flying) return;
        for (PlayerBody k : alternates) {
            Vec3d e = k.delta;
            if (Math.abs(e.x() - b.x()) + Math.abs(e.y() - b.y()) + Math.abs(e.z() - b.z()) < 1.0E-9 && k.onGround == c.body.onGround) return;
        }
        alternates.add(c.body);
    }

    private boolean pistonGuess, keylessJump;
    private int lastPistonTick = -1000, pistonSlack;
    private int pushersLastTick;
    private int certainPushersLastTick;
    private int pushSamples, unpushedSamples;

    private void noPushSamples(boolean pushed) {
        if (p.traced()) {
            p.plugin().getLogger().info("[trace-push] " + p.name + " t=" + p.clientTicks() + " certain=" + certainPushersLastTick
                    + " near=" + pushersLastTick + " pushed=" + pushed + " (" + unpushedSamples + "/" + pushSamples + " unpushed)");
        }
        pushSamples++;
        if (!pushed) unpushedSamples++;
        if (pushSamples < 20) return;
        if (unpushedSamples >= 18) p.checks().simulation.noPush(unpushedSamples, pushSamples);
        pushSamples = unpushedSamples = 0;
    }
    private final EntityAllowance entityAllowance = new EntityAllowance();

    /**
     * The same keys with the starting velocity the movement implies. Used on ticks that are accepted without
     * being judged (grace, movement the player is allowed by permission): the next tick then starts from the
     * client's real velocity instead of a prediction it did not follow.
     */
    /**
     * The candidate jumped but the client did not rise: an excused tick (just after a teleport, say) that the
     * prediction explained with a jump that never happened. Vanilla starts the jump cooldown only on a real jump,
     * so the client may still jump on its next tick on the ground.
     */
    private void unjumped(Candidate best, TickData d) {
        if (!d.hasPos || best.body.noJumpDelay != 10 || !best.input.jump) return;
        if (d.y - lastY > 1.0E-7) return;
        best.body.noJumpDelay = 0;
    }

    /**
     * A tick we could not explain: the client's jump cooldown runs on all the same, through a setback too. Without
     * this a player who holds the jump key is expected to jump the moment it lands after being set back.
     */
    private void keepJumpDelay(PlayerBody before, PlayerBody body, TickData d) {
        if (!kJump) return;
        boolean jumped = d.hasPos && d.y - lastY > 0.2 && before.noJumpDelay <= 1;
        body.noJumpDelay = jumped ? 10 : Math.max(body.noJumpDelay, before.noJumpDelay - 1);
    }

    private Candidate solved(Candidate best, TickData d, TickInput base, PlayerEnv env, PlayerEnv envMaybe,
                             List<Compensated.Change> uncertain) {
        if (best.offset <= EXACT || !d.hasPos || best.label.startsWith("bruteforce")) return best;
        Candidate sc = shifted(best, d, base, env, envMaybe, uncertain, 4.0, 4.0, "+solved");
        if (sc.offset >= best.offset) return best;
        Candidate again = shifted(sc, d, base, env, envMaybe, uncertain, 4.0, 4.0, "");
        return again.offset < sc.offset ? again : sc;
    }

    private Candidate pushed(Candidate ref, TickData d, TickInput base, PlayerEnv env, PlayerEnv envMaybe,
                             List<Compensated.Change> uncertain, double limit) {
        return shifted(ref, d, base, env, envMaybe, uncertain, limit, 0.0, "+push");
    }

    /** How far a piston (and the blocks it pushes) can carry an entity between two of its ticks. */
    private static final double PISTON_PUSH = 1.1;

    /**
     * Re-runs {@code ref} from a starting place moved by the part of the movement it did not explain, keeping
     * its velocity; with {@code axis >= 0} that component of the velocity is the slime block's launch.
     */
    private Candidate displaced(Candidate ref, TickData d, TickInput base, PlayerEnv env, PlayerEnv envMaybe,
                                List<Compensated.Change> uncertain, int axes, boolean air, int axis, int sign) {
        PlayerBody start = ref.start.clone();
        if (axis >= 0) start.delta = start.delta.with(axis, sign);
        if (air) {
            start.onGround = false;
            start.onGroundNoBlocks = false;
            start.supportingBlock = null;
        }
        Candidate c = null;
        double sx = 0, sy = 0, sz = 0;
        double ex = ref.body.x, ey = ref.body.y, ez = ref.body.z;
        if (axis >= 0 || air) {
            c = evaluate(start, d, base, ref.mask, env, envMaybe, uncertain);
            ex = c.body.x; ey = c.body.y; ez = c.body.z;
            if (c.offset <= EXACT) {
                return new Candidate(c.body, c.label + "+piston", c.offset, c.uncertain, c.hard, c.mask, c.env, c.input, start);
            }
        }
        for (int round = 0; round < 2; round++) {
            if ((axes & 1) != 0) sx = McMath.clamp(sx + d.x - ex, -PISTON_PUSH, PISTON_PUSH);
            if ((axes & 2) != 0) sy = McMath.clamp(sy + d.y - ey, -PISTON_PUSH, PISTON_PUSH);
            if ((axes & 4) != 0) sz = McMath.clamp(sz + d.z - ez, -PISTON_PUSH, PISTON_PUSH);
            PlayerBody moved = start.clone();
            moved.setPos(start.x + sx, start.y + sy, start.z + sz);
            Candidate next = evaluate(moved, d, base, ref.mask, env, envMaybe, uncertain);
            if (c != null && next.offset >= c.offset && round > 0) break;
            c = new Candidate(next.body, next.label + "+piston", next.offset, next.uncertain, next.hard, next.mask, next.env, next.input, moved);
            if (c.offset <= EXACT) break;
            ex = c.body.x; ey = c.body.y; ez = c.body.z;
        }
        return c;
    }

    /**
     * Re-runs {@code ref} with its starting velocity shifted by the part of the movement it did not
     * explain (clamped per axis). Without collisions the position is linear in the starting velocity, so
     * one shift reproduces the movement exactly and the velocity carried into the next tick is the vanilla
     * continuation of it.
     */
    private Candidate shifted(Candidate ref, TickData d, TickInput base, PlayerEnv env, PlayerEnv envMaybe,
                              List<Compensated.Change> uncertain, double limitH, double limitV, String suffix) {
        double px = McMath.clamp(d.x - ref.body.x, -limitH, limitH);
        double py = McMath.clamp(d.y - ref.body.y, -limitV, limitV);
        double pz = McMath.clamp(d.z - ref.body.z, -limitH, limitH);
        PlayerBody start = ref.start.clone();
        start.delta = start.delta.add(px, py, pz);
        Candidate c = evaluate(start, d, base, ref.mask, env, envMaybe, uncertain);
        return new Candidate(c.body, c.label + suffix, c.offset, c.uncertain, c.hard, c.mask, c.env, c.input, start);
    }

    private Candidate evaluate(PlayerBody start, TickData d, TickInput base, int mask, PlayerEnv env, PlayerEnv envMaybe,
                               List<Compensated.Change> uncertain) {
        PlayerBody b = start.clone();
        PlayerEnv e = env;
        if ((mask & 1) != 0) {
            if (envMaybe != null) e = envMaybe;
            Compensated.applyBody(uncertain, b);
        }
        TickInput in = base;
        if ((mask & 22) != 0) {
            in = base.clone();
            if ((mask & 2) != 0) in.usingItem = !in.usingItem;
            if ((mask & 4) != 0) in.attackSlowdown = true;
            if ((mask & 16) != 0) in.riptide = false;
        }
        if ((mask & 1) != 0 && in.flying != b.flying && Compensated.changesFlying(uncertain)) {
            // the client's own flying is what the server just made it, not a key it pressed
            if (in == base) in = base.clone();
            in.flying = b.flying;
        }
        CollisionWorld w = (mask & 8) != 0 ? p.optimisticCollisionWorld() : p.collisionWorld();
        w.touchedUncertain = false;
        w.touchedUnloaded = false;
        p.world().unstableTouched = false;
        sim.tick(b, in, e, w);
        double off = offset(b, d);
        // the push out of a block (moveTowardsClosestSpace) is simulated exactly: it is not a reason to leave the
        // tick unjudged (that let a client step into a wall and then claim any position from inside it), only
        // the small budget of an uncertain blocker
        boolean hard = w.touchedUnloaded;
        boolean unc = hard || sim.pushedOut || w.touchedUncertain || p.world().unstableTouched;
        return new Candidate(b, label(mask), off, unc, hard, mask, e, in, start);
    }

    private boolean geyserNear(PlayerBody b) {
        var t = p.plugin().blockTable();
        var w = p.world();
        int x0 = McMath.floor(b.x) - 1, x1 = McMath.floor(b.x) + 1;
        int z0 = McMath.floor(b.z) - 1, z1 = McMath.floor(b.z) + 1;
        int yTop = McMath.floor(b.y) + 2, yLow = McMath.floor(b.y) - 31;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = yTop; y >= yLow; y--) {
                    if (t.has2(w.state(x, y, z), dev.relaxedac.bukkit.engine.block.BlockTable.G_GEYSER)) return true;
                }
            }
        }
        return false;
    }

    private int groundTicks;
    /** Ticks in a row whose movement the prediction explained (up to 100). */
    private int explainedTicks;
    private final dev.relaxedac.bukkit.check.movement.EdgeTaps edgeTaps = new dev.relaxedac.bukkit.check.movement.EdgeTaps();
    private PlayerBody tapFrom;
    private int tapTick, tapWalkOff;

    /** Auto-parkour evidence: how many ticks later the player would have walked off the edge without jumping. */
    private int reportJump(PlayerBody before, Candidate best) {
        int walkOff = 3;
        PlayerBody b = before.clone();
        TickInput in = best.input.clone();
        in.jump = false;
        for (int i = 0; i < 3; i++) {
            CollisionWorld w = p.collisionWorld();
            sim.tick(b, in, best.env, w);
            in.wasJumping = false;
            if (!b.onGround) {
                walkOff = i;
                break;
            }
        }
        double speed = Math.hypot(best.body.delta.x(), best.body.delta.z());
        p.cortex().onJump(walkOff, groundTicks, Double.NaN, speed, best.input.shift);
        return walkOff;
    }

    private Candidate bruteForce(TickData d, TickInput base, Candidate ref, PlayerEnv env, PlayerEnv envMaybe,
                                 List<Compensated.Change> uncertain) {
        Candidate best = null;
        PlayerEnv e = (ref.mask & 1) != 0 && envMaybe != null ? envMaybe : env;
        for (int fwd = -1; fwd <= 1; fwd++) {
            for (int str = -1; str <= 1; str++) {
                for (int jump = 0; jump <= 1; jump++) {
                    for (int sprint = 0; sprint <= 1; sprint++) {
                        for (int shift = 0; shift <= 1; shift++) {
                            TickInput in = base.clone();
                            in.forward = fwd > 0;
                            in.backward = fwd < 0;
                            in.left = str > 0;
                            in.right = str < 0;
                            in.jump = jump == 1;
                            in.sprinting = sprint == 1;
                            in.shift = shift == 1;
                            in.usingItem = (ref.mask & 2) != 0 ? !base.usingItem : base.usingItem;
                            in.attackSlowdown = (ref.mask & 4) != 0;
                            PlayerBody b = ref.start.clone();
                            if ((ref.mask & 1) != 0) Compensated.applyBody(uncertain, b);
                            CollisionWorld w = (ref.mask & 8) != 0 ? p.optimisticCollisionWorld() : p.collisionWorld();
                            w.touchedUncertain = false;
                            w.touchedUnloaded = false;
                            p.world().unstableTouched = false;
                            sim.tick(b, in, e, w);
                            double off = offset(b, d);
                            if (best == null || off < best.offset) {
                                boolean hard = w.touchedUnloaded;
                                best = new Candidate(b, "bruteforce:" + in.describe(), off,
                                        hard || sim.pushedOut || w.touchedUncertain || p.world().unstableTouched, hard, ref.mask, e, in, ref.start);
                                if (off < EXACT) return best;
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    private static final int[][] MASK_ORDER = new int[32][];

    static {
        for (int dims = 0; dims < 32; dims++) {
            int[] subsets = new int[1 << Integer.bitCount(dims)];
            int n = 0;
            // order by number of toggled dimensions (fewest first)
            for (int bits = 0; bits <= 5; bits++) {
                for (int m = 0; m < 32; m++) {
                    if ((m & ~dims) == 0 && Integer.bitCount(m) == bits) subsets[n++] = m;
                }
            }
            MASK_ORDER[dims] = subsets;
        }
    }

    private static int[] masksByPopularity(int dims) { return MASK_ORDER[dims]; }

    private static String label(int mask) {
        if (mask == 0) return "reported";
        StringBuilder sb = new StringBuilder();
        if ((mask & 1) != 0) sb.append("+server");
        if ((mask & 2) != 0) sb.append("+use");
        if ((mask & 4) != 0) sb.append("+hitslow");
        if ((mask & 8) != 0) sb.append("+blocks");
        if ((mask & 16) != 0) sb.append("-riptide");
        return sb.toString();
    }

    private double offset(PlayerBody b, TickData d) {
        if (d.hasPos) {
            double dx = b.x - d.x, dy = b.y - d.y, dz = b.z - d.z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        // No position sent: the client is within 2e-4 of the last position it sent (unless the 20-tick
        // reminder elapsed, which BadPackets checks separately).
        double dx = b.x - lastX, dy = b.y - lastY, dz = b.z - lastZ;
        return Math.max(0.0, Math.sqrt(dx * dx + dy * dy + dz * dz) - 2.0E-4);
    }

    private TickInput baseInput(TickData d) {
        TickInput in = new TickInput();
        in.forward = kForward;
        in.backward = kBackward;
        in.left = kLeft;
        in.right = kRight;
        in.jump = kJump;
        in.shift = kShift;
        in.sprintKey = kSprint;
        in.wasJumping = pJump;
        in.wasShift = pShift;
        in.sprinting = sprinting;
        in.usingItem = usingItem;
        in.itemUseSpeedMultiplier = useSpeed;
        in.yRot = yaw;
        in.xRot = pitch;
        in.startFallFlying = d.startFallFlying;
        in.flying = flyingClient && (p.compensated().env().mayfly || p.allows(Behaviour.FLY));
        in.riptide = d.riptideRelease;
        return in;
    }

    /** Client tick of the last item use the client told us about. */
    public int lastUseTick = Integer.MIN_VALUE / 2;
    /** A use that ended on the server may go on for a moment on the client: no verdict this long after one. */
    private static final int SILENT_USE_TICKS = 100;

    /**
     * The client moves exactly as slow as somebody eating or blocking, with such an item in the hotbar, and never told
     * us of a use. Vanilla sends the use in the tick it starts, before that tick's movement, and the connection
     * keeps that order however slow it is: the use was held back while the movement went on.
     */
    private boolean silentUse(TickData d, TickInput base, PlayerEnv env, PlayerEnv envMaybe, List<Compensated.Change> uncertain, int dims) {
        if (usingItem || serverUsing) lastUseTick = p.clientTicks();
        if (useEndPending != 0 || useUncertainTicks > 0 || !d.hasPos || !p.strictMovement()) return false;
        if (p.clientTicks() - lastUseTick < SILENT_USE_TICKS) return false;
        if (!(kForward ^ kBackward) && !(kLeft ^ kRight)) return false; // only walking shows the slowdown
        // the whole hotbar and the off hand: the hotbar key before the use may be held back with it
        java.util.Set<Float> speeds = new java.util.HashSet<>();
        for (int slot = 0; slot <= 9; slot++) {
            var item = p.snapshot().slot(slot);
            if (item.empty() || !item.usable() || item.useSpeed() >= 1.0F || !speeds.add(item.useSpeed())) continue;
            TickInput in = base.clone();
            in.usingItem = true;
            in.itemUseSpeedMultiplier = item.useSpeed();
            for (int mask : masksByPopularity(dims & ~2)) {
                if ((mask & 2) != 0) continue;
                if (evaluate(body, d, in, mask, env, envMaybe, uncertain).offset < EXACT) return true;
            }
        }
        return false;
    }

    private static final double FOLLOW_OFFSET = 0.03;
    /** Position packets in a row that were not judged. */
    private int skippedMoves;

    /** On top of a fluid (it is under the feet, not around the body) and not sinking into it. */
    /** The block at the feet is one the player climbs (Player.onClimbable without the trapdoor case). */
    private boolean climbableAt(double x, double y, double z) {
        return p.plugin().blockTable().has(p.world().confirmed(McMath.floor(x), McMath.floor(y), McMath.floor(z)),
                dev.relaxedac.bukkit.engine.block.BlockTable.F_CLIMBABLE);
    }

    private boolean onFluid(TickData d) {
        if (d.y < lastY - 1.0E-7) return false;
        var t = p.plugin().blockTable();
        var w = p.world();
        int below = McMath.floor(d.y - 0.15), body = McMath.floor(d.y + 0.6);
        boolean fluid = false;
        for (int i = 0; i < 4; i++) {
            int x = McMath.floor(d.x + ((i & 1) == 0 ? -0.3 : 0.3)), z = McMath.floor(d.z + ((i & 2) == 0 ? -0.3 : 0.3));
            if (t.isFluid(w.confirmed(x, body, z))) return false;
            int s = w.confirmed(x, below, z);
            if (t.isFluid(s)) fluid = true;
            else if (dev.relaxedac.bukkit.nms.VanillaData.fullOutline(s)) return false; // the shore: something to stand on
        }
        return fluid;
    }

    private int jumpCheatTick = -1000; // not MIN_VALUE: the difference to it overflows
    private String jumpCheatType = "NoJumpDelay";

    private String jumpCheat(String type) {
        jumpCheatTick = p.clientTicks();
        jumpCheatType = type;
        return type;
    }

    /** A few ticks after a cheated jump the client is still off our path because of it (coming down, the next one). */
    private boolean recentJumpCheat() { return p.clientTicks() - jumpCheatTick <= 3; }

    private String classify(PlayerBody predicted, TickData d, int mask) {
        if (!d.hasPos) {
            if (p.checks().badPackets.blinkedRecently()) return "Blink";
            // knocked back a moment ago and never moved: the knockback was thrown away (anti-knockback)
            return p.recentlyKnockedBack() ? "Velocity" : "NoMove";
        }
        double ax = predicted.x - lastX, ay = predicted.y - lastY, az = predicted.z - lastZ;
        double bx = d.x - lastX, by = d.y - lastY, bz = d.z - lastZ;
        if (Math.sqrt(bx * bx + by * by + bz * bz) - Math.sqrt(ax * ax + ay * ay + az * az) > 3.0) {
            return p.checks().badPackets.blinkedRecently() ? "Blink" : "Teleport";
        }
        if (keylessJump) return predicted.onGround ? "AutoJump" : "Parkour"; // without the jump it walks off the edge
        if (onFluid(d)) return "Jesus";
        double dy = d.y - predicted.y;
        double dh = Math.hypot(d.x - predicted.x, d.z - predicted.z);
        if (usingItem && dh > Math.abs(dy)) return "NoSlow";
        // (the knockback itself may still be unconfirmed: that is the tick a client throws it away)
        if (p.recentlyKnockedBack() && dh + Math.abs(dy) > 0.01
                && Math.hypot(d.x - lastX, d.z - lastZ) < Math.hypot(predicted.x - lastX, predicted.z - lastZ)) return "Velocity";
        if (dy > 0.0 && dy >= dh) {
            // a jump's take-off (jump key held, a rise of about the jump velocity) the prediction could not make:
            // in mid-air (AirJump) or on the ground before vanilla's 10-tick jump cooldown ran out (NoJumpDelay)
            double rise = d.y - lastY;
            // on the ground with the cooldown still running: any take-off (under a ceiling only ~0.2) is NoJumpDelay
            if (kJump && body.onGround && body.noJumpDelay > 1) return jumpCheat("NoJumpDelay");
            if (kJump && !body.onGround && rise > 0.3 && rise < 0.7) return jumpCheat("AirJump");
            if (recentJumpCheat()) return jumpCheatType;
            // a take-off with the jump key that vanilla makes too, only lower
            if (kJump && body.onGround && !predicted.onGround) return "HighJump";
            // on a ladder, vine or scaffolding: climbing it faster than vanilla
            if (climbableAt(lastX, lastY, lastZ) || climbableAt(d.x, d.y, d.z)) return "FastClimb";
            // pressed against a wall, rising less than a step and not on top of anything afterwards: climbing it
            // (a step lands on the block it stepped up)
            if (predicted.horizontalCollision && !d.onGround && rise > 0.0 && rise < 0.6) return "Spider";
            return predicted.onGround || body.onGround ? "Step" : "Fly";
        }
        if (dy < 0.0 && -dy >= dh) return recentJumpCheat() ? jumpCheatType : "FastFall"; // the fall back from it
        double moved = Math.hypot(d.x - lastX, d.z - lastZ);
        double expected = Math.hypot(predicted.x - lastX, predicted.z - lastZ);
        if (moved > expected) return "Speed";
        return "Motion";
    }

    private void accept(PlayerBody predicted, TickData d) {
        body = predicted;
        if (d.hasPos) {
            body.setPos(d.x, d.y, d.z);
            for (PlayerBody alt : alternates) alt.setPos(d.x, d.y, d.z);
            lastX = d.x;
            lastY = d.y;
            lastZ = d.z;
        }
    }

    /** Keeps the body in sync with the client without judging it (exempt / not ready). */
    private void resync(TickData d) {
        alternates.clear();
        pushersLastTick = 0;
        if (d.hasPos) {
            double dx = d.x - lastX, dy = d.y - lastY, dz = d.z - lastZ;
            if (initialized) {
                // estimate velocity so a later strict tick starts from a sensible state
                // clamped: the jump is whatever the client says it was (a teleport it made up, a skipped tick)
                body.delta = new Vec3d(McMath.clamp(dx * 0.91, -10.0, 10.0), McMath.clamp((dy - 0.08) * 0.98, -10.0, 10.0),
                        McMath.clamp(dz * 0.91, -10.0, 10.0));
            }
            body.setPos(d.x, d.y, d.z);
            body.onGround = d.onGround;
            lastX = d.x;
            lastY = d.y;
            lastZ = d.z;
        }
        body.yRot = yaw;
        body.xRot = pitch;
        body.sprinting = sprinting;
        graceTicks = Math.max(graceTicks, 3);
        pJump = kJump;
        pShift = kShift;
    }

    /**
     * A setback is never skipped: a cap that let the movement through after N setbacks was a bypass (a fly cheat
     * that kept flying used the cap up within seconds and then flew freely). Past the cap see {@link #setback}.
     */
    private boolean allowSetback() {
        return true;
    }

    private long loopWarned;

    private void setback(PlayerBody legit) {
        alternates.clear();
        pushersLastTick = 0;
        long now = System.currentTimeMillis();
        while (!setbackTimes.isEmpty() && now - setbackTimes.peekFirst() > 60_000) setbackTimes.pollFirst();
        setbackTimes.addLast(now);
        if (setbackTimes.size() > p.plugin().config().maxSetbacksPerMinute) {
            // Held back non-stop: a cheat that keeps trying, or (the case the cap is for) a prediction that keeps
            // going wrong. It stays held back either way, but from a clean state without the velocity it carried:
            // a wrong prediction starts over from standing still, a cheat still gets nowhere.
            legit = legit.clone();
            legit.delta = Vec3d.ZERO;
            legit.fallDistance = 0;
            if (now - loopWarned > 60_000) {
                loopWarned = now;
                p.plugin().getLogger().warning(p.name + " was set back " + setbackTimes.size()
                        + " times in a minute: still cheating, or a false flag (see /rac history " + p.name + ")");
            }
        }
        body = legit;
        pendingSetback = true;
        setbackAt = System.currentTimeMillis();
        setbackX = legit.x;
        setbackY = legit.y;
        setbackZ = legit.z;
        p.setback(legit.x, legit.y, legit.z, yaw, pitch);
    }

    /** Technical line for /rac info from the console. */
    public String describe() {
        return String.format(Locale.ROOT, "offset=%.6f cand=%s ground=%s pose=%s v=%s avg=%.1fus",
                lastOffset, lastCandidate, body.onGround, body.pose, body.delta,
                simCount == 0 ? 0.0 : simNanos / 1000.0 / simCount);
    }

    /** Setback to an explicit safe position (envelope checks for clients without 1:1 prediction). */
    public void requestSetbackTo(double x, double y, double z) {
        if (!initialized || pendingSetback || !allowSetback()) return;
        PlayerBody b = body.clone();
        b.setPos(x, y, z);
        b.delta = Vec3d.ZERO;
        setback(b);
    }

    /** A check asked for a setback (timer, envelope): send the player back to the last legit state. */
    public void requestSetback() {
        if (initialized && !pendingSetback && allowSetback()) setback(body);
    }

    public Box box() {
        return body.box((float) p.compensated().env().scale);
    }

    public double eyeHeightStanding() {
        return 1.62 * p.compensated().env().scale;
    }

    public static double wrap(double deg) {
        return McMath.wrapDegrees((float) deg);
    }
}
