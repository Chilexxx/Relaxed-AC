package dev.relaxedac.velocity.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Typed, forgiving access to a parsed config tree by dotted path. Missing keys silently use the
 * default (so old config files keep working after updates); invalid values use the default and
 * are reported in {@link #warnings()}.
 */
public final class ConfigView {
    private final Map<String, Object> root;
    private final List<String> warnings = new ArrayList<>();

    public ConfigView(Map<String, Object> root) {
        this.root = root;
    }

    public List<String> warnings() {
        return warnings;
    }

    public Object raw(String path) {
        Object node = root;
        for (String part : path.split("\\.")) {
            if (!(node instanceof Map<?, ?> m)) return null;
            node = m.get(part);
            if (node == null) return null;
        }
        return node;
    }

    public String string(String path, String def) {
        Object v = raw(path);
        if (v == null) return def;
        if (v instanceof String s) return s;
        warnings.add(path + " should be a single value; using default");
        return def;
    }

    public boolean bool(String path, boolean def) {
        Object v = raw(path);
        if (v == null) return def;
        String s = v.toString().trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "true", "yes", "on" -> true;
            case "false", "no", "off" -> false;
            default -> {
                warnings.add(path + " = '" + s + "' is not true/false; using " + def);
                yield def;
            }
        };
    }

    public long integer(String path, long def, long min, long max) {
        Object v = raw(path);
        if (v == null) return def;
        try {
            long n = Long.parseLong(v.toString().trim().replace("_", ""));
            if (n < min || n > max) {
                warnings.add(path + " = " + n + " is outside " + min + ".." + max + "; using " + def);
                return def;
            }
            return n;
        } catch (NumberFormatException e) {
            warnings.add(path + " = '" + v + "' is not a whole number; using " + def);
            return def;
        }
    }

    public double decimal(String path, double def, double min, double max) {
        Object v = raw(path);
        if (v == null) return def;
        try {
            double n = Double.parseDouble(v.toString().trim());
            if (!Double.isFinite(n) || n < min || n > max) {
                warnings.add(path + " = " + v + " is outside " + min + ".." + max + "; using " + def);
                return def;
            }
            return n;
        } catch (NumberFormatException e) {
            warnings.add(path + " = '" + v + "' is not a number; using " + def);
            return def;
        }
    }

    /** A list of strings; a single non-empty value is accepted as a one-element list. */
    public List<String> list(String path, List<String> def) {
        Object v = raw(path);
        if (v == null) return def;
        if (v instanceof List<?> l) {
            List<String> out = new ArrayList<>(l.size());
            for (Object o : l) if (o != null && !(o instanceof Map) && !(o instanceof List)) out.add(o.toString());
            return out;
        }
        String s = v.toString();
        return s.isEmpty() ? List.of() : List.of(s);
    }

    /** Multi-line text given either as a list of lines or as one string with \n. */
    public List<String> lines(String path, List<String> def) {
        Object v = raw(path);
        if (v == null) return def;
        if (v instanceof List<?>) return list(path, def);
        return List.of(v.toString().split("\n", -1));
    }
}
