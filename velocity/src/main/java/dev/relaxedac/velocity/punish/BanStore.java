package dev.relaxedac.velocity.punish;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.relaxedac.velocity.util.Files2;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Network bans, persisted to {@code bans.json}. Expired bans are dropped lazily and on prune. */
public final class BanStore {
    private final Path file;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, Ban> bans = new ConcurrentHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean();

    public BanStore(Path file, Logger logger) {
        this.file = file;
        this.logger = logger;
    }

    public Optional<Ban> active(UUID uuid, long now) {
        Ban b = bans.get(uuid);
        if (b == null) return Optional.empty();
        if (b.expired(now)) {
            if (bans.remove(uuid, b)) dirty.set(true);
            return Optional.empty();
        }
        return Optional.of(b);
    }

    public void put(Ban ban) {
        bans.put(ban.uuid(), ban);
        dirty.set(true);
    }

    public Optional<Ban> remove(UUID uuid) {
        Ban b = bans.remove(uuid);
        if (b != null) dirty.set(true);
        return Optional.ofNullable(b);
    }

    public Optional<Ban> findByName(String name) {
        return bans.values().stream().filter(b -> b.name().equalsIgnoreCase(name)).findFirst();
    }

    public List<Ban> all() {
        List<Ban> out = new ArrayList<>(bans.values());
        out.sort(Comparator.comparingLong(Ban::time).reversed());
        return out;
    }

    public int size() {
        return bans.size();
    }

    public void prune(long now) {
        if (bans.values().removeIf(b -> b.expired(now))) dirty.set(true);
    }

    public synchronized void load() {
        bans.clear();
        if (!Files.exists(file)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray arr = root.getAsJsonArray("bans");
            int bad = 0;
            if (arr != null) {
                for (JsonElement el : arr) {
                    try {
                        JsonObject o = el.getAsJsonObject();
                        Ban b = new Ban(str(o, "id"), UUID.fromString(o.get("uuid").getAsString()), str(o, "name"),
                                str(o, "reason"), num(o, "until"), str(o, "by"), num(o, "time"));
                        bans.put(b.uuid(), b);
                    } catch (RuntimeException e) {
                        bad++;
                    }
                }
            }
            if (bad > 0) logger.warn("Skipped {} unreadable entries in {}", bad, file.getFileName());
        } catch (IOException | RuntimeException e) {
            try {
                Path backup = Files2.quarantine(file);
                logger.error("{} is unreadable ({}); moved it to {} and starting with no bans.", file.getFileName(), e,
                        backup.getFileName());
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
        JsonObject root = new JsonObject();
        root.addProperty("format", 1);
        JsonArray arr = new JsonArray();
        for (Ban b : all()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", b.id());
            o.addProperty("uuid", b.uuid().toString());
            o.addProperty("name", b.name());
            o.addProperty("reason", b.reason());
            o.addProperty("until", b.until());
            o.addProperty("by", b.by());
            o.addProperty("time", b.time());
            arr.add(o);
        }
        root.add("bans", arr);
        try {
            Files2.writeAtomic(file, root.toString());
        } catch (IOException e) {
            dirty.set(true);
            logger.warn("Could not save {}: {}", file.getFileName(), e.toString());
        }
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private static long num(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? 0 : e.getAsLong();
    }
}
