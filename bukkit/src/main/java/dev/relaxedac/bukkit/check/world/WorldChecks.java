package dev.relaxedac.bukkit.check.world;

import dev.relaxedac.bukkit.check.CheckManager;
import dev.relaxedac.bukkit.check.SimpleCheck;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;
import dev.relaxedac.bukkit.engine.player.PlayerBody;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.player.Pose;
import dev.relaxedac.bukkit.engine.math.McMath;
import dev.relaxedac.bukkit.nms.VanillaData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Block interaction: FastBreak (exact port of the client's destroy-progress loop), Nuker, and the
 * crosshair raycast every dig / place / pick must match (Freecam, ESP-mining, GhostHand, reach,
 * AirPlace, Scaffold with impossible faces).
 * <p>
 * The client picks its crosshair target once per tick ({@code Minecraft#tick: pick(1.0F)}) from its
 * position at the end of the previous tick and the rotation it sends this tick, before
 * {@code handleKeybinds}. So every block action of a tick has exactly one legitimate target.
 */
public final class WorldChecks {
    private final RacPlayer p;
    public final SimpleCheck fastBreak, nuker, interact, place;

    // Digging state: a model of MultiPlayerGameMode. Its destroyBlockPos outlives the dig: with the button
    // held, being back on that block (it grew back, a plugin restored it, the crosshair crossed air or an
    // entity) continues in continueDestroyBlock and ends in a STOP without a new START.
    private static final class Dig {
        int x, y, z;
        float progress;
        int sinceTick;
        /** The block was not certainly there (or certainly this block) for us when the dig started. */
        boolean uncertain;
        /** ABORT this tick: stopDestroyBlock resets the progress, a switch to another target does not. */
        boolean abortPending;
        /** Ticks counted while the hand may have held an item we had not seen yet, and the progress they were given. */
        int unknownTicks;
        float unknownUsed;

        boolean at(int bx, int by, int bz) { return x == bx && y == by && z == bz; }
    }

    /**
     * MultiPlayerGameMode.destroyDelay: finishing a block (the STOP) sets it to 5, and continueDestroyBlock
     * only counts it down, one a tick, before it adds any progress again. A click can send the next START at
     * once, but no block gains progress on the five client ticks after a STOP. (A block that breaks at once
     * is broken in startDestroyBlock, which does not look at the delay.)
     */
    private int noProgressUntil = Integer.MIN_VALUE;
    private static final int DESTROY_DELAY = 5;

    /** Every block that can be the client's destroyBlockPos right now; [0] is the newest. */
    private final List<Dig> digs = new ArrayList<>(4);
    /** isDestroying is certainly true (for digs[0]). */
    private boolean digging;
    /** We saw at least one dig start (false right after a plugin reload). */
    private boolean knowsDigs;

    // per tick
    private double eyeX, eyeY, eyeZ;
    private Pose eyePose = Pose.STANDING;
    private boolean eyeKnown;
    private final List<Target> targets = new ArrayList<>(4);
    private int distinctDigs;
    private long firstDigKey = Long.MIN_VALUE;
    /** Bedrock: ticks of breaking that were missing in the last blocks together. */
    private double missingTicks;
    private final DigBudget digBudget = new DigBudget();
    private final it.unimi.dsi.fastutil.longs.LongArrayList digKeysThisTick = new it.unimi.dsi.fastutil.longs.LongArrayList(4);
    private int placements;
    /**
     * Holding the use button repeats every four ticks ({@code Minecraft.rightClickDelay}); anything faster is
     * one physical click per use. Exactly one use on every single tick, for this many ticks in a row, is a
     * button held with the delay removed: real fast clicking leaves empty ticks and doubles.
     */
    private static final int FAST_USE_TICKS = 30;
    /**
     * A use key bound to the keyboard clicks at the OS key-repeat rate, which can sit at exactly 20 a second for
     * as long as the key is held. That run always follows the press and the OS repeat delay (during which the
     * held key repeats every 4 ticks); a run that starts with the press itself has no such delay, and only that
     * one is judged. {@code freshPress}: ticks left in which a run still counts as started by the press.
     */
    private int freshPress;
    private int usesThisTick, useOnThisTick, useStreak, ticksSinceUse = 100;
    private boolean useStreakCold;

    /** {@code unstable}: the client may have had a different block there when it clicked (decided before this click). */
    private record Target(String what, int x, int y, int z, Direction face, Vec3 location, boolean place, boolean unstable) {
    }

    /** Blocks the last crosshair ray passed whose state differs between "confirmed" and "everything in flight applied". */
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet rayDivergent = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    /** Cells a click of the current tick changed, with whether they were already unknown before it. */
    private final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap ownThisTick = new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
    /** Cells where a click of this tick put a predicted block, with what the client saw there before it. */
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap placedThisTick = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    { placedThisTick.defaultReturnValue(Integer.MIN_VALUE); }
    private boolean rayUnstable;
    /** The pose of the eye is the simulated one (false after a tick that was not simulated or a teleport). */
    private boolean poseExact;
    private float prevYaw;
    /** A plain item use that may have changed a block somewhere along the client's view; -1 = none. */
    private int plainUseSeq = -1;

    public WorldChecks(RacPlayer p, CheckManager m) {
        this.p = p;
        fastBreak = m.add(new SimpleCheck(p, "fastbreak", "world"));
        nuker = m.add(new SimpleCheck(p, "nuker", "world"));
        interact = m.add(new SimpleCheck(p, "interact", "world"));
        place = m.add(new SimpleCheck(p, "place", "world"));
    }

    private int tickIndex() { return p.clientTicks() + 1; }

    public boolean digging() { return digging; }

    /** Largest distance between our crosshair hit and the client's when both use the same eye, look and outline. */
    // Real clicks (spawn eggs placed while walking, 2026-12-12) land up to 0.00025 blocks off our point even with
    // the eye and the look known: a gap that size is no evidence. Kept well above it.
    private static final double POINT_EXACT = 1.0E-3;
    /** The same when the eye is only known to the 0.0002 blocks a client does not report, or the outline may differ. */
    private static final double POINT_LOOSE = 1.0E-2;
    /** Feet height at the moment of the crosshair pick (start of the tick, or the teleport accepted in it). */
    private double feetY;
    private double simX, simY, simZ;
    private boolean posSent;

    /** Distance of a point from the line of sight starting at the given eye. */
    private double offRay(Vec3 point, double ex, double ey, double ez) {
        Vec3 look = lookVector(p.movement().yaw, p.movement().pitch);
        Vec3 d = new Vec3(point.x - ex, point.y - ey, point.z - ez);
        return d.cross(look).length();
    }

    /** A teleport was accepted in this tick: the client picked its target from the new position. */
    public void onTeleported() {
        eyeKnown = p.movement().initialized;
        eyeX = p.movement().lastX;
        eyeZ = p.movement().lastZ;
        feetY = p.movement().lastY;
        eyeY = feetY + eyePose.eye((float) p.compensated().env().scale);
        poseExact = false;
        simX = eyeX;
        simY = eyeY;
        simZ = eyeZ;
        posSent = true;
    }

    /** Start of a client tick: capture the crosshair origin and run one step of the destroy loop. */
    public void beforeTick() {
        PlayerBody b = p.movement().body;
        PlayerEnv env = p.compensated().env();
        eyeKnown = p.movement().initialized;
        eyeX = p.movement().lastX;
        eyeZ = p.movement().lastZ;
        eyePose = b.pose;
        feetY = p.movement().lastY;
        eyeY = feetY + eyePose.eye((float) env.scale);
        poseExact = p.movement().graceTicks == 0;
        // the simulated position: where the client is when it moved too little to report it
        simX = b.x;
        simY = b.y + eyePose.eye((float) env.scale);
        simZ = b.z;
        posSent = p.movement().ticksWithoutPos == 0;
        targets.clear();
        ownThisTick.clear();
        placedThisTick.clear();
        p.world().commitOwnChanges();
        distinctDigs = 0;
        firstDigKey = Long.MIN_VALUE;
        digKeysThisTick.clear();
        placements = 0;
        while (!lateDigs.isEmpty() && !p.handUnknown()) {
            LateDig l = lateDigs.poll();
            if (tooFast(l)) flagProgress(l);
        }
        for (int i = 0; i < digs.size(); i++) {
            Dig d = digs.get(i);
            if (d.abortPending) { // no START followed the ABORT: it was stopDestroyBlock
                d.abortPending = false;
                d.progress = 0.0F;
                d.unknownTicks = 0;
                d.unknownUsed = 0.0F;
            }
            if (tickIndex() <= d.sinceTick) continue;
            int state = solidState(d.x, d.y, d.z);
            if (state < 0) {
                d.uncertain = true;
            } else if (VanillaData.isAir(state)) {
                if (i == 0) digging = false; // continueDestroyBlock stops on air without sending anything
            } else {
                // The client only adds progress while the button is held on the block; assuming it always
                // does is the fastest it can be.
                if (tickIndex() <= noProgressUntil) continue; // the delay after the last finished block
                float step = destroyStep(state, d.x, d.y, d.z);
                d.progress = Math.min(4.0F, d.progress + step);
                if (p.handUnknown()) {
                    d.unknownTicks++;
                    d.unknownUsed += step;
                }
            }
        }
    }

    private Dig dig(int x, int y, int z) {
        for (Dig d : digs) if (d.at(x, y, z)) return d;
        return null;
    }

    /** MultiPlayerGameMode.startDestroyBlock outside creative. */
    private void startDig(int x, int y, int z, int state, boolean keepOlder) {
        knowsDigs = true;
        boolean unknown = state < 0 || VanillaData.isAir(state);
        // A START from a click (startAttack) is followed by continueAttack in the SAME tick, which already
        // adds one step of progress; a START from holding on a new target is not. Both look identical on
        // the wire, so assume the faster one: a legit player is never flagged.
        float first = unknown ? 0.0F : destroyStepAt(state);
        if (first < 1.0F && tickIndex() <= noProgressUntil) first = 0.0F; // continueAttack only counts the delay down
        Dig d = new Dig();
        d.x = x;
        d.y = y;
        d.z = z;
        d.sinceTick = tickIndex();
        d.progress = first;
        if (p.handUnknown()) {
            d.unknownTicks = 1;
            d.unknownUsed = first;
        }
        d.uncertain = unknown || p.world().unstableForDig(x, y, z);
        for (Dig o : digs) o.abortPending = false; // ABORT then START is a target switch: nothing is reset
        if ((!unknown && first >= 1.0F) || keepOlder) {
            // Broken at once: if the client agrees, its destroyBlockPos (and isDestroying) do not change.
            digs.removeIf(o -> o.at(x, y, z));
            digs.add(0, d);
            while (digs.size() > 4) digs.remove(digs.size() - 1);
            digging = false;
        } else {
            digs.clear();
            digs.add(d);
            digging = true;
        }
    }

    /** The client is certainly inside a dig (isDestroying), on a block that is certainly there for it. */
    private boolean certainlyDigging() {
        if (!digging || digs.isEmpty()) return false;
        Dig d = digs.get(0);
        if (d.uncertain) return false;
        int c = p.world().state(d.x, d.y, d.z);
        return c >= 0 && !VanillaData.isAir(c) && !p.world().unstable(d.x, d.y, d.z)
                && p.world().optimisticView().state(d.x, d.y, d.z) == c;
    }

    /** Destroy progress of one tick, taking the most generous of the possible server states. */
    private float destroyStep(int state, int digX, int digY, int digZ) {
        float[] best = {0.0F};
        // the tool: whatever the hand may hold right now (the server's copy runs a tick or two behind the client's)
        p.handOptions(p.heldSlot(), held -> best[0] = Math.max(best[0], destroyStep(state, digX, digY, digZ, held)));
        return best[0];
    }

    private float destroyStep(int state, int digX, int digY, int digZ, VanillaData.ItemInfo held) {
        PlayerBody b = p.movement().body;
        PlayerEnv env = p.compensated().env();
        float step = VanillaData.destroyProgress(state, held, env, b.onGround, b.eyesInWater);
        PlayerEnv maybe = p.compensated().maybeEnv(p.compensated().uncertain());
        if (maybe != null) step = Math.max(step, VanillaData.destroyProgress(state, held, maybe, b.onGround, b.eyesInWater));
        if (!p.strictMovement()) {
            // without exact prediction we cannot know onGround / eyes in water: assume the fastest case
            step = Math.max(step, VanillaData.destroyProgress(state, held, env, true, false));
        }
        int opt = p.world().optimisticView().state(digX, digY, digZ);
        if (opt >= 0 && opt != state && !VanillaData.isAir(opt)) {
            step = Math.max(step, VanillaData.destroyProgress(opt, held, env, b.onGround, b.eyesInWater));
        }
        return step;
    }

    /** A block finished too early while the hand may have held a tool we had not seen: judged once we have. */
    private record LateDig(int state, float progress, int unknownTicks, float unknownUsed, int ticksTaken, int x, int y, int z) {
    }

    private final java.util.ArrayDeque<LateDig> lateDigs = new java.util.ArrayDeque<>(2);

    /** Returns true when the dig was too fast even with the tool the hand turned out to hold. */
    private boolean tooFast(LateDig l) {
        // the unknown ticks again, each with the better of what it was given and what the tool now known gives
        float step = l.state < 0 ? 0.0F : destroyStep(l.state, l.x, l.y, l.z);
        float redone = l.progress - l.unknownUsed + Math.max(l.unknownUsed, l.unknownTicks * step);
        return redone < 1.0F - 1.0E-5F;
    }

    private boolean flagProgress(LateDig l) {
        float perTick = Math.max(1.0E-6F, l.state < 0 ? 0.0F : destroyStepAt(l.state));
        // it dug for as long as the block takes, but started at once: the pause after the block before was skipped
        boolean skippedDelay = l.ticksTaken > 5 && l.ticksTaken >= (int) Math.ceil(1.0 / perTick);
        return fastBreak.flag(skippedDelay ? "BreakDelay" : "Progress", Math.min(5.0, (1.0F - l.progress) * 5.0F + 1.0F),
                String.format(Locale.ROOT, "%s broken at %.0f%% after %d ticks (needs ~%d)",
                        VanillaData.blockName(l.state), l.progress * 100.0F, l.ticksTaken, (int) Math.ceil(1.0 / perTick)));
    }

    /** The block the client last aborted: its {@code destroyBlockPos} until it starts on one that takes time. */
    private long clientDigKey = Long.MIN_VALUE;

    /** Returns false to cancel (STOP is then rewritten to ABORT by the caller). */
    public boolean onAction(ServerboundPlayerActionPacket act, TickData tick) {
        BlockPos pos = act.getPos();
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        String trace = p.plugin().traceMovementPrefix;
        if (trace != null && p.name.startsWith(trace)) {
            Dig known = dig(x, y, z);
            p.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-dig] %s t=%d %s %d,%d,%d seq=%d digging=%s known=%d progress=%.3f state=%s",
                    p.name, tickIndex(), act.getAction(), x, y, z, act.getSequence(), digging, digs.size(),
                    known == null ? -1.0F : known.progress, VanillaData.blockName(solidState(x, y, z))));
        }
        p.checks().badPackets.sequence(act.getSequence(), act.getAction().name());
        if (act.getSequence() > 0) p.world().clientPredict(x, y, z, act.getSequence());
        switch (act.getAction()) {
            case START_DESTROY_BLOCK -> {
                tick.digPackets++;
                PlayerEnv env = p.compensated().env();
                PlayerEnv maybe = p.compensated().maybeEnv(p.compensated().uncertain());
                boolean creative = env.instabuild;
                boolean modeUncertain = maybe != null && maybe.instabuild != creative;
                int state = solidState(x, y, z);
                if (!creative && !modeUncertain) autoTool(state, tick);
                // the client's own state changed whether or not we let the packet through
                if (!creative || modeUncertain) startDig(x, y, z, state, modeUncertain);
                // creative and instant breaks remove the block on the client right away
                if (act.getSequence() > 0 && (creative || (state >= 0 && !VanillaData.isAir(state) && destroyStepAt(state) >= 1.0F))) {
                    noteOwnChange(x, y, z);
                    p.world().predictBreak(x, y, z, act.getSequence());
                    p.world().clientChangedAround(x, y, z, act.getSequence());
                }
                if (!p.checks().inventory.action("mining")) return false;
                if (impossibleWhileUsing("mining")) return false;
                long key = BlockPos.asLong(x, y, z);
                if (p.bedrock()) {
                    // Geyser starts each block a Bedrock client names; ABORT + START or a quick sweep can name two
                    // in one tick, and several client ticks can arrive together. A nuker keeps it up.
                    boolean first = !digKeysThisTick.contains(key);
                    if (first) digKeysThisTick.add(key);
                    double perTick = Math.max(1, nuker.config().num("bedrock-blocks", 3) - 1);
                    if (!creative && first && !digBudget.start(System.nanoTime(), perTick)
                            && nuker.flag("Bedrock", 1.0, "keeps breaking more than " + (int) perTick + " blocks per tick (Bedrock)")) return false;
                } else if (!p.tickEndMode()) {
                    // without tick ends one of our ticks may be several of the client's: not judged per tick
                } else if (firstDigKey == Long.MIN_VALUE) firstDigKey = key;
                else if (key != firstDigKey && !creative && !nuker.allowed("Multi")) {
                    nuker.flag("Multi", 1.0, "started breaking two different blocks in one tick");
                    return false;
                }
                targets.add(new Target("dig", x, y, z, act.getDirection(), null, false, unknownToUs(x, y, z)));
                if (creative) {
                    digging = false;
                    p.cortex().onCreativeBreak();
                    return true;
                }
                p.cortex().onDigStart(x, y, z, state);
                return true;
            }
            case STOP_DESTROY_BLOCK -> {
                tick.digPackets++;
                // the client's state first: the break is predicted, progress starts over, the target is kept
                Dig d = dig(x, y, z);
                float progress = d == null ? 0.0F : d.progress;
                int ticksTaken = d == null ? 0 : tickIndex() - d.sinceTick;
                boolean uncertain = d != null && d.uncertain;
                int unknownTicks = d == null ? 0 : d.unknownTicks;
                float unknownUsed = d == null ? 0.0F : d.unknownUsed;
                if (d != null && act.getSequence() > 0) {
                    noteOwnChange(x, y, z);
                    p.world().predictBreak(x, y, z, act.getSequence());
                    p.world().clientChangedAround(x, y, z, act.getSequence());
                }
                // Bedrock has no destroy delay between blocks
                if (!p.compensated().env().instabuild && !p.bedrock()) noProgressUntil = tickIndex() + DESTROY_DELAY;
                if (d != null) {
                    if (d == digs.get(0)) digging = false;
                    d.progress = 0.0F;
                    d.sinceTick = tickIndex();
                    d.uncertain = false;
                    d.abortPending = false;
                    d.unknownTicks = 0;
                    d.unknownUsed = 0.0F;
                }
                if (!p.checks().inventory.action("mining")) return false;
                targets.add(new Target("dig", x, y, z, act.getDirection(), null, false, unknownToUs(x, y, z)));
                if (p.compensated().env().instabuild) return true;
                if (d == null) {
                    if (!knowsDigs) return true; // we were not watching when it started (plugin reload)
                    nuker.flag("Stop", 1.0, "finished breaking a block it never started");
                    return false;
                }
                int state = solidState(x, y, z);
                if (p.bedrock()) {
                    // Geyser counts break actions, not ticks, and lets a block go at 0.65 of the progress; a
                    // Bedrock client breaks at 1.0 by its own (sometimes slightly different) tool rules. Judge the
                    // client ticks it took, with the fastest state the server knows of, and a wide margin. Ticks
                    // arrive in bunches, so one block can look short by a few: what is missing is added up over
                    // the blocks (a slow one pays some back) and only counts beyond a hiccup.
                    float min = (float) fastBreak.config().num("bedrock-min-progress", 0.6);
                    boolean known = !uncertain && !p.world().unstableForDig(x, y, z) && state >= 0 && !p.handUnknown();
                    float perTick = known ? Math.max(1.0E-6F, destroyStepAt(state)) : 1.0F;
                    double slack = fastBreak.config().num("bedrock-slack-ticks", 8);
                    if (known) missingTicks = Math.max(0, missingTicks + (min - progress) / perTick);
                    if (known && progress < min && missingTicks > slack) {
                        missingTicks = slack; // the next block that is too fast counts at once
                        boolean cancel = fastBreak.flag("Bedrock", 1.0, String.format(Locale.ROOT,
                                "broke %s at %.0f%% progress in %d ticks, needs %d (Bedrock)", VanillaData.blockName(state),
                                progress * 100.0F, ticksTaken + 1, (int) Math.ceil(1.0 / perTick)));
                        p.cortex().onDigFinish(x, y, z, state, ticksTaken, false);
                        return !cancel;
                    }
                    p.cortex().onDigFinish(x, y, z, state, ticksTaken, true);
                    return true;
                }
                if (progress < 1.0F - 1.0E-5F && !uncertain && !p.world().unstableForDig(x, y, z)) {
                    LateDig l = new LateDig(state, progress, unknownTicks, unknownUsed, ticksTaken, x, y, z);
                    if (unknownTicks > 0 && p.handUnknown()) {
                        // the tool is not known yet: judged when it is (the break itself is the server's to accept)
                        if (lateDigs.size() < 8) lateDigs.add(l);
                        p.cortex().onDigFinish(x, y, z, state, ticksTaken, true);
                        return true;
                    }
                    if (unknownTicks == 0 || tooFast(l)) {
                        boolean cancel = flagProgress(l);
                        p.cortex().onDigFinish(x, y, z, state, ticksTaken, false);
                        return !cancel;
                    }
                }
                p.cortex().onDigFinish(x, y, z, state, ticksTaken, true);
                return true;
            }
            case ABORT_DESTROY_BLOCK -> {
                Dig d = dig(x, y, z);
                long abortKey = BlockPos.asLong(x, y, z);
                // The client keeps the block it aborted as its target while what it breaks next breaks at once
                // (sweeping over flowers and grass), and aborts it again before each of those.
                if (d == null && abortKey == clientDigKey && !digging) return true;
                if (d != null) clientDigKey = abortKey;
                if (d == null) {
                    // MultiPlayerGameMode only ever aborts its destroyBlockPos. An abort for any other block
                    // makes the vanilla server (and other anticheats) forget the dig while its STOP is still
                    // accepted: the speed-mine "bypass". Drop it and keep judging the dig we know about.
                    if (!digs.isEmpty() && !p.compensated().env().instabuild && !nuker.allowed("Abort")) {
                        nuker.flag("Abort", 1.0, "aborted a block it is not breaking");
                        return false;
                    }
                    return true;
                }
                d.abortPending = true;
                if (d == digs.get(0)) digging = false;
                return true;
            }
            case DROP_ITEM, DROP_ALL_ITEMS -> {
                if (p.compensated().env().spectator) p.checks().badPackets.impossible("Spectator", "dropped an item in spectator mode");
                return p.checks().inventory.action("dropping an item");
            }
            case SWAP_ITEM_WITH_OFFHAND -> {
                if (p.compensated().env().spectator) p.checks().badPackets.impossible("Spectator", "swapped hands in spectator mode");
                return p.checks().inventory.action("swapping hands");
            }
            case STAB -> {
                if (!p.checks().inventory.action("stabbing")) return false;
                if (p.heldCertainly(i -> !i.piercing())) p.checks().badPackets.impossible("Stab", "stab attack without a spear");
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    /**
     * Block at a position as the client may have it: the confirmed state, or a pending server change
     * (placed but not yet acknowledged) if that one is solid. Mining checks always take the solid one.
     */
    private int solidState(int x, int y, int z) {
        int confirmed = p.world().state(x, y, z);
        int pending = p.world().optimisticView().state(x, y, z);
        if (confirmed >= 0 && !VanillaData.isAir(confirmed)) return confirmed;
        if (pending >= 0 && !VanillaData.isAir(pending)) return pending;
        return confirmed;
    }

    /** When the last fresh digs started in the same tick as a switch to a much faster tool (epoch ms, a ring of 4). */
    private final long[] autoToolAt = new long[4];
    private int autoToolN;

    /**
     * AutoTool: the hotbar slot changed to a tool that breaks this block much faster, and the dig started in that
     * same tick, on a block it was not already breaking. A hand presses the number key and clicks one after the
     * other: both inside one 50 ms tick is rare, three times in a minute is not a hand. (Holding the button while
     * pressing the key is different: the game then restarts the dig it is in with the new tool - that is
     * {@code digging}, never counted here.)
     */
    private void autoTool(int state, TickData tick) {
        if (!tick.slotChanged || tick.slotFrom < 0 || digging || !p.strictMovement() || state < 0 || VanillaData.isAir(state)) return;
        if (fastBreak.allowed("AutoTool")) return;
        PlayerBody b = p.movement().body;
        PlayerEnv env = p.compensated().env();
        boolean ground = b.onGround, water = b.eyesInWater;
        float before = VanillaData.destroyProgress(state, p.snapshot().slot(tick.slotFrom), env, ground, water);
        float now = VanillaData.destroyProgress(state, p.snapshot().slot(p.heldSlot()), env, ground, water);
        if (!(now > before * 1.5F) || before >= 1.0F) return; // not a clearly better tool (or instant with either)
        long t = System.currentTimeMillis();
        autoToolAt[autoToolN++ & 3] = t;
        int recent = 0;
        for (long a : autoToolAt) if (a != 0 && t - a < 60_000) recent++;
        if (recent >= 3) {
            fastBreak.flag("AutoTool", 1.0, String.format(Locale.ROOT,
                    "switched to the right tool (%s, %.1fx faster) in the same tick it started breaking %s, %d times in a minute",
                    p.snapshot().slot(p.heldSlot()).id().replace("minecraft:", ""), before > 0 ? now / before : 99.0,
                    VanillaData.blockName(state), recent));
        }
    }

    private float destroyStepAt(int state) {
        PlayerBody b = p.movement().body;
        float[] best = {0.0F};
        p.handOptions(p.heldSlot(), held -> best[0] = Math.max(best[0], VanillaData.destroyProgress(state, held, p.compensated().env(),
                b.onGround || !p.strictMovement(), b.eyesInWater && p.strictMovement())));
        return best[0];
    }

    private boolean impossibleWhileUsing(String what) {
        if (p.movement().certainlyUsing() && p.strictMovement() && !p.checks().badPackets.allowed("Using")) {
            p.checks().badPackets.impossible("Using", what + " while using an item");
            return true;
        }
        return false;
    }

    public boolean onUseItemOn(ServerboundUseItemOnPacket use, TickData tick) {
        BlockHitResult hit = use.getHitResult();
        BlockPos pos = hit.getBlockPos();
        p.checks().badPackets.sequence(use.getSequence(), "USE_ITEM_ON", use.getHand());
        if (p.bedrock()) { // also when it is refused below: the client has it for a moment
            BlockPos next = pos.relative(hit.getDirection());
            p.recentPlaces.note(next.getX(), next.getY(), next.getZ(), p.clientTicks());
        }
        if (p.clientTicks() < scaffoldUntil && hit.getDirection().getStepY() == 0 && interact.stopsBedrock("Scaffold")) {
            // still judged, so that it stays stopped for as long as the scaffold runs
            targets.add(new Target(stopWhat, pos.getX(), pos.getY(), pos.getZ(), hit.getDirection(), hit.getLocation(), true, true));
            return cancelPlace(use);
        }
        p.cortex().onUseClick();
        // timed on every attempt, also the ones refused below: what the client tried is what gives an aura away
        if (!p.bedrock()) combatPlace(pos, pos.relative(hit.getDirection()));
        if (use.getHand() == net.minecraft.world.InteractionHand.MAIN_HAND) useOnThisTick++;
        if (fastUse()) return cancelPlace(use);
        if (!p.checks().inventory.action("placing/using a block")) return cancelPlace(use);
        if (impossibleWhileUsing("placing")) return cancelPlace(use);
        // Minecraft.startUseItem does nothing while gameMode.isDestroying()
        if (p.strictMovement() && !place.allowed("WhileBreaking") && certainlyDigging()) {
            place.flag("WhileBreaking", 1.0, "placed while breaking a block");
            return cancelPlace(use);
        }
        for (Target t : targets) {
            if (t.place && !place.allowed("Multi") && (t.x != pos.getX() || t.y != pos.getY() || t.z != pos.getZ() || t.face != hit.getDirection())) {
                place.flag("Multi", 1.0, "two different placement targets in one tick");
                return cancelPlace(use);
            }
        }
        placements++;
        BlockPos placed = pos.relative(hit.getDirection());
        // decided before this click marks the block itself: only an earlier, unanswered change makes it unknown
        boolean unknown = unknownToUs(pos.getX(), pos.getY(), pos.getZ());
        // The crosshair only ever rests on a block with an outline. Air has none in any state the client can be
        // in: before the changes still on their way, after them, and without a prediction of its own there.
        if (p.strictMovement() && !unknown && !place.allowed("Air") && certainlyAir(pos.getX(), pos.getY(), pos.getZ())) {
            place.flag("Air", 1.0, "used an item on air at " + pos.getX() + "," + pos.getY() + "," + pos.getZ());
            return cancelPlace(use);
        }
        if (!p.bedrock() && p.clientTicks() < scaffoldUntil) {
            // still judged, so that it stays stopped for as long as the scaffold runs
            targets.add(new Target(stopWhat, pos.getX(), pos.getY(), pos.getZ(), hit.getDirection(), hit.getLocation(), true, unknown));
            return cancelPlace(use);
        }
        noteOwnChange(pos.getX(), pos.getY(), pos.getZ());
        noteOwnChange(placed.getX(), placed.getY(), placed.getZ());
        p.world().clientPredictPlace(pos.getX(), pos.getY(), pos.getZ(), use.getSequence());
        p.world().clientPredictPlace(placed.getX(), placed.getY(), placed.getZ(), use.getSequence());
        p.world().clientChangedAround(pos.getX(), pos.getY(), pos.getZ(), use.getSequence());
        p.world().clientChangedAround(placed.getX(), placed.getY(), placed.getZ(), use.getSequence());
        predictPlacement(use, pos, placed);
        // named for staff: an end crystal (auto crystal) or a block under the player's feet (scaffold)
        String what = "place";
        var mv = p.movement();
        if (p.heldCertainly(i -> "minecraft:end_crystal".equals(i.id()))) what = "crystal";
        else if (placed.getY() < mv.lastY - 0.5 && Math.abs(placed.getX() + 0.5 - mv.lastX) < 1.6
                && Math.abs(placed.getZ() + 0.5 - mv.lastZ) < 1.6) what = "scaffold";
        targets.add(new Target(what, pos.getX(), pos.getY(), pos.getZ(), hit.getDirection(), hit.getLocation(), true, unknown));
        p.cortex().onPlace(pos.getX(), pos.getY(), pos.getZ(), hit.getDirection().ordinal());
        return true;
    }

    // ---- anchor / bed / surround timing ----------------------------------------------------------------------
    private long anchorAt = Long.MIN_VALUE, bedAt = Long.MIN_VALUE;
    private int anchorPlacedTick, anchorCharged = -1, anchorHits, bedHits;
    private long anchorKey = Long.MIN_VALUE, bedKey = Long.MIN_VALUE, anchorHitNanos = Long.MIN_VALUE;
    private int bedTick, bedHitsSince;
    private long bedFirstNanos = Long.MIN_VALUE;
    private final long[] ringKeys = new long[8];
    private final int[] ringTicks = new int[8];
    private int ringN;

    /**
     * What auras do that hands cannot:
     * <ul>
     * <li>AnchorAura: a respawn anchor placed, charged with glowstone and set off within 2 ticks. That is three
     * clicks and two hotbar changes in 100 ms. Twice within 5 minutes.</li>
     * <li>BedAura: a bed placed and set off (Nether, End) in the very same tick, three times within 2 minutes. A
     * double click is that fast once in a while, not again and again.</li>
     * <li>Surround: four blocks put around the player's own feet within 3 ticks: four aimed clicks at four
     * different faces in 150 ms.</li>
     * </ul>
     */
    private void combatPlace(BlockPos clicked, BlockPos placed) {
        int t = p.clientTicks();
        long now = System.nanoTime();
        if (p.heldCertainly(i -> "minecraft:respawn_anchor".equals(i.id()))) {
            anchorKey = placed.asLong();
            anchorPlacedTick = t;
            anchorCharged = -1;
        } else if (clicked.asLong() == anchorKey) {
            if (p.heldCertainly(i -> "minecraft:glowstone".equals(i.id()))) anchorCharged = t;
            else if (anchorCharged >= 0) {
                int span = t - anchorPlacedTick;
                anchorKey = Long.MIN_VALUE;
                if (span <= 2) {
                    boolean again = anchorHitNanos != Long.MIN_VALUE && now - anchorHitNanos < 300_000_000_000L;
                    anchorHitNanos = now;
                    if (again) place.flag("AnchorAura", 1.0, "respawn anchor placed, charged and set off within " + span + " tick(s)");
                }
            }
        }
        if (p.heldCertainly(i -> i.id().endsWith("_bed"))) {
            bedKey = placed.asLong();
            bedTick = t;
        } else if (bedKey != Long.MIN_VALUE && t == bedTick && clicked.distManhattan(BlockPos.of(bedKey)) <= 1
                && p.bukkit.getWorld().getEnvironment() != org.bukkit.World.Environment.NORMAL) {
            bedKey = Long.MIN_VALUE;
            if (bedFirstNanos == Long.MIN_VALUE || now - bedFirstNanos > 120_000_000_000L) {
                bedFirstNanos = now;
                bedHitsSince = 0;
            }
            if (++bedHitsSince == 3) place.flag("BedAura", 1.0, "bed placed and set off in the same tick 3 times within 2 minutes");
        }
        // around the feet: horizontally next to the block the player stands in, at foot height or just below
        var mv = p.movement();
        int fx = (int) Math.floor(mv.lastX), fy = (int) Math.floor(mv.lastY + 1.0E-3), fz = (int) Math.floor(mv.lastZ);
        int dx = placed.getX() - fx, dz = placed.getZ() - fz, dy = placed.getY() - fy;
        if (Math.abs(dx) + Math.abs(dz) == 1 && (dy == 0 || dy == -1)) {
            long key = placed.asLong();
            java.util.Set<Long> spots = new java.util.HashSet<>();
            spots.add(key);
            for (int i = 0; i < ringN; i++) if (t - ringTicks[i] <= 3) spots.add(ringKeys[i]);
            int distinct = spots.size();
            if (ringN == ringKeys.length) {
                System.arraycopy(ringKeys, 1, ringKeys, 0, ringN - 1);
                System.arraycopy(ringTicks, 1, ringTicks, 0, ringN - 1);
                ringN--;
            }
            ringKeys[ringN] = key;
            ringTicks[ringN++] = t;
            if (distinct == 4) place.flag("Surround", 1.0, "4 blocks put around the own feet within 3 ticks");
        }
    }

    /**
     * BlockItem.place on the client: the block is in its world from this click on, and the movement of this very
     * tick already collides with it (a player walking backward off an edge lands on the block they just put
     * there). Followed for blocks whose shape does not depend on how they are placed; the simulation tries the
     * world with and without it, since the click may not have placed anything (a chest was opened instead,
     * a mob stood in the way).
     */
    private void predictPlacement(ServerboundUseItemOnPacket use, BlockPos clicked, BlockPos next) {
        PlayerEnv env = p.compensated().env();
        if (!p.strictMovement() || env.spectator || env.adventure || !p.snapshot().fresh()) return;
        boolean main = use.getHand() == net.minecraft.world.InteractionHand.MAIN_HAND;
        int state = VanillaData.plainCubePlaced(p.snapshot().slot(main ? p.heldSlot() : 9));
        if (state < 0) return;
        var world = p.world();
        var view = world.optimisticView();
        // BlockPlaceContext: a replaceable block that was clicked (grass, snow) is replaced itself
        BlockPos at = VanillaData.replaceable(view.state(clicked.getX(), clicked.getY(), clicked.getZ())) ? clicked : next;
        if (at.getY() < world.minY() || at.getY() >= world.maxY()) return;
        if (!VanillaData.replaceable(view.state(at.getX(), at.getY(), at.getZ()))) return;
        // Level.isUnobstructed: no entity that blocks building overlaps the new block (touching it does not)
        dev.relaxedac.bukkit.engine.math.Box cell = new dev.relaxedac.bukkit.engine.math.Box(at.getX() + 1.0E-7, at.getY() + 1.0E-7, at.getZ() + 1.0E-7,
                at.getX() + 1 - 1.0E-7, at.getY() + 1 - 1.0E-7, at.getZ() + 1 - 1.0E-7);
        if (p.movement().body.box((float) env.scale).intersects(cell)) return;
        dev.relaxedac.bukkit.engine.math.Box around = cell.inflate(0.5);
        if (p.entities().pushCandidatesNear(around, p.entityId(), p.vehicleId()) > 0
                || !p.entities().collidersNear(around, p.vehicleId()).isEmpty()) return;
        long key = at.asLong();
        if (!placedThisTick.containsKey(key)) placedThisTick.put(key, view.state(at.getX(), at.getY(), at.getZ()));
        world.predictPlace(at.getX(), at.getY(), at.getZ(), state, use.getSequence());
    }

    private boolean certainlyAir(int x, int y, int z) {
        var world = p.world();
        int now = world.confirmed(x, y, z);
        if (now < 0 || !VanillaData.isAir(now) || world.unstable(x, y, z)) return false;
        int then = world.optimisticView().state(x, y, z);
        if (then < 0 || !VanillaData.isAir(then)) return false;
        // a piston moves its blocks on the client before the server's block updates are even sent
        return !p.pistonNear(new dev.relaxedac.bukkit.engine.math.Box(x - 2, y - 2, z - 2, x + 3, y + 3, z + 3));
    }

    /** True when this use continues a run that only a held button without its delay produces, and it should be dropped. */
    private boolean fastUse() {
        if (!useStreakCold || useStreak < FAST_USE_TICKS || !p.strictMovement() || place.allowed("FastUse")) return false;
        if (useOnThisTick + usesThisTick > 1) return false; // one flag per tick
        return place.flag("FastUse", 1.0, "used an item on " + (useStreak + 1) + " ticks in a row (a held button repeats every 4 ticks)");
    }

    private boolean cancelPlace(ServerboundUseItemOnPacket use) {
        BlockPos pos = use.getHitResult().getBlockPos();
        p.resyncBlocks(use.getSequence(), pos, pos.relative(use.getHitResult().getDirection()));
        return false;
    }

    public boolean onUseItem(ServerboundUseItemPacket use, TickData tick) {
        p.checks().badPackets.sequence(use.getSequence(), "USE_ITEM", use.getHand());
        p.movement().lastUseTick = p.clientTicks();
        p.cortex().onUseClick();
        if (use.getHand() == net.minecraft.world.InteractionHand.MAIN_HAND) usesThisTick++;
        if (VanillaData.placesByPlainUse(p.snapshot().slot(use.getHand() == net.minecraft.world.InteractionHand.MAIN_HAND ? p.heldSlot() : 9))
                || !p.snapshot().fresh()) plainUseSeq = Math.max(plainUseSeq, use.getSequence());
        if (fastUse()) return false;
        if (!p.checks().inventory.action("using an item")) return false;
        if (p.strictMovement() && !place.allowed("WhileBreaking") && certainlyDigging()) {
            place.flag("WhileBreaking", 1.0, "used an item while breaking a block");
        }
        tick.useYaw = use.getYRot();
        tick.usePitch = use.getXRot();
        tick.hasUseRotation = true;
        return true;
    }

    public void onPickBlock(BlockPos pos) {
        targets.add(new Target("pick", pos.getX(), pos.getY(), pos.getZ(), null, null, false,
                unknownToUs(pos.getX(), pos.getY(), pos.getZ())));
    }

    public void onAck(int seq) {
        if (seq >= plainUseSeq) plainUseSeq = -1;
        p.world().ackPredictions(seq);
    }

    /** End of tick: the rotation of the tick is known; verify every block target with the crosshair ray. */
    public void afterTick(TickData t) {
        // one click is one use sequence: a block use, an item use, or both (the block passed it on)
        int clicks = Math.max(useOnThisTick, usesThisTick);
        // the press after a pause, and the tick after it (a press can carry two clicks: the click and the held repeat)
        if (clicks > 0 && ticksSinceUse > 5) freshPress = 2;
        if (clicks == 1) {
            if (useStreak == 0) useStreakCold = freshPress > 0;
            useStreak++;
        } else {
            useStreak = 0;
        }
        if (freshPress > 0) freshPress--;
        ticksSinceUse = clicks > 0 ? 0 : Math.min(1000, ticksSinceUse + 1);
        useOnThisTick = usesThisTick = 0;
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        if (t.hasUseRotation && p.strictMovement()) {
            if (Math.abs(t.useYaw - yaw) > 1.0E-4F || Math.abs(t.usePitch - pitch) > 1.0E-4F) {
                if (!p.checks().badPackets.heldUse(t.useYaw, t.usePitch)) p.checks().badPackets.impossible("Rotation", String.format(Locale.ROOT,
                        "item used facing %.2f/%.2f while looking %.2f/%.2f", t.useYaw, t.usePitch, yaw, pitch));
            }
        }
        p.checks().badPackets.look(yaw, pitch);
        float headYaw = prevYaw;
        prevYaw = yaw;
        if (targets.isEmpty() || !eyeKnown) return;
        PlayerEnv env = p.compensated().env();
        double blockRange = env.blockInteractionRange, entityRange = env.entityInteractionRange;
        PlayerEnv maybe = p.compensated().maybeEnv(p.compensated().uncertain());
        if (maybe != null) {
            blockRange = Math.max(blockRange, maybe.blockInteractionRange);
            entityRange = Math.max(entityRange, maybe.entityInteractionRange);
        }
        // The crosshair origin is only known for a player on their own feet whose position we follow:
        // a rider reports no position (and a boat turns the view after the pick), a spectator looks from
        // inside blocks or through another entity, and during a setback the client is somewhere else.
        if (p.vehicleId() >= 0 || !p.vehicleSettled() || p.movement().pendingSetback || p.dead() || p.sleeping()
                || env.spectator || (maybe != null && (maybe.spectator || maybe.scale != env.scale))) return;
        // a plain use of a bucket or lily pad changed a block we cannot place: wait for its acknowledgement
        if (plainUseSeq >= 0) return;
        double maxDist = Math.max(blockRange, entityRange);
        Vec3 look = lookVector(yaw, pitch);
        // a spear (attack range item) picks with the head yaw, which is the yaw of the tick before
        VanillaData.ItemInfo held = p.snapshot().slot(p.heldSlot());
        Vec3 headLook = (held.attackRange() != null || !p.snapshot().fresh()) && headYaw != yaw ? lookVector(headYaw, pitch) : null;
        for (Target tg : targets) {
            if (p.bedrock() && p.vehicleId() < 0) bedrockAim(tg, look, pitch);
            verify(tg, look, headLook, maxDist, blockRange);
        }
    }

    public final BedrockAim bedrockAim = new BedrockAim();
    private int scaffoldUntil;
    // what the placing that got stopped was (scaffold, place, crystal): the clicks refused after it keep that name
    private String stopWhat = "scaffold";

    private void bedrockAim(Target tg, Vec3 look, float pitch) {
        if (tg.location == null || tg.unstable && !tg.place || env().instabuild && !tg.place) return;
        double off = offRay(tg.location, eyeX, eyeY, eyeZ);
        if (!tg.place || tg.face == null || tg.face.getStepY() != 0) {
            bedrockAim.click(off);
            return;
        }
        double best = -1;
        for (int i = 0; i < 125; i++) {
            double x = tg.x + i % 5 / 4.0 - eyeX, y = tg.y + i / 5 % 5 / 4.0 - eyeY, z = tg.z + i / 25 / 4.0 - eyeZ;
            best = Math.max(best, (x * look.x + y * look.y + z * look.z) / Math.max(1.0E-6, Math.sqrt(x * x + y * y + z * z)));
        }
        double flat = Math.max(1.0E-6, Math.hypot(look.x, look.z));
        boolean ahead = (tg.face.getStepX() * look.x + tg.face.getStepZ() * look.z) / flat > 0.2 && pitch > 0;
        boolean underFeet = Math.abs(tg.y + 1 - p.movement().lastY) < 1.3 && Math.abs(tg.x + 0.5 - eyeX) < 1 && Math.abs(tg.z + 0.5 - eyeZ) < 1;
        double angle = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, best))));
        if (bedrockAim.side(off, angle, ahead && underFeet, p.clientTicks())) {
            scaffoldUntil = p.clientTicks() + 60;
            stopWhat = "scaffold";
            interact.flag("Scaffold", 1.0, angle > 60 ? String.format(Locale.ROOT, "Bedrock: keeps placing blocks it does not look at (%.0f degrees away)", angle)
                    : String.format(Locale.ROOT, "Bedrock: keeps placing blocks %.2f blocks beside the crosshair", off));
        }
    }

    private PlayerEnv env() { return p.compensated().env(); }

    private void verify(Target tg, Vec3 look, Vec3 headLook, double maxDist, double blockRange) {
        double[] eyes = candidateEyes();
        boolean anyLoadedIssue = false;
        double bestDist = Double.MAX_VALUE;
        String mismatch = null;
        // Two views: nothing in flight applied yet, and everything applied. A client is in one of the two
        // unless the ray passes two or more changing blocks (it may be in between) or a block we cannot know.
        var world = p.world();
        var appliedNow = world.optimisticView();
        // the crosshair was picked before any click of this tick: blocks those clicks placed were not there yet
        dev.relaxedac.bukkit.engine.world.BlockView applied = placedThisTick.isEmpty() ? appliedNow : (x, y, z) -> {
            int before = placedThisTick.get(BlockPos.asLong(x, y, z));
            return before != Integer.MIN_VALUE ? before : appliedNow.state(x, y, z);
        };
        rayDivergent.clear();
        rayUnstable = false;
        dev.relaxedac.bukkit.engine.world.BlockView confirmed = (x, y, z) -> {
            int now = world.confirmed(x, y, z);
            noteRayBlock(x, y, z, now, applied.state(x, y, z));
            return now;
        };
        dev.relaxedac.bukkit.engine.world.BlockView optimistic = (x, y, z) -> {
            int then = applied.state(x, y, z);
            noteRayBlock(x, y, z, world.confirmed(x, y, z), then);
            return then;
        };
        // a shulker box outline follows its lid, which only the client animates: the block must match, not the point
        boolean lid = VanillaData.isShulkerBox(world.confirmed(tg.x, tg.y, tg.z)) || VanillaData.isShulkerBox(applied.state(tg.x, tg.y, tg.z));
        boolean contextual = false;
        int rays = 0, onTarget = 0;
        // The client sends the point where its crosshair ray meets the block, as floats relative to the block.
        // With the eye, the look and the block's outline known exactly, ours is the same point to float
        // precision. Otherwise the eye may be up to the 0.0002 blocks a client does not report away from where
        // we have it (and further in a pose we do not know), which moves the point along the surface.
        boolean exactPoint = p.strictMovement() && poseExact && (posSent || (simX == eyeX && simY == eyeY && simZ == eyeZ))
                && VanillaData.fullOutline(world.confirmed(tg.x, tg.y, tg.z)) && VanillaData.fullOutline(applied.state(tg.x, tg.y, tg.z));
        double pointTol = exactPoint ? POINT_EXACT : POINT_LOOSE;
        double offPoint = Double.MAX_VALUE;
        for (int holding = 0; holding < 2; holding++) {
            if (holding == 1 && !contextual) break; // only scaffolding and light look different to their holder
            for (int dir = 0; dir < 2; dir++) {
                Vec3 l = dir == 0 ? look : headLook;
                if (l == null) continue;
                for (double ey : eyes) {
                    for (int view = 0; view < 2; view++) {
                        VanillaData.Ray g = new VanillaData.Ray(view == 0 ? confirmed : optimistic, false);
                        g.holdingContext = holding == 1;
                        BlockHitResult hit = VanillaData.clip(g, eyeX, ey, eyeZ,
                                eyeX + l.x * maxDist, ey + l.y * maxDist, eyeZ + l.z * maxDist);
                        if (g.touchedUnloaded) anyLoadedIssue = true;
                        if (g.sawContextual) contextual = true;
                        rays++;
                        if (hit == null) {
                            if (mismatch == null) mismatch = "looked at nothing";
                            continue;
                        }
                        BlockPos hp = hit.getBlockPos();
                        if (hp.getX() != tg.x || hp.getY() != tg.y || hp.getZ() != tg.z) {
                            if (mismatch == null) mismatch = "looked at " + hp.getX() + "," + hp.getY() + "," + hp.getZ();
                            continue;
                        }
                        double d = hit.getLocation().distanceTo(new Vec3(eyeX, ey, eyeZ));
                        if (d >= blockRange) {
                            bestDist = Math.min(bestDist, d);
                            if (mismatch == null) mismatch = String.format(Locale.ROOT, "%.2f blocks away (max %.2f)", d, blockRange);
                            continue;
                        }
                        if (lid) {
                            trace(tg, "ok:lid");
                            return;
                        }
                        onTarget++;
                        if (tg.face != null && tg.place && hit.getDirection() != tg.face) {
                            if (mismatch == null) mismatch = "clicked face " + tg.face + " but the visible face is " + hit.getDirection();
                            continue;
                        }
                        if (tg.location != null) {
                            double res2 = hit.getLocation().distanceToSqr(tg.location);
                            if (res2 > pointTol * pointTol) {
                                offPoint = Math.min(offPoint, Math.sqrt(res2));
                                if (mismatch == null) mismatch = "clicked a point that is not where the crosshair meets the block";
                                continue;
                            }
                        }
                        trace(tg, tg.location == null ? "ok" : String.format(Locale.ROOT, "ok res=%.2e", Math.sqrt(hit.getLocation().distanceToSqr(tg.location))));
                        return; // a legitimate interpretation exists
                    }
                }
            }
        }
        // Whatever else the ray passed, every way we can cast it ends on the clicked block, and that block is a
        // plain cube we know: the face and the point it lands on follow from the eye and the look alone, so no
        // block change still in flight explains a click somewhere else on it.
        boolean certainTarget = rays > 0 && onTarget == rays && !tg.unstable
                && VanillaData.fullOutline(world.confirmed(tg.x, tg.y, tg.z)) && VanillaData.fullOutline(applied.state(tg.x, tg.y, tg.z));
        if ((anyLoadedIssue || tg.unstable || rayUnstable || rayDivergent.size() >= 2) && !certainTarget) {
            trace(tg, "skipped:" + (anyLoadedIssue ? "unloaded " : "") + (tg.unstable ? "target-unknown " : "")
                    + (rayUnstable ? "ray-unstable " : "") + (rayDivergent.size() >= 2 ? "ray-divergent " : "") + "would be: " + mismatch);
            return;
        }
        // a piston moves its blocks on the client a tick before the server's block updates are even sent
        if (p.pistonNear(new dev.relaxedac.bukkit.engine.math.Box(Math.min(eyeX, tg.x) - 1, Math.min(eyeY, tg.y) - 2, Math.min(eyeZ, tg.z) - 1,
                Math.max(eyeX, tg.x + 1) + 1, Math.max(eyeY, tg.y + 1) + 1, Math.max(eyeZ, tg.z + 1) + 1))) return;
        // the crosshair was on the right block and face: what is wrong is the point alone
        boolean pointOnly = offPoint != Double.MAX_VALUE && bestDist == Double.MAX_VALUE;
        if (pointOnly) {
            mismatch = String.format(Locale.ROOT, "clicked a point that is not where the crosshair meets the block (%.5f blocks off)", offPoint);
        }
        // too far whatever the look: the nearest point of the block is out of reach from every eye height it could have
        double nearest = Double.MAX_VALUE;
        for (double ey : eyes) {
            double nx = eyeX - McMath.clamp(eyeX, tg.x, tg.x + 1.0), ny = ey - McMath.clamp(ey, tg.y, tg.y + 1.0),
                    nz = eyeZ - McMath.clamp(eyeZ, tg.z, tg.z + 1.0);
            nearest = Math.min(nearest, Math.sqrt(nx * nx + ny * ny + nz * nz));
        }
        if (nearest > blockRange + 0.1) {
            String far = String.format(Locale.ROOT, "%s %d,%d,%d: %.2f blocks away (max %.2f)", tg.what, tg.x, tg.y, tg.z, nearest, blockRange);
            trace(tg, "mismatch: " + far);
            if (p.bedrock()) return;
            // Out of reach AND the body is not even looking at it: the click came from a camera somewhere else
            // (freecam digging or opening chests while the player stays put). A reach cheat aims at its target.
            double dx = tg.x + 0.5 - eyeX, dy = tg.y + 0.5 - eyes[0], dz = tg.z + 0.5 - eyeZ;
            double cos = (dx * look.x + dy * look.y + dz * look.z) / Math.max(1.0E-6, Math.sqrt(dx * dx + dy * dy + dz * dz));
            double away = Math.toDegrees(Math.acos(McMath.clamp(cos, -1.0, 1.0)));
            if (away > 30.0) {
                interact.flag("Freecam", 1.0, String.format(Locale.ROOT, "%s while the body looks %.0f° away from it", far, away));
                return;
            }
            interact.flag("Reach", 1.0, far);
            return;
        }
        trace(tg, "mismatch: " + mismatch);
        if (p.bedrock()) return; // judged by bedrockAim
        String type = bestDist != Double.MAX_VALUE ? "Reach" : tg.what.equals("crystal") ? "AutoCrystal"
                : tg.what.equals("scaffold") ? "Scaffold" : tg.place ? "Place" : tg.what.equals("pick") ? "Pick" : "Raycast";
        if ((type.equals("Place") || type.equals("Scaffold")) && keepsBuildingBlind(tg.x, tg.y, tg.z, type.equals("Scaffold"))) type = "AutoBuild";
        // one unexplained click can still be the 0.0002 blocks of movement a client does not report: two in a row is not
        boolean stop = interact.buffered(1.0, p.strictMovement() ? 1.0 : 2.5, type, 1.0,
                tg.what + " " + tg.x + "," + tg.y + "," + tg.z + ": " + mismatch);
        // the click was judged after it went through: the next blocks are not placed, for as long as it goes on
        if (stop && tg.place && !type.equals("Reach")) {
            scaffoldUntil = p.clientTicks() + 40;
            stopWhat = tg.what;
        }
        if (!pointOnly) p.cortex().onHiddenInteraction(tg.x, tg.y, tg.z);
    }

    /** Where and when the last clicks that did not match the crosshair were: {tick, block, 1 = under the feet}. */
    private final java.util.ArrayDeque<long[]> blindPlaces = new java.util.ArrayDeque<>();

    /**
     * Five different blocks within ten seconds clicked without looking at them, over more than a second (a burst of
     * held-back packets arrives all at once): a program is building (printer, schematic builder).
     * When most of them went under the player's own feet it is a scaffold, which keeps its own name.
     */
    private boolean keepsBuildingBlind(int x, int y, int z, boolean underFeet) {
        long now = p.clientTicks(), pos = BlockPos.asLong(x, y, z);
        blindPlaces.removeIf(b -> now - b[0] > 200 || b[1] == pos);
        blindPlaces.addLast(new long[]{now, pos, underFeet ? 1 : 0});
        if (blindPlaces.size() > 32) blindPlaces.removeFirst();
        long under = blindPlaces.stream().filter(b -> b[2] == 1).count();
        return under * 2 < blindPlaces.size() && blindPlaces.size() >= 5 && now - blindPlaces.peekFirst()[0] > 20;
    }

    /** testing.trace-movement: what the crosshair check made of every click of a traced player. */
    private void trace(Target tg, String verdict) {
        String prefix = p.plugin().traceMovementPrefix;
        if (prefix == null || !p.name.startsWith(prefix)) return;
        p.plugin().getLogger().info(String.format(Locale.ROOT,
                "[trace-click] %s t=%d %s %d,%d,%d face=%s at=%s yaw=%.3f pitch=%.3f eye=(%.3f,%.3f,%.3f) keys=%s ground=%s offray=%s -> %s",
                p.name, p.clientTicks(), tg.what, tg.x, tg.y, tg.z, tg.face,
                tg.location == null ? "-" : String.format(Locale.ROOT, "(%.3f,%.3f,%.3f)", tg.location.x - tg.x, tg.location.y - tg.y, tg.location.z - tg.z),
                p.movement().yaw, p.movement().pitch, eyeX, eyeY, eyeZ, keys(), p.movement().body.onGround,
                tg.location == null ? "-" : String.format(Locale.ROOT, "%.1e/%.1e%s", offRay(tg.location, eyeX, eyeY, eyeZ),
                        offRay(tg.location, simX, simY, simZ), posSent ? "" : "(no pos)"), verdict));
    }

    private String keys() {
        var m = p.movement();
        return (m.kForward ? "W" : "") + (m.kBackward ? "S" : "") + (m.kLeft ? "A" : "") + (m.kRight ? "D" : "")
                + (m.kJump ? "j" : "") + (m.kShift ? "s" : "") + (m.kSprint ? "r" : "") + (m.sprinting ? "+sprint" : "");
    }

    private void noteRayBlock(int x, int y, int z, int confirmed, int applied) {
        if (!ownThisTick.isEmpty()) {
            long key = BlockPos.asLong(x, y, z);
            if (ownThisTick.containsKey(key)) {
                // changed by a click of this very tick: the crosshair was picked before it, in the world as it was
                if (ownThisTick.get(key)) rayUnstable = true;
                return;
            }
        }
        if (p.world().unstableForDig(x, y, z) || shapeMayDiffer(x, y, z, confirmed, applied)) rayUnstable = true;
        else if (confirmed != applied) rayDivergent.add(BlockPos.asLong(x, y, z));
    }

    /**
     * The client reshaped this cell itself when it broke or placed the block next to it (plant halves, doors,
     * beds, torches, fence arms). A plain full block keeps its outline whatever happens next to it.
     */
    private boolean shapeMayDiffer(int x, int y, int z, int confirmed, int applied) {
        return p.world().nearOwnChange(x, y, z) && !(VanillaData.fullOutline(confirmed) && VanillaData.fullOutline(applied));
    }

    /** Remembers whether a cell was already unknown before a click of this tick changed it. */
    private void noteOwnChange(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        if (!ownThisTick.containsKey(key)) ownThisTick.put(key, unknownToUs(x, y, z));
    }

    private boolean unknownToUs(int x, int y, int z) {
        var w = p.world();
        return w.unstableForDig(x, y, z) || shapeMayDiffer(x, y, z, w.confirmed(x, y, z), w.optimisticView().state(x, y, z));
    }

    /** Eye heights to consider: the exact pose when predicted, otherwise every pose a client could be in. */
    private double[] candidateEyes() {
        float scale = (float) p.compensated().env().scale;
        if (p.strictMovement() && poseExact) return new double[]{eyeY};
        double base = feetY; // where the player stood when the crosshair was picked, not after this tick's movement
        return new double[]{base + Pose.STANDING.eye(scale), base + Pose.CROUCHING.eye(scale), base + Pose.SWIMMING.eye(scale)};
    }

    public static Vec3 lookVector(float yaw, float pitch) {
        float xRad = pitch * (float) (Math.PI / 180.0);
        float yRad = -yaw * (float) (Math.PI / 180.0);
        float yCos = net.minecraft.util.Mth.cos(yRad);
        float ySin = net.minecraft.util.Mth.sin(yRad);
        float xCos = net.minecraft.util.Mth.cos(xRad);
        float xSin = net.minecraft.util.Mth.sin(xRad);
        return new Vec3(ySin * xCos, -xSin, yCos * xCos);
    }

    private String bedrockInput;

    public void everySecond() {
        if (p.bedrock()) {
            String input = p.plugin().clients().bedrockInput(p.uuid);
            bedrockAim.pointer = "KEYBOARD_MOUSE".equals(input) || "CONTROLLER".equals(input);
            if (p.traced() && !String.valueOf(input).equals(bedrockInput)) p.plugin().getLogger().info("[trace-input] " + p.name + " plays with " + input + " " + p.plugin().clients().inputProblem);
            if (p.traced()) bedrockInput = String.valueOf(input);
        }
        fastBreak.relax(0.2);
        nuker.relax(0.2);
        interact.relax(0.25);
        place.relax(0.2);
    }
}
