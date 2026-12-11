package dev.relaxedac.velocity.profile;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.util.Files2;
import dev.relaxedac.velocity.util.Text;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cross-zone violation memory: the latest {@link NetMessage.ProfileSync} per player, decayed by a
 * real-time half-life and persisted to {@code profiles.json}.
 */
public final class ProfileStore {
    private static final int MAX_CHECKS = 128;
    private static final int FORMAT = 1;

    private final Path file;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, StoredProfile> profiles = new ConcurrentHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private volatile long lastSave;

    public ProfileStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    /** Stores a zone's sync. {@code zone} is the authenticated sender. Out-of-order syncs are ignored. */
    public boolean accept(String zone, NetMessage.ProfileSync sync, boolean bedrock, String brand, int protocol) {
        long now = System.currentTimeMillis();
        StoredProfile[] result = new StoredProfile[1];
        profiles.compute(sync.player(), (id, old) -> {
            // Ordered by the sender's clock only against that same sender: zones' clocks may disagree, and a
            // player who moved on is described by their new zone whatever its clock says.
            if (old != null && zone.equals(old.server()) && sync.time() < old.sourceTime()) return old;
            String b = brand != null && !brand.isEmpty() ? brand : old != null ? old.brand() : "";
            int p = protocol > 0 ? protocol : old != null ? old.protocol() : 0;
            StoredProfile sp = new StoredProfile(id, Text.name(sync.name()), zone, positive(sync.suspicion()),
                    sanitize(sync.checkVl()), positive(sync.xrayChiSquare()), Math.max(0, sync.xrayTrials()),
                    positive(sync.combatScore()), sync.bedrock() || bedrock || (old != null && old.bedrock()),
                    Text.clean(b, 64), p, sync.time(), now);
            result[0] = sp;
            return sp;
        });
        if (result[0] != null) dirty.set(true);
        return result[0] != null;
    }

    public Optional<StoredProfile> get(UUID id, long now, long halfLifeMillis) {
        StoredProfile p = profiles.get(id);
        return p == null ? Optional.empty() : Optional.of(p.decayed(now, halfLifeMillis));
    }

    public Optional<StoredProfile> findByName(String name) {
        return profiles.values().stream()
                .filter(p -> p.name().equalsIgnoreCase(name))
                .max(Comparator.comparingLong(StoredProfile::updatedAt));
    }

    public List<String> names() {
        return profiles.values().stream().map(StoredProfile::name).toList();
    }

    public int size() {
        return profiles.size();
    }

    /** Forgets profiles not updated within {@code expireMillis}. */
    public void prune(long now, long expireMillis) {
        if (profiles.values().removeIf(p -> now - p.updatedAt() > expireMillis)) dirty.set(true);
    }

    /** Epoch millis of the last save, or 0 if never saved since start. */
    public long lastSave() {
        return lastSave;
    }

    // ------------------------------------------------------------------ persistence

    public synchronized void load() {
        profiles.clear();
        if (!Files.exists(file)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray arr = root.getAsJsonArray("profiles");
            int bad = 0;
            if (arr != null) {
                for (JsonElement el : arr) {
                    try {
                        StoredProfile p = fromJson(el.getAsJsonObject());
                        profiles.put(p.uuid(), p);
                    } catch (RuntimeException e) {
                        bad++;
                    }
                }
            }
            if (bad > 0) logger.warn("Skipped {} unreadable entries in {}", bad, file.getFileName());
        } catch (IOException | RuntimeException e) {
            try {
                Path backup = Files2.quarantine(file);
                logger.error("{} is unreadable ({}); moved it to {} and starting empty.", file.getFileName(), e, backup.getFileName());
            } catch (IOException io) {
                logger.error("{} is unreadable: {}", file.getFileName(), e.toString());
            }
        }
    }

    public void saveIfDirty() {
        if (dirty.get()) save();
    }

    public synchronized void save() {
        dirty.set(false);
        lastSave = System.currentTimeMillis();
        JsonObject root = new JsonObject();
        root.addProperty("format", FORMAT);
        root.addProperty("saved", lastSave);
        JsonArray arr = new JsonArray();
        for (StoredProfile p : new ArrayList<>(profiles.values())) arr.add(toJson(p));
        root.add("profiles", arr);
        try {
            Files2.writeAtomic(file, root.toString());
        } catch (IOException e) {
            dirty.set(true);
            logger.warn("Could not save {}: {}", file.getFileName(), e.toString());
        }
    }

    private static JsonObject toJson(StoredProfile p) {
        JsonObject o = new JsonObject();
        o.addProperty("uuid", p.uuid().toString());
        o.addProperty("name", p.name());
        o.addProperty("server", p.server());
        o.addProperty("suspicion", p.suspicion());
        JsonObject vls = new JsonObject();
        p.checkVl().forEach(vls::addProperty);
        o.add("checkVl", vls);
        o.addProperty("xrayChiSquare", p.xrayChiSquare());
        o.addProperty("xrayTrials", p.xrayTrials());
        o.addProperty("combatScore", p.combatScore());
        o.addProperty("bedrock", p.bedrock());
        o.addProperty("brand", p.brand());
        o.addProperty("protocol", p.protocol());
        o.addProperty("sourceTime", p.sourceTime());
        o.addProperty("updatedAt", p.updatedAt());
        return o;
    }

    private static StoredProfile fromJson(JsonObject o) {
        Map<String, Double> vls = new LinkedHashMap<>();
        JsonObject v = o.has("checkVl") && o.get("checkVl").isJsonObject() ? o.getAsJsonObject("checkVl") : new JsonObject();
        for (Map.Entry<String, JsonElement> e : v.entrySet()) vls.put(e.getKey(), e.getValue().getAsDouble());
        return new StoredProfile(UUID.fromString(o.get("uuid").getAsString()), Text.name(str(o, "name")), str(o, "server"),
                positive(num(o, "suspicion")), sanitize(vls), positive(num(o, "xrayChiSquare")),
                (int) Math.max(0, num(o, "xrayTrials")), positive(num(o, "combatScore")),
                o.has("bedrock") && o.get("bedrock").getAsBoolean(), Text.clean(str(o, "brand"), 64),
                (int) num(o, "protocol"), (long) num(o, "sourceTime"), (long) num(o, "updatedAt"));
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private static double num(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? 0 : e.getAsDouble();
    }

    // ------------------------------------------------------------------ sanitising

    private static double positive(double v) {
        return Double.isFinite(v) && v > 0 ? Math.min(v, 1e9) : 0;
    }

    /** Keeps finite positive VLs with sane names, at most {@link #MAX_CHECKS} (highest first). */
    static Map<String, Double> sanitize(Map<String, Double> in) {
        if (in == null || in.isEmpty()) return Map.of();
        Map<String, Double> out = new LinkedHashMap<>();
        in.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null && Double.isFinite(e.getValue()) && e.getValue() > 0)
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(MAX_CHECKS)
                .forEach(e -> {
                    String k = Text.token(e.getKey(), 48);
                    if (!k.isEmpty()) out.merge(k, Math.min(e.getValue(), 1e9), Math::max);
                });
        return out;
    }
}
