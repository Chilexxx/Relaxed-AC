package dev.relaxedac.velocity.session;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import dev.relaxedac.velocity.platform.BedrockDetector;
import dev.relaxedac.velocity.util.Priority;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Tracks a {@link PlayerSession} per online player; dropped on disconnect. */
public final class SessionManager {
    private final ProxyServer proxy;
    private final BedrockDetector bedrock;
    private final ConcurrentHashMap<UUID, PlayerSession> sessions = new ConcurrentHashMap<>();

    public SessionManager(ProxyServer proxy, BedrockDetector bedrock) {
        this.proxy = proxy;
        this.bedrock = bedrock;
    }

    /** Session of a player who is connected (events carrying a Player object). */
    public PlayerSession of(Player player) {
        return sessions.computeIfAbsent(player.getUniqueId(), PlayerSession::new);
    }

    /** Session of a player only if one exists (never creates entries for offline players). */
    public Optional<PlayerSession> peek(UUID uuid) {
        return Optional.ofNullable(sessions.get(uuid));
    }

    @Subscribe(priority = Priority.LAST)
    public void onDisconnect(DisconnectEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        sessions.remove(id);
        bedrock.forget(id);
    }

    /** Removes sessions whose player is gone (in case a disconnect raced with a late event). */
    public void cleanup() {
        sessions.keySet().removeIf(id -> proxy.getPlayer(id).isEmpty());
        bedrock.sweep();
    }
}
