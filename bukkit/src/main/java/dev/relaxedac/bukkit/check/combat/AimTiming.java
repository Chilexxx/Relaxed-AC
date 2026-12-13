package dev.relaxedac.bukkit.check.combat;

import dev.relaxedac.bukkit.check.SimpleCheck;
import dev.relaxedac.bukkit.check.world.WorldChecks;
import dev.relaxedac.bukkit.compensation.EntityTracker;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.engine.math.Box;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;

/**
 * Timing of the aim that only a program has.
 * <ul>
 * <li><b>Triggerbot</b>: the hit lands within one tick of the crosshair reaching the target, while the weapon had
 * long recharged. Seeing it and pressing takes a person 150 ms at the very least (three ticks); a hand already
 * clicking hits at random moments. Eight of the last ten such hits within a tick.</li>
 * <li><b>BowAimbot</b>: while a bow is drawn, the head turns exactly as much as the bearing of a moving player
 * changes: over the last ten ticks of the draw less than a degree off in all, while the player moved more than four
 * degrees across the view. A hand following a target is several degrees off. Three such shots within 5 minutes.</li>
 * </ul>
 */
final class AimTiming {
    private final RacPlayer p;
    private final SimpleCheck multiAura, hitbox;

    // triggerbot
    private int focusId = -1, onSince = Integer.MIN_VALUE / 2, lastAttackTick = Integer.MIN_VALUE / 2;
    private boolean wasOn;
    private final boolean[] quick = new boolean[10];
    private int quickN, quickPos;

    // bow aimbot
    private int bowTicks, bowTarget = -1;
    private long[] shotTimes = {Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE};
    private int shotPos;

    AimTiming(RacPlayer p, SimpleCheck multiAura, SimpleCheck hitbox) {
        this.p = p;
        this.multiAura = multiAura;
        this.hitbox = hitbox;
    }

    /** Every tick, after the attacks of the tick were checked. */
    void afterTick(double eyeX, double eyeY, double eyeZ, it.unimi.dsi.fastutil.ints.IntList attacked) {
        if (p.bedrock() || !p.strictMovement()) return;
        int t = p.clientTicks();
        float yaw = p.movement().yaw, pitch = p.movement().pitch;
        Vec3 eye = new Vec3(eyeX, eyeY, eyeZ), look = WorldChecks.lookVector(yaw, pitch);
        // ---- triggerbot ----
        EntityTracker.Tracked focus = focusId >= 0 ? p.entities().get(focusId) : null;
        if (focus != null) {
            boolean on = onTarget(eye, look, focus.possibleBox());
            if (on && !wasOn) onSince = t;
            wasOn = on;
        }
        for (int i = 0; i < attacked.size(); i++) {
            int id = attacked.getInt(i);
            if (id == focusId && focus != null && wasOn && t - lastAttackTick >= 25 && onSince > lastAttackTick && t - onSince <= 6) {
                quick[quickPos] = t - onSince <= 1;
                quickPos = (quickPos + 1) % quick.length;
                quickN = Math.min(quick.length, quickN + 1);
                int fast = 0;
                for (int k = 0; k < quickN; k++) if (quick[k]) fast++;
                if (quickN == quick.length && fast >= 8) {
                    multiAura.flag("Triggerbot", 1.0, fast + " of the last 10 hits came within a tick of the crosshair reaching the target");
                    quickN = 0;
                }
            }
            if (id != focusId) {
                focusId = id;
                wasOn = true; // it was just hit: on target now
                onSince = t;
            }
            lastAttackTick = t;
        }
        // ---- bow aimbot ----
        boolean drawing = p.movement().certainlyUsing() && p.heldCertainly(info -> "minecraft:bow".equals(info.id()));
        if (!drawing) {
            if (bowTicks >= 12 && hN >= WINDOW + MAX_LAG + 1) judgeShot();
            bowTicks = 0;
            bowTarget = -1;
            hN = 0;
            return;
        }
        bowTicks++;
        EntityTracker.Tracked target = bowTarget >= 0 ? p.entities().get(bowTarget) : null;
        if (target == null) {
            target = nearestPlayerInView(eye, look);
            bowTarget = target == null ? -1 : target.id;
            hN = 0;
        }
        if (target == null) return;
        Box b = target.currentBox(); // where the client shows it
        double bearing = Math.toDegrees(Math.atan2(-((b.minX() + b.maxX()) / 2 - eyeX), (b.minZ() + b.maxZ()) / 2 - eyeZ));
        int i = hN % H;
        if (hN == 0) {
            yawH[i] = yaw;
            bearH[i] = bearing;
        } else { // unwrapped, so differences never jump by 360
            int j = (hN - 1) % H;
            yawH[i] = yawH[j] + wrap(yaw - yawH[j]);
            bearH[i] = bearH[j] + wrap(bearing - bearH[j]);
        }
        hN++;
    }

