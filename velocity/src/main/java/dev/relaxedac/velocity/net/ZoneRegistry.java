package dev.relaxedac.velocity.net;

import dev.relaxedac.common.net.NetMessage;
import dev.relaxedac.velocity.util.Text;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Remembers which backend servers ("zones") run Relaxed AC, learnt from their Hello messages. */
public final class ZoneRegistry {

    public record Zone(String name, String platform, String version, String minecraftVersion, long helloAt) {
    }

    private final ConcurrentHashMap<String, Zone> zones = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastMessage = new ConcurrentHashMap<>();

    public Zone hello(String server, NetMessage.Hello hello) {
        Zone z = new Zone(server, Text.token(hello.platform(), 32), Text.token(hello.version(), 32),
                Text.token(hello.minecraftVersion(), 32), System.currentTimeMillis());
        zones.put(server, z);
        return z;
    }

    public void seen(String server) {
        lastMessage.put(server, System.currentTimeMillis());
    }

    public Optional<Zone> zone(String server) {
        return Optional.ofNullable(zones.get(server));
    }

    public Optional<Long> lastMessage(String server) {
        return Optional.ofNullable(lastMessage.get(server));
    }

    public java.util.Collection<Zone> all() {
        return zones.values();
    }
}
