package dev.relaxedac.common.net;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/**
 * Binary codec for {@link NetMessage}. Layout:
 * <pre>
 *  'R' 'A' version(1) type(1) timestamp(8) payload... hmac-sha256(32)
 * </pre>
 * The HMAC covers everything before it. Messages older than {@link #MAX_AGE_MILLIS}
 * are rejected to stop replay of captured packets.
 */
public final class NetCodec {
    public static final int PROTOCOL = 1;
    public static final long MAX_AGE_MILLIS = 120_000;
    private static final int MAC_LEN = 32;

    private final byte[] key;

    public NetCodec(String secret) {
        if (secret == null || secret.length() < 16) {
            throw new IllegalArgumentException("Network secret must be at least 16 characters");
        }
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    public static String generateSecret() {
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    public byte[] encode(NetMessage msg) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
            DataOutputStream out = new DataOutputStream(bos);
            out.writeByte('R');
            out.writeByte('A');
            out.writeByte(PROTOCOL);
            out.writeByte(msg.id());
            out.writeLong(System.currentTimeMillis());
            switch (msg) {
                case NetMessage.Alert a -> {
                    uuid(out, a.player()); out.writeUTF(a.name()); out.writeUTF(a.server());
                    out.writeUTF(a.check()); out.writeUTF(a.type()); out.writeUTF(a.category());
                    out.writeDouble(a.vl()); out.writeInt(a.count()); out.writeUTF(trim(a.details()));
                    out.writeBoolean(a.bedrock()); out.writeInt(a.ping()); out.writeLong(a.time());
                    out.writeBoolean(a.punished());
                }
                case NetMessage.ProfileSync p -> {
                    uuid(out, p.player()); out.writeUTF(p.name()); out.writeUTF(p.server());
                    out.writeDouble(p.suspicion()); map(out, p.checkVl());
                    out.writeDouble(p.xrayChiSquare()); out.writeInt(p.xrayTrials());
                    out.writeDouble(p.combatScore()); out.writeBoolean(p.bedrock()); out.writeLong(p.time());
                }
                case NetMessage.ProfileLoad p -> {
                    uuid(out, p.player()); out.writeUTF(p.name()); out.writeUTF(p.fromServer());
                    out.writeDouble(p.suspicion()); map(out, p.checkVl());
                    out.writeDouble(p.xrayChiSquare()); out.writeInt(p.xrayTrials());
                    out.writeDouble(p.combatScore()); out.writeBoolean(p.bedrock());
                    out.writeUTF(p.clientBrand() == null ? "" : trim(p.clientBrand()));
                    out.writeInt(p.protocolVersion()); out.writeLong(p.time());
                }
                case NetMessage.Punish p -> {
                    uuid(out, p.player()); out.writeUTF(p.name()); out.writeUTF(p.server());
                    out.writeUTF(p.action()); out.writeUTF(trim(p.reason())); out.writeLong(p.durationMillis());
                }
                case NetMessage.Identity i -> { out.writeUTF(i.serverName()); out.writeUTF(i.proxyVersion()); }
                case NetMessage.Hello h -> { out.writeUTF(h.platform()); out.writeUTF(h.version()); out.writeUTF(h.minecraftVersion()); }
                case NetMessage.Baselines b -> {
                    out.writeUTF(b.server());
                    out.writeInt(b.data().length);
                    out.write(b.data());
                }
            }
            out.flush();
            byte[] body = bos.toByteArray();
            byte[] mac = mac(body, body.length);
            byte[] result = new byte[body.length + MAC_LEN];
            System.arraycopy(body, 0, result, 0, body.length);
            System.arraycopy(mac, 0, result, body.length, MAC_LEN);
            return result;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Decodes and authenticates a message; throws {@link SecurityException} if forged or stale. */
    public NetMessage decode(byte[] data) {
        if (data == null || data.length < 12 + MAC_LEN) throw new SecurityException("message too short");
        int bodyLen = data.length - MAC_LEN;
        byte[] expected = mac(data, bodyLen);
        byte[] actual = new byte[MAC_LEN];
        System.arraycopy(data, bodyLen, actual, 0, MAC_LEN);
        if (!MessageDigest.isEqual(expected, actual)) throw new SecurityException("bad signature");
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data, 0, bodyLen));
            if (in.readByte() != 'R' || in.readByte() != 'A') throw new SecurityException("bad magic");
            int version = in.readByte();
            if (version != PROTOCOL) throw new SecurityException("protocol mismatch: " + version);
            byte type = in.readByte();
            long sent = in.readLong();
            if (Math.abs(System.currentTimeMillis() - sent) > MAX_AGE_MILLIS) throw new SecurityException("stale message");
            return switch (type) {
                case 1 -> new NetMessage.Alert(uuid(in), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(),
                        in.readDouble(), in.readInt(), in.readUTF(), in.readBoolean(), in.readInt(), in.readLong(), in.readBoolean());
                case 2 -> new NetMessage.ProfileSync(uuid(in), in.readUTF(), in.readUTF(), in.readDouble(), map(in),
                        in.readDouble(), in.readInt(), in.readDouble(), in.readBoolean(), in.readLong());
                case 3 -> new NetMessage.ProfileLoad(uuid(in), in.readUTF(), in.readUTF(), in.readDouble(), map(in),
                        in.readDouble(), in.readInt(), in.readDouble(), in.readBoolean(), in.readUTF(), in.readInt(), in.readLong());
                case 4 -> new NetMessage.Punish(uuid(in), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF(), in.readLong());
                case 5 -> new NetMessage.Identity(in.readUTF(), in.readUTF());
                case 6 -> new NetMessage.Hello(in.readUTF(), in.readUTF(), in.readUTF());
                case 7 -> {
                    String server = in.readUTF();
                    int len = in.readInt();
                    if (len < 0 || len > 1 << 20) throw new SecurityException("baseline blob too large");
                    byte[] blob = new byte[len];
                    in.readFully(blob);
                    yield new NetMessage.Baselines(server, blob);
                }
                default -> throw new SecurityException("unknown type " + type);
            };
        } catch (IOException e) {
            throw new SecurityException("malformed message", e);
        }
    }

    private byte[] mac(byte[] data, int len) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(data, 0, len);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String trim(String s) {
        if (s == null) return "";
        return s.length() > 1000 ? s.substring(0, 1000) : s;
    }

    private static void uuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    private static void map(DataOutputStream out, Map<String, Double> m) throws IOException {
        Map<String, Double> safe = m == null ? Map.of() : m;
        out.writeShort(Math.min(safe.size(), 512));
        int i = 0;
        for (Map.Entry<String, Double> e : safe.entrySet()) {
            if (i++ >= 512) break;
            out.writeUTF(e.getKey());
            out.writeDouble(e.getValue());
        }
    }

    private static Map<String, Double> map(DataInputStream in) throws IOException {
        int n = in.readUnsignedShort();
        Map<String, Double> m = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) m.put(in.readUTF(), in.readDouble());
        return m;
    }
}
