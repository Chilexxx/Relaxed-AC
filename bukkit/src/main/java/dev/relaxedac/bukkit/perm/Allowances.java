package dev.relaxedac.bukkit.perm;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Immutable snapshot of what one player is allowed to do, read from their permissions. Swapped atomically
 * when it is refreshed, read lock-free from the player's Netty thread on every flag.
 */
public final class Allowances {
    public static final Allowances NONE = new Allowances(false, 0L, Set.of(), false);

    private final boolean all;
    private final long mask;
    private final Set<String> checks;
    /** The player holds a wildcard (*) permission whose grants were ignored (config). */
    public final boolean wildcardIgnored;

    public Allowances(boolean all, long mask, Set<String> checks, boolean wildcardIgnored) {
        this.all = all;
        this.mask = mask;
        this.checks = checks;
        this.wildcardIgnored = wildcardIgnored;
    }

    static long bit(Behaviour b) { return 1L << b.ordinal(); }

    /** The bit of one behaviour (for {@link #plus}). */
    public static long maskOf(Behaviour b) { return bit(b); }

    /** These allowances with more on top (what plugins granted through the API). */
    public Allowances plus(boolean addAll, long addMask) {
        if (!addAll && addMask == 0) return this;
        return new Allowances(all || addAll, mask | addMask, checks, wildcardIgnored);
    }

    /** relaxedac.bypass: never checked. */
    public boolean all() { return all; }

    public boolean allows(Behaviour b) {
        if (all) return true;
        if ((mask & bit(b)) != 0) return true;
        return b.group != null && (mask & bit(b.group)) != 0;
    }

    /** Whether a whole check is bypassed (relaxedac.bypass.&lt;check&gt;). */
    public boolean bypasses(String check) { return all || checks.contains(check); }

    /** Whether a flag of {@code check} with {@code type} is allowed for this player. */
    public boolean allows(String check, String type) {
        if (all || checks.contains(check)) return true;
        if (mask == 0) return false;
        return allows(Behaviour.of(check, type));
    }

    public boolean none() { return !all && mask == 0 && checks.isEmpty(); }

    public String describe() {
        if (all) return "everything (relaxedac.bypass)";
        List<String> parts = new ArrayList<>();
        for (Behaviour b : Behaviour.values()) if ((mask & bit(b)) != 0) parts.add(b.id);
        for (String c : checks) parts.add("check " + c);
        String s = parts.isEmpty() ? "nothing" : String.join(", ", parts);
        return wildcardIgnored ? s + " (wildcard * permission ignored)" : s;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Allowances a && a.all == all && a.mask == mask && a.checks.equals(checks) && a.wildcardIgnored == wildcardIgnored;
    }

    @Override
    public int hashCode() { return Long.hashCode(mask) * 31 + checks.hashCode() + (all ? 1 : 0); }
}