    private static final int H = 32, WINDOW = 10, MAX_LAG = 4;
    private final double[] yawH = new double[H], bearH = new double[H];
    private int hN;

    /**
     * How far the turns of the head over the last ten ticks of the draw were from the turns of the bearing to the
     * target as the client shows it, at the lag (0-4 ticks) that fits best: an aimbot copies them, a hand does not.
     */
    private void judgeShot() {
        double across = 0, best = Double.MAX_VALUE;
        int end = hN - 1;
        for (int k = end - WINDOW + 1; k <= end; k++) across += Math.abs(bearH[k % H] - bearH[(k - 1) % H]);
        for (int lag = 0; lag <= MAX_LAG; lag++) {
            double off = 0;
            for (int k = end - WINDOW + 1; k <= end; k++) {
                double dYaw = yawH[k % H] - yawH[(k - 1) % H];
                double dBear = bearH[(k - lag) % H] - bearH[(k - lag - 1) % H];
                off += Math.abs(dYaw - dBear);
            }
            best = Math.min(best, off);
        }
        double off = best;
        if (p.traced()) p.plugin().getLogger().info(String.format(Locale.ROOT, "[trace-bow] %s off %.2f across %.2f", p.name, off, across));
        if (across <= 4.0 || off >= Math.max(1.0, across * 0.08)) return;
        long now = System.nanoTime();
        shotTimes[shotPos] = now;
        shotPos = (shotPos + 1) % shotTimes.length;
        int recent = 0;
        for (long s : shotTimes) if (s != Long.MIN_VALUE && now - s < 300_000_000_000L) recent++;
        if (recent >= 3) {
            hitbox.flag("BowAimbot", 1.0, String.format(Locale.ROOT,
                    "the bow followed a moving player within %.2f degrees over half a second (it moved %.1f degrees), 3 shots in 5 minutes", off, across));
            java.util.Arrays.fill(shotTimes, Long.MIN_VALUE);
        }
    }

    private EntityTracker.Tracked nearestPlayerInView(Vec3 eye, Vec3 look) {
        EntityTracker.Tracked best = null;
        double bestCos = Math.cos(Math.toRadians(20));
        for (EntityTracker.Tracked e : p.entities().all()) {
            if (!e.player || e.id == p.entityId()) continue;
            Box b = e.possibleBox();
            double x = (b.minX() + b.maxX()) / 2 - eye.x, y = (b.minY() + b.maxY()) / 2 - eye.y, z = (b.minZ() + b.maxZ()) / 2 - eye.z;
            double d = Math.sqrt(x * x + y * y + z * z);
            if (d < 4 || d > 80) continue;
            double cos = (x * look.x + y * look.y + z * look.z) / d;
            if (cos > bestCos) {
                bestCos = cos;
                best = e;
            }
        }
        return best;
    }

    private static boolean onTarget(Vec3 eye, Vec3 look, Box b) {
        AABB box = new AABB(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ());
        return box.contains(eye) || box.clip(eye, eye.add(look.scale(8.0))).isPresent();
    }

    private static double wrap(double a) {
        a %= 360.0;
        if (a >= 180.0) a -= 360.0;
        if (a < -180.0) a += 360.0;
        return a;
    }
}
