package dev.relaxedac.bukkit.check.world;

import dev.relaxedac.bukkit.check.CheckManager;
import dev.relaxedac.bukkit.check.SimpleCheck;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;
import dev.relaxedac.bukkit.engine.player.PlayerBody;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;
import dev.relaxedac.bukkit.engine.player.Pose;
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

    // digging state (MultiPlayerGameMode)
    private boolean digging;
    private int digX, digY, digZ;
    private int digStartTick;
    private float progress;
    private int lastStopTick = -100;

    // per tick
    private double eyeX, eyeY, eyeZ;
    private Pose eyePose = Pose.STANDING;
    private boolean eyeKnown;
    private final List<Target> targets = new ArrayList<>(4);
    private int distinctDigs;
    private long firstDigKey = Long.MIN_VALUE;
    private int placements;

    private record Target(String what, int x, int y, int z, Direction face, Vec3 location, boolean place) {
    }

    public WorldChecks(RacPlayer p, CheckManager m) {
        this.p = p;
        fastBreak = m.add(new SimpleCheck(p, "fastbreak", "world"));
        nuker = m.add(new SimpleCheck(p, "nuker", "world"));
        interact = m.add(new SimpleCheck(p, "interact", "world"));
        place = m.add(new SimpleCheck(p, "place", "world"));
    }

    private int tickIndex() { return p.clientTicks() + 1; }

    public boolean digging() { return digging; }

    /** Start of a client tick: capture the crosshair origin and run one step of the destroy loop. */
    public void beforeTick() {
        PlayerBody b = p.movement().body;
        PlayerEnv env = p.compensated().env();
        eyeKnown = p.movement().initialized;
        eyeX = p.movement().lastX;
        eyeZ = p.movement().lastZ;
        eyePose = b.pose;
        eyeY = p.movement().lastY + eyePose.eye((float) env.scale);
        targets.clear();
        distinctDigs = 0;
        firstDigKey = Long.MIN_VALUE;
        placements = 0;
        if (digging && tickIndex() > digStartTick) {
            int state = solidState(digX, digY, digZ);
            if (state >= 0 && VanillaData.isAir(state)) {
                digging = false; // continueDestroyBlock stops on air without sending anything
            } else {
                progress += destroyStep(state);
            }
        }
    }

    /** Destroy progress of one tick, taking the most generous of the possible server states. */
    private float destroyStep(int state) {
        PlayerBody b = p.movement().body;
        VanillaData.ItemInfo held = p.snapshot().slot(p.heldSlot());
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

    /** Returns false to cancel (STOP is then rewritten to ABORT by the caller). */
    public boolean onAction(ServerboundPlayerActionPacket act, TickData tick) {
        BlockPos pos = act.getPos();
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        p.checks().badPackets.sequence(act.getSequence(), act.getAction().name());
        if (act.getSequence() > 0) p.world().clientPredict(x, y, z, act.getSequence());
        switch (act.getAction()) {
            case START_DESTROY_BLOCK -> {
                tick.digPackets++;
                if (!p.checks().inventory.action("mining")) return false;
                if (impossibleWhileUsing("mining")) return false;
                long key = BlockPos.asLong(x, y, z);
                if (firstDigKey == Long.MIN_VALUE) firstDigKey = key;
                else if (key != firstDigKey && !p.compensated().env().instabuild) {
                    nuker.flag("Multi", 1.0, "started breaking two different blocks in one tick");
                    return false;
                }
                targets.add(new Target("dig", x, y, z, act.getDirection(), null, false));
                if (p.compensated().env().instabuild) {
                    digging = false;
                    return true;
                }
                int state = solidState(x, y, z);
                float first = state < 0 ? 0 : destroyStepAt(state);
                if (first >= 1.0F || state < 0 || VanillaData.isAir(state)) {
                    digging = false; // instant break (or nothing there: the client sends START and stops)
                } else {
                    digging = true;
                    digX = x;
                    digY = y;
                    digZ = z;
                    digStartTick = tickIndex();
                    // A START from a click (startAttack) is followed by continueAttack in the SAME tick, which
                    // already adds one step of progress; a START from holding on a new target is not. Both look
                    // identical on the wire, so assume the faster one: a legit player is never flagged.
                    progress = first;
                }
                p.cortex().onDigStart(x, y, z, state);
                return true;
            }
            case STOP_DESTROY_BLOCK -> {
                tick.digPackets++;
                if (!p.checks().inventory.action("mining")) return false;
                targets.add(new Target("dig", x, y, z, act.getDirection(), null, false));
                if (p.compensated().env().instabuild) return true;
                if (!digging) {
                    nuker.flag("Stop", 1.0, "finished breaking a block it never started");
                    return false;
                }
                if (x != digX || y != digY || z != digZ) {
                    nuker.flag("Stop", 1.0, "finished breaking a different block than it started");
                    digging = false;
                    return false;
                }
                digging = false;
                lastStopTick = tickIndex();
                int ticksTaken = tickIndex() - digStartTick;
                int state = solidState(x, y, z);
                if (progress < 1.0F - 1.0E-5F && !p.world().unstable(x, y, z)) {
                    float perTick = Math.max(1.0E-6F, state < 0 ? 0.0F : destroyStepAt(state));
                    int needed = (int) Math.ceil(1.0 / perTick);
                    boolean cancel = fastBreak.flag("Progress", Math.min(5.0, (1.0F - progress) * 5.0F + 1.0F),
                            String.format(Locale.ROOT, "%s broken at %.0f%% after %d ticks (needs ~%d)",
                                    VanillaData.blockName(state), progress * 100.0F, ticksTaken, needed));
                    p.cortex().onDigFinish(x, y, z, state, ticksTaken, false);
                    return !cancel;
                }
                p.cortex().onDigFinish(x, y, z, state, ticksTaken, true);
                return true;
            }
            case ABORT_DESTROY_BLOCK -> {
                digging = false;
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
                VanillaData.ItemInfo held = p.snapshot().slot(p.heldSlot());
                if (!held.piercing() && p.snapshot().fresh()) p.checks().badPackets.impossible("Stab", "stab attack without a spear");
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

    private float destroyStepAt(int state) {
        PlayerBody b = p.movement().body;
        return VanillaData.destroyProgress(state, p.snapshot().slot(p.heldSlot()), p.compensated().env(),
                b.onGround || !p.strictMovement(), b.eyesInWater && p.strictMovement());
    }

    private boolean impossibleWhileUsing(String what) {
        if (p.movement().usingItem && p.movement().useUncertainTicks == 0 && p.strictMovement()) {
            p.checks().badPackets.impossible("Using", what + " while using an item");
            return true;
        }
        return false;
    }

    public boolean onUseItemOn(ServerboundUseItemOnPacket use, TickData tick) {
        BlockHitResult hit = use.getHitResult();
        BlockPos pos = hit.getBlockPos();
        p.checks().badPackets.sequence(use.getSequence(), "USE_ITEM_ON");
        if (!p.checks().inventory.action("placing/using a block")) return cancelPlace(use);
        if (impossibleWhileUsing("placing")) return cancelPlace(use);
        if (digging && p.strictMovement()) {
            int state = p.world().state(digX, digY, digZ);
            if (state >= 0 && !VanillaData.isAir(state)) {
                place.flag("WhileBreaking", 1.0, "placed while breaking a block");
                return cancelPlace(use);
            }
        }
        for (Target t : targets) {
            if (t.place && (t.x != pos.getX() || t.y != pos.getY() || t.z != pos.getZ() || t.face != hit.getDirection())) {
                place.flag("Multi", 1.0, "two different placement targets in one tick");
                return cancelPlace(use);
            }
        }
        placements++;
        BlockPos placed = pos.relative(hit.getDirection());
        p.world().clientPredict(pos.getX(), pos.getY(), pos.getZ(), use.getSequence());
        p.world().clientPredict(placed.getX(), placed.getY(), placed.getZ(), use.getSequence());
        targets.add(new Target("place", pos.getX(), pos.getY(), pos.getZ(), hit.getDirection(), hit.getLocation(), true));
        p.cortex().onPlace(pos.getX(), pos.getY(), pos.getZ(), hit.getDirection().ordinal());
        return true;
    }

    private boolean cancelPlace(ServerboundUseItemOnPacket use) {
        BlockPos pos = use.getHitResult().getBlockPos();
        p.resyncBlocks(use.getSequence(), pos, pos.relative(use.getHitResult().getDirection()));
        return false;
    }

    public boolean onUseItem(ServerboundUseItemPacket use, TickData tick) {
        p.checks().badPackets.sequence(use.getSequence(), "USE_ITEM");
        if (!p.checks().inventory.action("using an item")) return false;
        if (digging && p.strictMovement()) {
            int state = p.world().state(digX, digY, digZ);
            if (state >= 0 && !VanillaData.isAir(state)) place.flag("WhileBreaking", 1.0, "used an item while breaking a block");
        }
        tick.useYaw = use.getYRot();
        tick.usePitch = use.getXRot();
        tick.hasUseRotation = true;
        return true;
    }

    public void onPickBlock(BlockPos pos) {
        targets.add(new Target("pick", pos.getX(), pos.getY(), pos.getZ(), null, null, false));
    }

    public void onAck(int seq) {
        p.world().ackPredictions(seq);
    }

    /** End of tick: the rotation of the tick is known; verify every block target with the crosshair ray. */
    public void afterTick(TickData t) {
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        if (t.hasUseRotation && p.strictMovement()) {
            if (Math.abs(t.useYaw - yaw) > 1.0E-4F || Math.abs(t.usePitch - pitch) > 1.0E-4F) {
                p.checks().badPackets.impossible("Rotation", String.format(Locale.ROOT,
                        "item used facing %.2f/%.2f while looking %.2f/%.2f", t.useYaw, t.usePitch, yaw, pitch));
            }
        }
        if (targets.isEmpty() || !eyeKnown) return;
        PlayerEnv env = p.compensated().env();
        double blockRange = env.blockInteractionRange, entityRange = env.entityInteractionRange;
        PlayerEnv maybe = p.compensated().maybeEnv(p.compensated().uncertain());
        if (maybe != null) {
            blockRange = Math.max(blockRange, maybe.blockInteractionRange);
            entityRange = Math.max(entityRange, maybe.entityInteractionRange);
        }
        double maxDist = Math.max(blockRange, entityRange);
        Vec3 look = lookVector(yaw, pitch);
        for (Target tg : targets) verify(tg, look, maxDist, blockRange);
    }

    private void verify(Target tg, Vec3 look, double maxDist, double blockRange) {
        double[] eyes = candidateEyes();
        boolean anyLoadedIssue = false;
        double bestDist = Double.MAX_VALUE;
        String mismatch = null;
        for (double ey : eyes) {
            for (int view = 0; view < 2; view++) {
                VanillaData.Ray g = new VanillaData.Ray(view == 0 ? p.world() : p.world().optimisticView(), false);
                BlockHitResult hit = VanillaData.clip(g, eyeX, ey, eyeZ,
                        eyeX + look.x * maxDist, ey + look.y * maxDist, eyeZ + look.z * maxDist);
                if (g.touchedUnloaded) anyLoadedIssue = true;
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
                if (tg.face != null && tg.place && hit.getDirection() != tg.face) {
                    if (mismatch == null) mismatch = "clicked face " + tg.face + " but the visible face is " + hit.getDirection();
                    continue;
                }
                if (tg.location != null && hit.getLocation().distanceToSqr(tg.location) > 1.0E-4) {
                    if (mismatch == null) mismatch = "clicked a point that is not on the block surface it looked at";
                    continue;
                }
                return; // a legitimate interpretation exists
            }
        }
        if (anyLoadedIssue || p.world().unstable(tg.x, tg.y, tg.z)) return;
        String type = bestDist != Double.MAX_VALUE ? "Reach" : tg.place ? "Place" : tg.what.equals("pick") ? "Pick" : "Raycast";
        interact.buffered(1.0, p.strictMovement() ? 0.5 : 2.5, type, 1.0,
                tg.what + " " + tg.x + "," + tg.y + "," + tg.z + ": " + mismatch);
        p.cortex().onHiddenInteraction(tg.x, tg.y, tg.z);
    }

    /** Eye heights to consider: the exact pose when predicted, otherwise every pose a client could be in. */
    private double[] candidateEyes() {
        float scale = (float) p.compensated().env().scale;
        if (p.strictMovement()) return new double[]{eyeY};
        double base = p.movement().lastY;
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

    public void everySecond() {
        fastBreak.relax(0.2);
        nuker.relax(0.2);
        interact.relax(0.25);
        place.relax(0.2);
    }
}
