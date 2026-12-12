package dev.relaxedac.bukkit.compensation;

import dev.relaxedac.bukkit.engine.player.PlayerBody;
import dev.relaxedac.bukkit.engine.player.PlayerEnv;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Latency-compensated server → client state. Every change the server sends (abilities, attributes,
 * effects, game mode, knockback, explosion push, elytra stop, item-use state…) is recorded with the
 * transaction pings that bracket it:
 * <ul>
 *   <li>pre-ping not answered yet: the client certainly does not have the change;</li>
 *   <li>pre answered, post not: the client may or may not have it (both are simulated);</li>
 *   <li>post answered: the client certainly has it.</li>
 * </ul>
 * Confined to the player's Netty event loop.
 */
public final class Compensated {
    public static final class Change {
        final int pre, post;
        final Consumer<PlayerEnv> env;
        final Consumer<PlayerBody> body;
        final String label;
        boolean envApplied;
        boolean bodyConsumed;

        Change(int pre, int post, Consumer<PlayerEnv> env, Consumer<PlayerBody> body, String label) {
            this.pre = pre;
            this.post = post;
            this.env = env;
            this.body = body;
            this.label = label;
        }

        public String label() { return label; }
    }

    private final Latency latency;
    private final PlayerEnv env = new PlayerEnv();
    private final List<Change> changes = new ArrayList<>();

    public Compensated(Latency latency) {
        this.latency = latency;
    }

    /** Confirmed environment (everything the client definitely has). */
    public PlayerEnv env() { return env; }

    public void add(int pre, int post, Consumer<PlayerEnv> envChange, Consumer<PlayerBody> bodyChange, String label) {
        Change c = new Change(pre, post, envChange, bodyChange, label);
        changes.add(c);
        latency.onAnswer(post, () -> {
            if (c.env != null && !c.envApplied) {
                c.env.accept(env);
                c.envApplied = true;
            }
        });
    }

    /**
     * Applies changes whose post-ping has been answered to the body and to every other state the client
     * may be in (at the start of a client tick).
     */
    public List<String> applyCertain(PlayerBody body, List<PlayerBody> alternates) {
        List<String> applied = null;
        for (Iterator<Change> it = changes.iterator(); it.hasNext(); ) {
            Change c = it.next();
            if (!latency.answered(c.post)) continue;
            if (c.env != null && !c.envApplied) {
                c.env.accept(env);
                c.envApplied = true;
            }
            if (c.body != null && !c.bodyConsumed) {
                c.body.accept(body);
                for (PlayerBody alt : alternates) c.body.accept(alt);
                c.bodyConsumed = true;
                if (applied == null) applied = new ArrayList<>(2);
                applied.add(c.label);
            }
            it.remove();
        }
        return applied == null ? List.of() : applied;
    }

    /**
     * Forgets changes the client has certainly applied while their body part cannot be used (the tick is not
     * simulated: exempt, riding, a client judged by the envelope instead). Their environment part was applied when
     * answered; a knockback from minutes ago must not land on the body when simulation resumes.
     */
    public void dropAnswered() {
        changes.removeIf(c -> latency.answered(c.post));
    }

    /** Changes the client may or may not have applied before this tick. */
    public List<Change> uncertain() {
        List<Change> out = null;
        for (Change c : changes) {
            if (latency.answered(c.pre) && !latency.answered(c.post)) {
                if (out == null) out = new ArrayList<>(2);
                out.add(c);
            }
        }
        return out == null ? List.of() : out;
    }

    /** Environment with every uncertain env change applied, or null when there is none. */
    public PlayerEnv maybeEnv(List<Change> uncertain) {
        PlayerEnv e = null;
        for (Change c : uncertain) {
            if (c.env == null || c.envApplied) continue;
            if (e == null) e = env.clone();
            c.env.accept(e);
        }
        return e;
    }

    /** Whether the server may have switched flying on or off in this tick. */
    public static boolean changesFlying(List<Change> uncertain) {
        for (Change c : uncertain) if (c.body != null && !c.bodyConsumed && c.label.equals("abilities")) return true;
        return false;
    }

    public static boolean hasBody(List<Change> uncertain) {
        for (Change c : uncertain) if (c.body != null && !c.bodyConsumed) return true;
        return false;
    }

    /**
     * Whether every uncertain change of the body only sets something that can be set again (flying, the pose): both
     * sides of it can be followed, and the change still reaches the side that has not got it.
     */
    public static boolean repeatable(List<Change> uncertain) {
        for (Change c : uncertain) {
            if (c.body != null && !c.bodyConsumed && !c.label.equals("abilities") && !c.label.equals("pose") && !c.label.equals("spin")) return false;
        }
        return true;
    }

    public static void applyBody(List<Change> uncertain, PlayerBody body) {
        for (Change c : uncertain) if (c.body != null && !c.bodyConsumed) c.body.accept(body);
    }

    /** The uncertain body changes were observed (their candidate won): never apply them again. */
    public static void consumeBody(List<Change> uncertain) {
        for (Change c : uncertain) c.bodyConsumed = true;
    }

    public int pendingCount() { return changes.size(); }

    /** Test trace: every pending change as label:pre/post with answered state. */
    public String describePending() {
        StringBuilder sb = new StringBuilder();
        for (Change c : changes) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(c.label).append(latency.answered(c.pre) ? "[pre✓" : "[pre✗").append(latency.answered(c.post) ? " post✓]" : " post✗]");
        }
        return sb.toString();
    }

    public void clear() { changes.clear(); }
}
