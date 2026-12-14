package dev.relaxedac.bukkit.replay;

import dev.relaxedac.bukkit.RelaxedAC;
import dev.relaxedac.bukkit.alert.AlertManager;
import dev.relaxedac.bukkit.data.RacPlayer;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Replays of flags: when a player gets an alert, the seconds before it, and everything after it for as long as it
 * keeps flagging (gaps under seconds-between-clips, up to max-seconds), and a few seconds more, are taken from its
 * {@link ReplayRecorder} and written to {@code plugins/RelaxedAC/replays/<uuid>/<time>_<check>.rpl} (gzip, about
 * 5 KB). Flags close together go into one clip. The folder is kept under {@code replay.max-mb} and
 * {@code replay.keep-days}: the oldest clips are deleted first. Everything here runs on one background thread.
 */
public final class ReplayStore {
    private static final int MAGIC = 0x52414352; // "RACR"
    private static final int VERSION = 3;
    private static final String[] NO_GEAR = {"minecraft:air", "minecraft:air", "minecraft:air", "minecraft:air", "minecraft:air"};

    private final RelaxedAC plugin;
    private final Path dir;
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "RelaxedAC-replay");
        t.setDaemon(true);
        return t;
    });
    /** Clips being made, by player. */
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    /** Every saved clip, oldest first (for the size and age limits). */
    private final Deque<Saved> saved = new ArrayDeque<>();
    private long savedBytes;

    private volatile boolean enabled = true;
    private volatile int before = 15, after = 8, gap = 10, maxSeconds = 300, keepDays = 14;
    private volatile long maxBytes = 50L * 1024 * 1024;

    public record Mark(int frame, String check, String type, String details, double vl) {
    }

    /** One saved clip, as listed: {@code index} 1 = the newest. */
    /** {@code time}: when the clip starts; {@code end}: when it ends. */
    public record Entry(Path file, long time, String label, long bytes, long end) {
    }

    /** {start, end} of a clip from its file name: {@code <start>-<end>_<label>.rpl} (older clips: {@code <start>_<label>.rpl}). */
    private long[] span(String n) {
        int us = n.indexOf('_');
        String head = n.substring(0, us < 0 ? n.length() - 4 : us);
        int dash = head.indexOf('-');
        long start = Long.parseLong(dash < 0 ? head : head.substring(0, dash));
        long end = dash < 0 ? start + (before + after) * 1000L : Long.parseLong(head.substring(dash + 1));
        return new long[]{start, end};
    }

    /** A clip read back for playback. */
    /** {@code skin}/{@code skinSignature}: the player's textures property when the clip was made ("" when it had none). */
    public record Clip(UUID uuid, String name, String world, long start, List<Mark> marks, ReplayRecorder.Frames frames,
                       String skin, String skinSignature, List<Other> others) {
    }

    /** Another player near the flagged one during the clip (the one it fought, ...): played along by time. */
    public record Other(UUID uuid, String name, String skin, String skinSignature, ReplayRecorder.Frames frames) {
    }

    /** At most this many other players in a clip, the closest first. */
    private static final int MAX_OTHERS = 8;
    private static final double OTHERS_RANGE = 40;

    /** The textures property (value, signature) the server has for a player now, or two empty strings. */
    static String[] skinOf(RacPlayer rp) {
        try {
            for (com.mojang.authlib.properties.Property pr : dev.relaxedac.bukkit.nms.Nms.handle(rp.bukkit).getGameProfile().properties().get("textures")) {
                return new String[]{pr.value(), pr.signature() == null ? "" : pr.signature()};
            }
        } catch (RuntimeException ignored) {
            // no skin: the client looks it up by uuid
        }
        return new String[]{"", ""};
    }

    /** The players that were within {@link #OTHERS_RANGE} of the flagged one at the same moment, their frames cut to the clip. */
    /** The players that were near it, the closest first, each up to the clip's end. */
    private List<Other> others(Pending p, ReplayRecorder.Frames m) {
        long t1 = m.time[m.n - 1] + 250;
        List<Near> list = new ArrayList<>(p.near.values());
        list.sort(Comparator.comparingDouble(x -> x.best));
        List<Other> out = new ArrayList<>();
        for (Near nb : list) {
            if (out.size() >= MAX_OTHERS) break;
            ReplayRecorder.Frames all = ReplayRecorder.Frames.join(nb.parts, Long.MAX_VALUE);
            int b = all.n;
            while (b > 0 && all.time[b - 1] > t1) b--;
            if (b < 2) continue;
            out.add(new Other(nb.uuid, nb.name, nb.skin, nb.skinSignature, b == all.n ? all : all.slice(0, b)));
        }
        return out;
    }

    /** Frames on their own (another player's): positions from their first frame, palettes for items and gear, times from {@code start}. */
    private static void writeFrames(DataOutputStream out, ReplayRecorder.Frames f, long start) throws IOException {
        List<String> items = new ArrayList<>();
        Map<String, Integer> itemAt = new HashMap<>();
        List<String[]> gear = new ArrayList<>();
        Map<String, Integer> gearAt = new HashMap<>();
        short[] ii = new short[f.n], gi = new short[f.n];
        for (int i = 0; i < f.n; i++) {
            String h = f.held[i] == null ? "minecraft:air" : f.held[i];
            ii[i] = (short) (int) itemAt.computeIfAbsent(h, k -> {
                items.add(k);
                return items.size() - 1;
            });
            String[] g = f.equip[i] == null ? NO_GEAR : f.equip[i];
            gi[i] = (short) (int) gearAt.computeIfAbsent(String.join("|", g), k -> {
                gear.add(g);
                return gear.size() - 1;
            });
        }
        out.writeInt(items.size());
        for (String s : items) out.writeUTF(s);
        out.writeInt(gear.size());
        for (String[] g : gear) for (int k = 0; k < 5; k++) out.writeUTF(k < g.length ? g[k] : "minecraft:air");
        out.writeInt(f.n);
        double ox = f.n > 0 ? f.x[0] : 0, oy = f.n > 0 ? f.y[0] : 0, oz = f.n > 0 ? f.z[0] : 0;
        out.writeDouble(ox);
        out.writeDouble(oy);
        out.writeDouble(oz);
        for (int i = 0; i < f.n; i++) {
            out.writeFloat((float) (f.x[i] - ox));
            out.writeFloat((float) (f.y[i] - oy));
            out.writeFloat((float) (f.z[i] - oz));
            out.writeFloat(f.yaw[i]);
            out.writeFloat(f.pitch[i]);
            out.writeShort(f.bits[i]);
            out.writeShort(ii[i]);
            out.writeShort(gi[i]);
            out.writeInt((int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, f.time[i] - start)));
        }
    }

    private static ReplayRecorder.Frames readFrames(DataInputStream in, long start) throws IOException {
        String[] items = new String[in.readInt()];
        for (int i = 0; i < items.length; i++) items[i] = in.readUTF();
        String[][] gear = new String[in.readInt()][];
        for (int g = 0; g < gear.length; g++) {
            gear[g] = new String[5];
            for (int k = 0; k < 5; k++) gear[g][k] = in.readUTF();
        }
        int n = in.readInt();
        double ox = in.readDouble(), oy = in.readDouble(), oz = in.readDouble();
        ReplayRecorder.Frames f = new ReplayRecorder.Frames(n, 0);
        for (int i = 0; i < n; i++) {
            f.x[i] = ox + in.readFloat();
            f.y[i] = oy + in.readFloat();
            f.z[i] = oz + in.readFloat();
            f.yaw[i] = in.readFloat();
            f.pitch[i] = in.readFloat();
            f.bits[i] = in.readShort();
            int h = in.readShort(), g = in.readShort();
            f.held[i] = h >= 0 && h < items.length ? items[h] : "minecraft:air";
            f.equip[i] = g >= 0 && g < gear.length ? gear[g] : null;
            f.time[i] = start + in.readInt();
        }
        return f;
    }

    private record Saved(Path file, long time, long bytes) {
    }

    /** A clip being made: it keeps going while the player keeps flagging. */
    private static final class Pending {
        final RacPlayer player;
        final String world;
        final long fromTick;
        final List<long[]> markTicks = new ArrayList<>();
        final List<AlertManager.Flag> flags = new ArrayList<>();
        final String skin, skinSignature;
        /** Frames copied out of the player's ring so far (it holds 30 s), and the running tick they reach. */
        final List<ReplayRecorder.Frames> parts = new ArrayList<>();
        long pulled;
        /** The newest flag: the clip ends seconds-after past it once seconds-between-clips go by without another. */
        long lastFlagMs, lastFlagTick;
        boolean closed;
        /** Other players that were near it while it was made (replay thread only). */
        final Map<UUID, Near> near = new HashMap<>();

        Pending(RacPlayer player, String world, long fromTick) {
            this.player = player;
            this.world = world;
            this.fromTick = fromTick;
            this.pulled = fromTick;
            // the skin as the server knows it now: the replay shows it even after the player left or was banned
            String[] s = skinOf(player);
            skin = s[0];
            skinSignature = s[1];
        }
    }

    /** Another player near a clip being made: its frames of the stretches it was near (with gaps where it was not). */
    private static final class Near {
        final UUID uuid;
        final String name, skin, skinSignature;
        final List<ReplayRecorder.Frames> parts = new ArrayList<>();
        long lastTime = Long.MIN_VALUE;
        double best = Double.MAX_VALUE;

        Near(UUID uuid, String name, String skin, String skinSignature) {
            this.uuid = uuid;
            this.name = name;
            this.skin = skin;
            this.skinSignature = skinSignature;
        }
    }

    /** How often a clip being made copies its new frames out of the ring. */
    private static final long PULL_MS = 5000;

    public ReplayStore(RelaxedAC plugin) {
        this.plugin = plugin;
        this.dir = plugin.getDataFolder().toPath().resolve("replays");
    }

    public void load(FileConfiguration c) {
        enabled = c.getBoolean("replay.enabled", true);
        before = Math.max(1, Math.min(25, c.getInt("replay.seconds-before", 15)));
        after = Math.max(0, Math.min(15, c.getInt("replay.seconds-after", 8)));
        // flags less than this apart are one clip (it keeps recording while they go on)
        gap = Math.max(1, Math.min(60, c.getInt("replay.seconds-between-clips", 10)));
        maxSeconds = Math.max(30, Math.min(600, c.getInt("replay.max-seconds", 300)));
        freeCamera = c.getBoolean("replay.free-camera", true);
        keepDays = Math.max(1, c.getInt("replay.keep-days", 14));
        maxBytes = Math.max(1, c.getLong("replay.max-mb", 50)) * 1024 * 1024;
        thread.execute(this::index);
    }

    /** Whether players' ticks are recorded at all (replay.enabled). */
    public boolean recording() { return enabled; }

    private volatile boolean freeCamera = true;

    /** Replays put the watching staff member in a free camera only it has (see {@link ReplayViewer}). */
    public boolean freeCamera() { return freeCamera; }

    /** An alert that staff see: starts a clip (or joins the one being made for this player). Any thread. */
    public void onFlag(AlertManager.Flag f) {
        if (!enabled) return;
        RacPlayer rp = plugin.player(f.uuid());
        if (rp == null || !f.place().known()) return;
        long now = rp.replay.total();
        Pending p = pending.get(f.uuid());
        if (p != null) {
            synchronized (p) {
                if (!p.closed) {
                    p.markTicks.add(new long[]{now});
                    p.flags.add(f);
                    p.lastFlagMs = f.time();
                    p.lastFlagTick = now;
                    return;
                }
            }
        }
        // a new clip: the seconds before the flag, but nothing the clip before it already shows
        long from = Math.max(Math.max(0, now - before * 20L), Math.min(now, rp.replay.clippedUntil));
        Pending np = new Pending(rp, f.place().world(), from);
        np.markTicks.add(new long[]{now});
        np.flags.add(f);
        np.lastFlagMs = f.time();
        np.lastFlagTick = now;
        if (pending.putIfAbsent(f.uuid(), np) != null) {
            onFlag(f);
            return;
        }
        thread.schedule(() -> pump(np), PULL_MS, TimeUnit.MILLISECONDS);
    }

    /** Copies a clip's new frames out of the ring every few seconds; saves it once the flags stop or it is long enough. */
    private void pump(Pending p) {
        try {
            pull(p);
            long quiet;
            synchronized (p) {
                quiet = System.currentTimeMillis() - p.lastFlagMs;
            }
            long wait = Math.max(gap, after) * 1000L;
            if (quiet >= wait || p.pulled - p.fromTick >= maxSeconds * 20L) {
                finish(p);
                return;
            }
            thread.schedule(() -> pump(p), Math.max(200, Math.min(PULL_MS, wait - quiet)), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            pending.remove(p.player.uuid, p);
            plugin.getLogger().warning("Replay of " + p.player.name + " not saved: " + t);
        }
    }

    /** The clip's frames since the last copy, and those of the players near it then. Replay thread. */
    private void pull(Pending p) {
        ReplayRecorder.Frames fr = p.player.replay.copySince(p.pulled);
        if (fr.n == 0) return;
        p.parts.add(fr);
        p.pulled = fr.first + fr.n;
        long t0 = fr.time[0] - 250, t1 = fr.time[fr.n - 1] + 250;
        double mx = fr.x[fr.n - 1], mz = fr.z[fr.n - 1];
        for (RacPlayer o : plugin.players()) {
            if (o == p.player || o.bukkit == null || !o.bukkit.isOnline() || !o.bukkit.getWorld().getName().equals(p.world)) continue;
            var om = o.movement();
            double ox = om.lastX - mx, oz = om.lastZ - mz;
            if (ox * ox + oz * oz > (OTHERS_RANGE + 80) * (OTHERS_RANGE + 80)) continue; // far away: not even looked at
            Near nb = p.near.get(o.uuid);
            ReplayRecorder.Frames all = o.replay.copySince(0);
            long since = Math.max(t0, nb == null ? Long.MIN_VALUE : nb.lastTime + 1);
            int a = 0, b = all.n;
            while (a < b && all.time[a] < since) a++;
            while (b > a && all.time[b - 1] > t1) b--;
            if (b - a < 2) continue;
            double best = Double.MAX_VALUE;
            int j = 0;
            for (int k = a; k < b; k += 5) {
                while (j + 1 < fr.n && fr.time[j + 1] <= all.time[k]) j++;
                double dx = all.x[k] - fr.x[j], dy = all.y[k] - fr.y[j], dz = all.z[k] - fr.z[j];
                best = Math.min(best, dx * dx + dy * dy + dz * dz);
            }
            if (best > OTHERS_RANGE * OTHERS_RANGE) continue;
            if (nb == null) {
                String[] skin = skinOf(o);
                nb = new Near(o.uuid, o.name, skin[0], skin[1]);
                p.near.put(o.uuid, nb);
            }
            nb.parts.add(all.slice(a, b));
            nb.lastTime = all.time[b - 1];
            nb.best = Math.min(nb.best, best);
        }
    }

    private void finish(Pending p) {
        pull(p);
        ReplayRecorder.Frames fr;
        List<Mark> marks = new ArrayList<>();
        synchronized (p) {
            long end = Math.min(p.pulled, p.lastFlagTick + after * 20L + 1);
            p.closed = true;
            p.player.replay.clippedUntil = Math.max(p.player.replay.clippedUntil, end);
            pending.remove(p.player.uuid, p);
            fr = ReplayRecorder.Frames.join(p.parts, end);
            for (int i = 0; i < p.flags.size(); i++) {
                AlertManager.Flag f = p.flags.get(i);
                int at = (int) Math.max(0, Math.min(fr.n - 1, p.markTicks.get(i)[0] - fr.first - 1));
                marks.add(new Mark(at, f.check(), f.type(), f.details(), f.vl()));
            }
        }
        try {
            if (fr.n < 2) return;
            long start = fr.time[0], stop = fr.time[fr.n - 1];
            // named after what it shows most likely (a flight is Fly, not the AirJump or TinyMove it also set off)
            Map<String, int[]> kinds = new LinkedHashMap<>();
            for (Mark mk : marks) kinds.computeIfAbsent(mk.check() + "|" + mk.type(), k -> new int[1])[0]++;
            String[] main = dev.relaxedac.bukkit.alert.MainKind.pick(kinds).split("\\|", 2);
            String label = clean(main[0]) + "-" + clean(main.length > 1 ? main[1] : "");
            Path folder = dir.resolve(p.player.uuid.toString());
            Files.createDirectories(folder);
            Path file = folder.resolve(start + "-" + stop + "_" + label + ".rpl");
            write(file, new Clip(p.player.uuid, p.player.name, p.world, start, marks, fr, p.skin, p.skinSignature, others(p, fr)));
            long size = Files.size(file);
            synchronized (saved) {
                saved.addLast(new Saved(file, start, size));
                savedBytes += size;
            }
            prune();
        } catch (Throwable t) {
            plugin.getLogger().warning("Replay of " + p.player.name + " not saved: " + t);
        }
    }

    private static String clean(String s) {
        return s == null || s.isEmpty() ? "x" : s.replaceAll("[^A-Za-z0-9]", "");
    }

    private static void write(Path file, Clip c) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream os = Files.newOutputStream(tmp);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(os)))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(c.uuid().toString());
            out.writeUTF(c.name());
            out.writeUTF(c.world());
            out.writeLong(c.start());
            out.writeInt(c.marks().size());
            for (Mark m : c.marks()) {
                out.writeInt(m.frame());
                out.writeUTF(m.check());
                out.writeUTF(m.type());
                out.writeUTF(m.details().length() > 300 ? m.details().substring(0, 300) : m.details());
                out.writeDouble(m.vl());
            }
            ReplayRecorder.Frames f = c.frames();
            List<String> palette = new ArrayList<>();
            Map<String, Integer> index = new HashMap<>();
            for (int i = 0; i < f.n; i++) index.computeIfAbsent(f.held[i] == null ? "minecraft:air" : f.held[i], k -> {
                palette.add(k);
                return palette.size() - 1;
            });
            out.writeInt(palette.size());
            for (String s : palette) out.writeUTF(s);
            out.writeInt(f.n);
            double ox = f.x[0], oy = f.y[0], oz = f.z[0];
            out.writeDouble(ox);
            out.writeDouble(oy);
            out.writeDouble(oz);
            for (int i = 0; i < f.n; i++) {
                // offsets from the first frame as floats: exact to well under a millimetre within a clip
                out.writeFloat((float) (f.x[i] - ox));
                out.writeFloat((float) (f.y[i] - oy));
                out.writeFloat((float) (f.z[i] - oz));
                out.writeFloat(f.yaw[i]);
                out.writeFloat(f.pitch[i]);
                out.writeShort(f.bits[i]);
                out.writeShort(index.get(f.held[i] == null ? "minecraft:air" : f.held[i]));
                out.writeInt((int) Math.min(Integer.MAX_VALUE, f.time[i] - c.start()));
            }
            out.writeInt(f.events.size());
            for (ReplayRecorder.Event e : f.events) {
                out.writeInt(e.frame());
                out.writeByte(e.kind());
                out.writeInt(e.x());
                out.writeInt(e.y());
                out.writeInt(e.z());
                out.writeUTF(e.now());
                out.writeUTF(e.before());
            }
            // v3: skin, and what was worn (off hand, head, chest, legs, feet) as a palette with an index per frame
            out.writeUTF(c.skin() == null ? "" : c.skin());
            out.writeUTF(c.skinSignature() == null ? "" : c.skinSignature());
            List<String[]> gear = new ArrayList<>();
            Map<String, Integer> gearIndex = new HashMap<>();
            short[] gearOf = new short[f.n];
            for (int i = 0; i < f.n; i++) {
                String[] g = f.equip[i] == null ? NO_GEAR : f.equip[i];
                String key = String.join("|", g);
                Integer at = gearIndex.get(key);
                if (at == null) {
                    at = gear.size();
                    gear.add(g);
                    gearIndex.put(key, at);
                }
                gearOf[i] = (short) (int) at;
            }
            out.writeInt(gear.size());
            for (String[] g : gear) for (int k = 0; k < 5; k++) out.writeUTF(k < g.length ? g[k] : "minecraft:air");
            for (int i = 0; i < f.n; i++) out.writeShort(gearOf[i]);
            out.writeInt(c.others().size());
            for (Other o : c.others()) {
                out.writeUTF(o.uuid().toString());
                out.writeUTF(o.name());
                out.writeUTF(o.skin());
                out.writeUTF(o.skinSignature());
                writeFrames(out, o.frames(), c.start());
            }
        }
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    public static Clip read(Path file) throws IOException {
        try (InputStream is = Files.newInputStream(file);
             DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(is)))) {
            if (in.readInt() != MAGIC) throw new IOException("not a replay");
            int version = in.readInt();
            if (version < 1 || version > VERSION) throw new IOException("replay version " + version);
            UUID uuid = UUID.fromString(in.readUTF());
            String name = in.readUTF(), world = in.readUTF();
            long start = in.readLong();
            int nm = in.readInt();
            List<Mark> marks = new ArrayList<>(nm);
            for (int i = 0; i < nm; i++) marks.add(new Mark(in.readInt(), in.readUTF(), in.readUTF(), in.readUTF(), in.readDouble()));
            int np = in.readInt();
            String[] palette = new String[np];
            for (int i = 0; i < np; i++) palette[i] = in.readUTF();
            int n = in.readInt();
            double ox = in.readDouble(), oy = in.readDouble(), oz = in.readDouble();
            ReplayRecorder.Frames f = new ReplayRecorder.Frames(n, 0);
            for (int i = 0; i < n; i++) {
                f.x[i] = ox + in.readFloat();
                f.y[i] = oy + in.readFloat();
                f.z[i] = oz + in.readFloat();
                f.yaw[i] = in.readFloat();
                f.pitch[i] = in.readFloat();
                f.bits[i] = in.readShort();
                int h = in.readShort();
                f.held[i] = h >= 0 && h < np ? palette[h] : "minecraft:air";
                f.time[i] = start + in.readInt();
            }
            if (version >= 2) {
                int ne = in.readInt();
                for (int i = 0; i < ne; i++) {
                    f.events.add(new ReplayRecorder.Event(in.readInt(), in.readByte(), in.readInt(), in.readInt(), in.readInt(), in.readUTF(), in.readUTF()));
                }
            }
            String skin = "", sig = "";
            if (version >= 3) {
                skin = in.readUTF();
                sig = in.readUTF();
                int ng = in.readInt();
                String[][] gear = new String[ng][];
                for (int g = 0; g < ng; g++) {
                    gear[g] = new String[5];
                    for (int k = 0; k < 5; k++) gear[g][k] = in.readUTF();
                }
                for (int i = 0; i < n; i++) {
                    int g = in.readShort();
                    f.equip[i] = g >= 0 && g < ng ? gear[g] : null;
                }
            }
            List<Other> others = new ArrayList<>();
            if (version >= 3) {
                int no = in.readInt();
                for (int i = 0; i < no; i++) {
                    UUID ou = UUID.fromString(in.readUTF());
                    String on = in.readUTF(), os = in.readUTF(), osig = in.readUTF();
                    others.add(new Other(ou, on, os, osig, readFrames(in, start)));
                }
            }
            return new Clip(uuid, name, world, start, marks, f, skin, sig, others);
        }
    }

    /** The clips of one player, newest first. */
    public List<Entry> list(UUID uuid) {
        Path folder = dir.resolve(uuid.toString());
        List<Entry> out = new ArrayList<>();
        if (!Files.isDirectory(folder)) return out;
        try (Stream<Path> s = Files.list(folder)) {
            s.filter(p -> p.getFileName().toString().endsWith(".rpl")).forEach(p -> {
                String n = p.getFileName().toString();
                int us = n.indexOf('_');
                try {
                    long[] t = span(n);
                    out.add(new Entry(p, t[0], us < 0 ? "" : n.substring(us + 1, n.length() - 4), Files.size(p), t[1]));
                } catch (NumberFormatException | IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
        out.sort(Comparator.comparingLong(Entry::time).reversed());
        return out;
    }

    /**
     * Of {@code clips}, the one that shows the moment {@code time}: it runs from its start (seconds-before ahead of
     * its first flag) to its end; of two that both show it, the one whose first flag is nearest. Null when none does.
     */
    public Entry clipFor(List<Entry> clips, long time) {
        Entry best = null;
        long bestD = Long.MAX_VALUE;
        for (Entry e : clips) {
            if (time < e.time() - 500 || time > e.end() + 1000) continue;
            long d = Math.abs(time - (e.time() + before * 1000L));
            if (d < bestD) {
                best = e;
                bestD = d;
            }
        }
        return best;
    }

    /** How many seconds a clip starts ahead of its flag. */
    public int secondsBefore() { return before; }

    /** The clip that shows the moment {@code time} (a flag), or null. */
    public Entry find(UUID uuid, long time) {
        return clipFor(list(uuid), time);
    }

    /** Disk use of all clips (bytes) and how many there are. */
    public long[] usage() {
        synchronized (saved) {
            return new long[]{savedBytes, saved.size()};
        }
    }

    /** Reads what is on disk once (start, reload), then deletes what is over the limits. */
    private void index() {
        List<Saved> all = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.walk(dir, 2)) {
                s.filter(p -> p.getFileName().toString().endsWith(".rpl")).forEach(p -> {
                    try {
                        String n = p.getFileName().toString();
                        all.add(new Saved(p, span(n)[0], Files.size(p)));
                    } catch (NumberFormatException | IOException ignored) {
                    }
                });
            } catch (IOException ignored) {
            }
        }
        all.sort(Comparator.comparingLong(Saved::time));
        synchronized (saved) {
            saved.clear();
            savedBytes = 0;
            for (Saved s : all) {
                saved.addLast(s);
                savedBytes += s.bytes();
            }
        }
        prune();
    }

    private void prune() {
        long oldest = System.currentTimeMillis() - keepDays * 86_400_000L;
        List<Path> delete = new ArrayList<>();
        synchronized (saved) {
            while (!saved.isEmpty() && (savedBytes > maxBytes || saved.peekFirst().time() < oldest)) {
                Saved s = saved.pollFirst();
                savedBytes -= s.bytes();
                delete.add(s.file());
            }
        }
        for (Path p : delete) {
            try {
                Files.deleteIfExists(p);
                Path parent = p.getParent();
                try (Stream<Path> s = Files.list(parent)) {
                    if (s.findAny().isEmpty()) Files.delete(parent);
                }
            } catch (IOException ignored) {
            }
        }
    }

    /** Runs {@code task} on the replay thread (file reads for playback). */
    public void async(Runnable task) { thread.execute(task); }

    public void shutdown() {
        thread.shutdown();
        try {
            thread.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static String ago(long time) {
        long s = Math.max(0, (System.currentTimeMillis() - time) / 1000);
        if (s < 120) return s + " s ago";
        if (s < 7200) return s / 60 + " min ago";
        if (s < 172_800) return s / 3600 + " h ago";
        return String.format(Locale.ROOT, "%d days ago", s / 86400);
    }
}
