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
 * Replays of flags: when a player gets an alert, the seconds before it (and a few after) are taken from its
 * {@link ReplayRecorder} and written to {@code plugins/RelaxedAC/replays/<uuid>/<time>_<check>.rpl} (gzip, about
 * 5 KB). Flags close together go into one clip. The folder is kept under {@code replay.max-mb} and
 * {@code replay.keep-days}: the oldest clips are deleted first. Everything here runs on one background thread.
 */
public final class ReplayStore {
    private static final int MAGIC = 0x52414352; // "RACR"
    private static final int VERSION = 2;

    private final RelaxedAC plugin;
    private final Path dir;
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "RelaxedAC-replay");
        t.setDaemon(true);
        return t;
    });
    /** A clip that is waiting for its seconds after the flag. */
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastClip = new ConcurrentHashMap<>();
    /** Every saved clip, oldest first (for the size and age limits). */
    private final Deque<Saved> saved = new ArrayDeque<>();
    private long savedBytes;

    private volatile boolean enabled = true;
    private volatile int before = 15, after = 3, cooldown = 10, keepDays = 14;
    private volatile long maxBytes = 50L * 1024 * 1024;

    public record Mark(int frame, String check, String type, String details, double vl) {
    }

    /** One saved clip, as listed: {@code index} 1 = the newest. */
    public record Entry(Path file, long time, String label, long bytes) {
    }

    /** A clip read back for playback. */
    public record Clip(UUID uuid, String name, String world, long start, List<Mark> marks, ReplayRecorder.Frames frames) {
    }

    private record Saved(Path file, long time, long bytes) {
    }

    private static final class Pending {
        final RacPlayer player;
        final String world;
        final long fromTick;
        final List<long[]> markTicks = new ArrayList<>();
        final List<AlertManager.Flag> flags = new ArrayList<>();

        Pending(RacPlayer player, String world, long fromTick) {
            this.player = player;
            this.world = world;
            this.fromTick = fromTick;
        }
    }

    public ReplayStore(RelaxedAC plugin) {
        this.plugin = plugin;
        this.dir = plugin.getDataFolder().toPath().resolve("replays");
    }

    public void load(FileConfiguration c) {
        enabled = c.getBoolean("replay.enabled", true);
        before = Math.max(1, Math.min(25, c.getInt("replay.seconds-before", 15)));
        after = Math.max(0, Math.min(5, c.getInt("replay.seconds-after", 3)));
        cooldown = Math.max(0, c.getInt("replay.seconds-between-clips", 10));
        keepDays = Math.max(1, c.getInt("replay.keep-days", 14));
        maxBytes = Math.max(1, c.getLong("replay.max-mb", 50)) * 1024 * 1024;
        thread.execute(this::index);
    }

    /** Whether players' ticks are recorded at all (replay.enabled). */
    public boolean recording() { return enabled; }

    /** An alert that staff see: starts a clip (or joins the one being made for this player). Any thread. */
    public void onFlag(AlertManager.Flag f) {
        if (!enabled) return;
        RacPlayer rp = plugin.player(f.uuid());
        if (rp == null || !f.place().known()) return;
        long now = rp.replay.total();
        Pending p = pending.get(f.uuid());
        if (p != null) {
            synchronized (p) {
                p.markTicks.add(new long[]{now});
                p.flags.add(f);
            }
            return;
        }
        Long last = lastClip.get(f.uuid());
        if (last != null && f.time() - last < cooldown * 1000L) return;
        Pending np = new Pending(rp, f.place().world(), Math.max(0, now - before * 20L));
        np.markTicks.add(new long[]{now});
        np.flags.add(f);
        if (pending.putIfAbsent(f.uuid(), np) != null) {
            onFlag(f);
            return;
        }
        lastClip.put(f.uuid(), f.time());
        thread.schedule(() -> finish(np), after * 1000L + 50, TimeUnit.MILLISECONDS);
    }

    private void finish(Pending p) {
        pending.remove(p.player.uuid);
        try {
            ReplayRecorder.Frames fr = p.player.replay.copySince(p.fromTick);
            if (fr.n < 2) return;
            List<Mark> marks = new ArrayList<>();
            synchronized (p) {
                for (int i = 0; i < p.flags.size(); i++) {
                    AlertManager.Flag f = p.flags.get(i);
                    int at = (int) Math.max(0, Math.min(fr.n - 1, p.markTicks.get(i)[0] - fr.first - 1));
                    marks.add(new Mark(at, f.check(), f.type(), f.details(), f.vl()));
                }
            }
            long start = fr.time[0];
            Mark first = marks.get(0);
            String label = clean(first.check()) + "-" + clean(first.type());
            Path folder = dir.resolve(p.player.uuid.toString());
            Files.createDirectories(folder);
            Path file = folder.resolve(start + "_" + label + ".rpl");
            write(file, new Clip(p.player.uuid, p.player.name, p.world, start, marks, fr));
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
            return new Clip(uuid, name, world, start, marks, f);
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
                    long t = Long.parseLong(n.substring(0, us < 0 ? n.length() - 4 : us));
                    out.add(new Entry(p, t, us < 0 ? "" : n.substring(us + 1, n.length() - 4), Files.size(p)));
                } catch (NumberFormatException | IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
        out.sort(Comparator.comparingLong(Entry::time).reversed());
        return out;
    }

    /** The clip that shows the moment {@code time} (a flag), or null. */
    public Entry find(UUID uuid, long time) {
        Entry best = null;
        for (Entry e : list(uuid)) {
            // a clip starts up to seconds-before (max 25) ahead of its first flag and runs 30 s at most
            if (e.time() <= time + 1000 && time - e.time() <= 30_000 && (best == null || e.time() > best.time())) best = e;
        }
        return best;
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
                        int us = n.indexOf('_');
                        all.add(new Saved(p, Long.parseLong(n.substring(0, us < 0 ? n.length() - 4 : us)), Files.size(p)));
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
