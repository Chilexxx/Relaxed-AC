package dev.relaxedac.velocity.platform;

import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects Bedrock (Geyser / Floodgate) players so proxy checks never false-flag them. Uses
 * reflection only, so there is no compile or runtime dependency on either plugin:
 * <ol>
 *   <li>Floodgate: {@code FloodgateApi.getInstance().isFloodgatePlayer(uuid)}</li>
 *   <li>Geyser: {@code GeyserApi.api().isBedrockPlayer(uuid)}</li>
 *   <li>Fallback: Floodgate UUIDs have zero most-significant bits.</li>
 * </ol>
 * Results are cached per online player.
 */
public final class BedrockDetector {
    private static final String FLOODGATE_API = "org.geysermc.floodgate.api.FloodgateApi";
    private static final String GEYSER_API = "org.geysermc.geyser.api.GeyserApi";

    private final ProxyServer proxy;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, Boolean> cache = new ConcurrentHashMap<>();
    private final Hook floodgate;
    private final Hook geyser;

    public BedrockDetector(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
        this.floodgate = new Hook("floodgate", FLOODGATE_API, "getInstance", "isFloodgatePlayer");
        this.geyser = new Hook("geyser", GEYSER_API, "api", "isBedrockPlayer");
    }

    public boolean floodgatePresent() {
        return proxy.getPluginManager().isLoaded("floodgate");
    }

    public boolean geyserPresent() {
        return proxy.getPluginManager().isLoaded("geyser");
    }

    /** Floodgate's UUID scheme: the XUID in the low bits, zero high bits. */
    public static boolean floodgateUuid(UUID uuid) {
        return uuid != null && uuid.getMostSignificantBits() == 0;
    }

    public boolean isBedrock(UUID uuid) {
        if (uuid == null) return false;
        Boolean cached = cache.get(uuid);
        if (cached != null) return cached;
        boolean result = floodgateUuid(uuid) || floodgate.test(uuid) || geyser.test(uuid);
        // Only cache for connected players (before login completes the APIs may not know them yet), and a "no"
        // only once every installed API could really be asked: a hook still resolving answers no for everyone.
        if (proxy.getPlayer(uuid).isPresent() && (result || (floodgate.ready() && geyser.ready()))) {
            cache.put(uuid, result);
            if (proxy.getPlayer(uuid).isEmpty()) cache.remove(uuid); // disconnected meanwhile: forget() already ran
        }
        return result;
    }

    public void forget(UUID uuid) {
        cache.remove(uuid);
    }

    /** Drops entries of players who are gone (a disconnect that raced with a lookup). */
    public void sweep() {
        cache.keySet().removeIf(id -> proxy.getPlayer(id).isEmpty());
    }

    /** One reflective API: static accessor returning an instance with a {@code boolean m(UUID)}. */
    private final class Hook {
        private final String pluginId;
        private final String className;
        private final String accessor;
        private final String method;
        private volatile Object instance;
        private volatile Method test;
        private volatile long nextAttempt;
        private volatile boolean warned;

        Hook(String pluginId, String className, String accessor, String method) {
            this.pluginId = pluginId;
            this.className = className;
            this.accessor = accessor;
            this.method = method;
        }

        /** Not installed, or hooked and answering. */
        boolean ready() {
            return !proxy.getPluginManager().isLoaded(pluginId) || (instance != null && test != null);
        }

        boolean test(UUID uuid) {
            if (!proxy.getPluginManager().isLoaded(pluginId)) return false;
            Object inst = instance;
            Method m = test;
            if (inst == null || m == null) {
                if (!resolve()) return false;
                inst = instance;
                m = test;
            }
            try {
                return Boolean.TRUE.equals(m.invoke(inst, uuid));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                instance = null;
                warnOnce(e);
                return false;
            }
        }

        private synchronized boolean resolve() {
            if (instance != null && test != null) return true;
            long now = System.currentTimeMillis();
            if (now < nextAttempt) return false;
            nextAttempt = now + 10_000;
            try {
                Class<?> api = load();
                Object inst = api.getMethod(accessor).invoke(null);
                if (inst == null) return false; // plugin not enabled yet; retry later
                test = api.getMethod(method, UUID.class);
                instance = inst;
                logger.info("Hooked into the {} API for Bedrock player detection.", pluginId);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                warnOnce(e);
                return false;
            }
        }

        private Class<?> load() throws ClassNotFoundException {
            try {
                return Class.forName(className, true, BedrockDetector.class.getClassLoader());
            } catch (ClassNotFoundException e) {
                ClassLoader other = proxy.getPluginManager().getPlugin(pluginId)
                        .flatMap(PluginContainer::getInstance)
                        .map(o -> o.getClass().getClassLoader())
                        .orElseThrow(() -> e);
                return Class.forName(className, true, other);
            }
        }

        private void warnOnce(Throwable e) {
            if (warned) return;
            warned = true;
            logger.warn("Could not query the {} API for Bedrock players ({}); falling back to the UUID heuristic.",
                    pluginId, e.toString());
        }
    }
}
