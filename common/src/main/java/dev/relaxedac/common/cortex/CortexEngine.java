package dev.relaxedac.common.cortex;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Shared Cortex state: configuration, population baselines and the combiner model. One instance per
 * server. Thread-safe: any number of {@link PlayerCortex} instances on different threads may use it.
 *
 * <p>Persistence ({@link #saveState}, {@link #loadState}, {@link #saveProfile}, {@link #loadProfile})
 * does blocking file IO — call it from an async thread, never from a tick or Netty thread.
 */
public final class CortexEngine {
    private static final int STATE_MAGIC = 0x52435845; // "RCXE"
    private static final int STATE_VERSION = 1;

    private volatile CortexConfig config;
    private final PopulationBaselines baselines = new PopulationBaselines();
    private final CortexModel model = new CortexModel();
    private final long seed;
    private final LongSupplier wallClock;

    public CortexEngine(CortexConfig config) {
        this(config, System.nanoTime() ^ 0x5DEECE66DL, System::currentTimeMillis);
    }

    /**
     * @param seed      seed for the x-ray alternative-location sampler (per player and session it is mixed
     *                  with the UUID and session index, so results are reproducible)
     * @param wallClock wall-clock millis (findings, cooldowns, activity); injectable for tests
     */
    public CortexEngine(CortexConfig config, long seed, LongSupplier wallClock) {
        this.config = Objects.requireNonNull(config).copy();
        this.seed = seed;
        this.wallClock = wallClock;
    }

    public CortexConfig config() {
        return config;
    }

    /** Swaps in a copy of a new configuration; players pick it up on their next event. */
    public void reload(CortexConfig newConfig) {
        this.config = Objects.requireNonNull(newConfig).copy();
    }

    public PopulationBaselines baselines() {
        return baselines;
    }

    public CortexModel model() {
        return model;
    }

    public long seed() {
        return seed;
    }

    public long wallMillis() {
        return wallClock.getAsLong();
    }

    /** New per-player analyser with an empty profile. */
    public PlayerCortex newPlayer(UUID player) {
        return new PlayerCortex(this, new PlayerProfile(player));
    }

    /** New per-player analyser continuing a stored profile (see {@link #loadProfile}). */
    public PlayerCortex newPlayer(PlayerProfile profile) {
        return new PlayerCortex(this, profile.copy());
    }

    /**
     * Staff verdict for a player who is not online (or whose live {@link PlayerCortex} is not at hand).
     * Trains the model on the profile's stored evidence and updates the profile (caller persists it).
     * For online players prefer {@link PlayerCortex#verdict(boolean)}.
     */
    public void verdict(PlayerProfile profile, boolean cheating) {
        PlayerCortex tmp = new PlayerCortex(this, profile);
        tmp.verdict(cheating);
    }

    // ------------------------------------------------------------------ persistence (blocking IO)

    /** Writes baselines and model weights. Blocking; call from an async thread. */
    public void saveState(Path file) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
        DataOutputStream out = new DataOutputStream(bos);
        out.writeInt(STATE_MAGIC);
        out.writeInt(STATE_VERSION);
        baselines.write(out);
        model.write(out);
        out.flush();
        writeAtomically(file, bos.toByteArray());
    }

    /** Loads baselines and model weights if the file exists. Blocking; call from an async thread. */
    public boolean loadState(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return false;
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(Files.readAllBytes(file)));
        if (in.readInt() != STATE_MAGIC) throw new IOException("not a Cortex state file: " + file);
        int v = in.readInt();
        if (v != STATE_VERSION) throw new IOException("unsupported Cortex state version " + v);
        baselines.read(in);
        model.read(in);
        return true;
    }

    /** Writes {@code <dir>/<uuid>.cortex}. Pass a detached copy ({@link PlayerCortex#exportProfile()}). */
    public static void saveProfile(Path dir, PlayerProfile profile) throws IOException {
        Files.createDirectories(dir);
        writeAtomically(dir.resolve(profile.player() + ".cortex"), profile.toBytes());
    }

    /** Reads {@code <dir>/<uuid>.cortex}, or returns an empty profile if none exists. */
    public static PlayerProfile loadProfile(Path dir, UUID player) throws IOException {
        Path f = dir.resolve(player + ".cortex");
        if (!Files.isRegularFile(f)) return new PlayerProfile(player);
        PlayerProfile p = PlayerProfile.fromBytes(Files.readAllBytes(f));
        if (!p.player().equals(player)) throw new IOException("profile file " + f + " belongs to " + p.player());
        return p;
    }

    private static void writeAtomically(Path file, byte[] data) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, data);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
