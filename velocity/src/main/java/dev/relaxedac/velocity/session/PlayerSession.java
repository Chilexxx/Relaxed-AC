package dev.relaxedac.velocity.session;

import java.util.ArrayDeque;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Proxy-side state for one online player. Fields are safe to read from any thread. */
public final class PlayerSession {
    private final UUID uuid;
    private volatile String brand;
    private volatile long lastAlertAt;
    private volatile String lastAlertZone = "";
    private volatile long lastHopAlertAt;
    private volatile String previousServer = "";
    private final Set<String> flags = ConcurrentHashMap.newKeySet();
    private final ArrayDeque<Long> switches = new ArrayDeque<>();

    PlayerSession(UUID uuid) {
        this.uuid = uuid;
    }

    public UUID uuid() {
        return uuid;
    }

    public String brand() {
        return brand;
    }

    public void brand(String brand) {
        this.brand = brand;
    }

    public long lastAlertAt() {
        return lastAlertAt;
    }

    public String lastAlertZone() {
        return lastAlertZone;
    }

    public void markAlert(String zone, long time) {
        this.lastAlertZone = zone == null ? "" : zone;
        this.lastAlertAt = time;
    }

    /** The server the player was on before the current one ("" on the first). */
    public String previousServer() {
        return previousServer;
    }

    public void previousServer(String server) {
        this.previousServer = server == null ? "" : server;
    }

    public long lastHopAlertAt() {
        return lastHopAlertAt;
    }

    public void lastHopAlertAt(long time) {
        this.lastHopAlertAt = time;
    }

    /** Returns true the first time a flag key is set this session (to alert only once per thing). */
    public boolean flagOnce(String key) {
        return flags.add(key);
    }

    /** Records a server switch and returns how many switches happened within the window. */
    public int recordSwitch(long now, long windowMillis) {
        synchronized (switches) {
            switches.addLast(now);
            while (!switches.isEmpty() && now - switches.peekFirst() > windowMillis) switches.pollFirst();
            while (switches.size() > 64) switches.pollFirst();
            return switches.size();
        }
    }
}
