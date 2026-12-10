package dev.relaxedac.common.net;

import java.util.Map;
import java.util.UUID;

/**
 * Messages exchanged between backend servers ("zones") and the Velocity proxy over the
 * {@code relaxedac:net} plugin channel. Every message is HMAC-signed with the shared network
 * secret (see {@link NetCodec}), so a client cannot forge them.
 */
public sealed interface NetMessage {

    byte id();

    /** Backend → proxy: a check flagged. The proxy relays it to staff in every other zone. */
    record Alert(UUID player, String name, String server, String check, String type, String category,
                 double vl, int count, String details, boolean bedrock, int ping, long time,
                 boolean punished) implements NetMessage {
        public byte id() { return 1; }
    }

    /**
     * Backend → proxy (on quit / server switch / every minute): the player's accumulated
     * profile, so violations follow the player across zones.
     */
    record ProfileSync(UUID player, String name, String server, double suspicion, Map<String, Double> checkVl,
                       double xrayChiSquare, int xrayTrials, double combatScore, boolean bedrock,
                       long time) implements NetMessage {
        public byte id() { return 2; }
    }

    /** Proxy → backend (when a player joins a zone): previously accumulated profile. */
    record ProfileLoad(UUID player, String name, String fromServer, double suspicion, Map<String, Double> checkVl,
                       double xrayChiSquare, int xrayTrials, double combatScore, boolean bedrock,
                       String clientBrand, int protocolVersion, long time) implements NetMessage {
        public byte id() { return 3; }
    }

    /** Backend → proxy: run a network-wide punishment (kick from network / network ban). */
    record Punish(UUID player, String name, String server, String action, String reason,
                  long durationMillis) implements NetMessage {
        public byte id() { return 4; }
    }

    /** Proxy → backend: tells the backend its network name; sent with the first ProfileLoad. */
    record Identity(String serverName, String proxyVersion) implements NetMessage {
        public byte id() { return 5; }
    }

    /**
     * Heuristic calibration ("what normal play looks like"): zone → proxy with the zone's own table,
     * proxy → every zone with the table merged over the whole network. {@code data} is compressed.
     */
    record Baselines(String server, byte[] data) implements NetMessage {
        public byte id() { return 7; }
    }

    /** Backend → proxy handshake so the proxy knows the zone runs Relaxed AC and which platform. */
    record Hello(String platform, String version, String minecraftVersion) implements NetMessage {
        public byte id() { return 6; }
    }
}
