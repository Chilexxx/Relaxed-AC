package dev.relaxedac.api;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/**
 * Fired for every flag that Relaxed AC is about to alert on, record and maybe punish. Fired off the main thread
 * (asynchronous event): do not touch the world from a listener, schedule that instead.
 * <p>
 * Cancelling it keeps this flag out of the alerts, the history, the replays and the punishments. The cheated move
 * itself was already undone (set back or refused) by then; to let a player do something without it being undone
 * at all, use {@link RelaxedACApi#allow} or {@link RelaxedACApi#exempt} beforehand.
 */
public final class RelaxedACFlagEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID uuid;
    private final String name, check, type, category, details, certainty, client;
    private final double vl;
    private final int ping;
    private final boolean bedrock, punish;
    private boolean cancelled;

    public RelaxedACFlagEvent(UUID uuid, String name, String check, String type, String category, String details, String certainty,
                              String client, double vl, int ping, boolean bedrock, boolean punish) {
        super(true);
        this.uuid = uuid;
        this.name = name;
        this.check = check;
        this.type = type;
        this.category = category;
        this.details = details;
        this.certainty = certainty;
        this.client = client;
        this.vl = vl;
        this.ping = ping;
        this.bedrock = bedrock;
        this.punish = punish;
    }

    /** The player who flagged. */
    public UUID getUniqueId() { return uuid; }

    public String getPlayerName() { return name; }

    /** The check, lower case: {@code simulation}, {@code reach}, {@code interact}, {@code badpackets}, ... */
    public String getCheck() { return check; }

    /** What exactly it caught: {@code Fly}, {@code Speed}, {@code Scaffold}, {@code AutoTool}, ... */
    public String getType() { return type; }

    /** {@code movement}, {@code combat}, {@code world}, {@code player} or {@code behaviour}. */
    public String getCategory() { return category; }

    /** The technical explanation, as in the console alert. */
    public String getDetails() { return details; }

    /** How sure it is, as staff see it ("60% likely", "99% CHEAT"). */
    public String getCertainty() { return certainty; }

    /** The violation level of this check after this flag. */
    public double getViolationLevel() { return vl; }

    public int getPing() { return ping; }

    /** A Bedrock player (Geyser / Floodgate). */
    public boolean isBedrock() { return bedrock; }

    /** The client the player uses, when ClientGuard tells (empty: unknown). */
    public String getClient() { return client == null ? "" : client; }

    /** Whether this flag will run the configured punishment commands. */
    public boolean willPunish() { return punish; }

    @Override
    public boolean isCancelled() { return cancelled; }

    @Override
    public void setCancelled(boolean cancel) { cancelled = cancel; }

    @Override
    public HandlerList getHandlers() { return HANDLERS; }

    public static HandlerList getHandlerList() { return HANDLERS; }
}
