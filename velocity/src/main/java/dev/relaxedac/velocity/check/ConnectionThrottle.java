package dev.relaxedac.velocity.check;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import dev.relaxedac.velocity.RelaxedVelocity;
import dev.relaxedac.velocity.config.RelaxedConfig;
import dev.relaxedac.velocity.platform.BedrockDetector;
import dev.relaxedac.velocity.util.Priority;
import dev.relaxedac.velocity.util.Text;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bot-attack protection at pre-login: at most N logins per IP per window and M logins per
 * second network-wide. Denials are summarised in one console warning per report window instead
 * of one line per bot.
 */
public final class ConnectionThrottle {
    private final RelaxedVelocity plugin;
    private final ConcurrentHashMap<InetAddress, ArrayDeque<Long>> perIp = new ConcurrentHashMap<>();
    private final Object globalLock = new Object();
    private long globalWindowStart;
    private int globalCount;

    private final AtomicLong deniedIp = new AtomicLong();
    private final AtomicLong deniedGlobal = new AtomicLong();
    private final Set<InetAddress> deniedAddresses = ConcurrentHashMap.newKeySet();

    public ConnectionThrottle(RelaxedVelocity plugin) {
        this.plugin = plugin;
    }

    @Subscribe(priority = Priority.FIRST)
    public void onPreLogin(PreLoginEvent event) {
        try {
            RelaxedConfig cfg = plugin.config();
            RelaxedConfig.Throttle t = cfg.throttle();
            if (!t.enabled() || !event.getResult().isAllowed()) return;
            InetSocketAddress remote = event.getConnection().getRemoteAddress();
            InetAddress addr = remote == null ? null : remote.getAddress();
            if (addr != null && (t.exemptIps().contains(addr.getHostAddress()))) return;
            boolean checkIp = addr != null && !(t.exemptLoopback() && addr.isLoopbackAddress());
            // Bedrock players behind one Geyser share its address, but the UUID that marks them is the client's own
            // claim at this point: a raised limit for them, never none (a bot could claim it too)
            int perIpLimit = bedrockShared(event) ? t.perIpLogins() * 8 : t.perIpLogins();
            long now = System.currentTimeMillis();

            ArrayDeque<Long> times = checkIp ? perIp.computeIfAbsent(addr, a -> new ArrayDeque<>()) : null;
            if (times != null) {
                synchronized (times) {
                    while (!times.isEmpty() && now - times.peekFirst() >= t.perIpWindowMillis()) times.pollFirst();
                    if (times.size() >= perIpLimit) {
                        deniedIp.incrementAndGet();
                        if (deniedAddresses.size() < 100_000) deniedAddresses.add(addr);
                        event.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                                Text.legacy(Text.color(cfg.messages().throttleIp()))));
                        return;
                    }
                }
            }
            synchronized (globalLock) {
                if (now - globalWindowStart >= 1000) {
                    globalWindowStart = now;
                    globalCount = 0;
                }
                if (globalCount >= t.globalPerSecond()) {
                    deniedGlobal.incrementAndGet();
                    event.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                            Text.legacy(Text.color(cfg.messages().throttleGlobal()))));
                    return;
                }
                globalCount++;
            }
            if (times != null) {
                synchronized (times) {
                    times.addLast(now);
                }
            }
        } catch (RuntimeException e) {
            plugin.logger().error("Connection throttle failed", e);
        }
    }

    /** Players behind Geyser/Floodgate can share one address; their Floodgate UUID marks them. */
    private boolean bedrockShared(PreLoginEvent event) {
        BedrockDetector bd = plugin.bedrock();
        return (bd.floodgatePresent() || bd.geyserPresent()) && BedrockDetector.floodgateUuid(event.getUniqueId());
    }

    /** Called every report window: one aggregated warning, then forget stale addresses. */
    public void report(long windowSeconds) {
        long ip = deniedIp.getAndSet(0);
        long global = deniedGlobal.getAndSet(0);
        int addresses = deniedAddresses.size();
        deniedAddresses.clear();
        if (ip + global > 0) {
            plugin.logger().warn("Connection throttle: denied {} login(s) in the last {}s ({} over the per-IP limit from "
                            + "{} address(es), {} over the global limit). Possible bot attack.",
                    ip + global, windowSeconds, ip, addresses, global);
        }
        long now = System.currentTimeMillis();
        long window = plugin.config().throttle().perIpWindowMillis();
        perIp.entrySet().removeIf(en -> {
            ArrayDeque<Long> d = en.getValue();
            synchronized (d) {
                return d.isEmpty() || now - d.peekLast() >= window;
            }
        });
    }
}
