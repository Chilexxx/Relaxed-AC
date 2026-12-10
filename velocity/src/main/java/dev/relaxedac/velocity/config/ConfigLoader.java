package dev.relaxedac.velocity.config;

import dev.relaxedac.common.net.NetCodec;
import dev.relaxedac.velocity.util.Files2;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads {@code config.yml}, writing the commented default on first start and generating the
 * network secret when it is missing. The secret is patched into the file in place so the
 * admin's comments and layout are preserved.
 */
public final class ConfigLoader {
    public static final String FILE_NAME = "config.yml";
    private static final String TEMPLATE = "/relaxedac-proxy-config.yml";
    private static final Pattern SECRET_LINE = Pattern.compile("(?m)^([ ]+secret:[ ]*)(.*)$");
    private static final Pattern NETWORK_LINE = Pattern.compile("(?m)^network:[ ]*(#.*)?$");

    /**
     * @param config          the parsed config (defaults where the file is broken)
     * @param secretGenerated true when a new secret was created and written this time
     * @param warnings        non-fatal problems (bad values that fell back to defaults)
     * @param error           fatal parse error, or null
     */
    public record Result(RelaxedConfig config, boolean secretGenerated, List<String> warnings, String error) {
    }

    private ConfigLoader() {
    }

    public static Result load(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        Path file = dataDir.resolve(FILE_NAME);
        boolean generated = false;
        String text;
        if (!Files.exists(file)) {
            text = template().replace("%SECRET%", NetCodec.generateSecret());
            Files2.writeAtomic(file, text);
            generated = true;
        } else {
            text = Files.readString(file, StandardCharsets.UTF_8);
        }

        Map<String, Object> tree;
        String error = null;
        try {
            tree = MiniYaml.parse(text);
        } catch (MiniYaml.YamlException e) {
            error = e.getMessage();
            tree = Map.of();
        }
        ConfigView view = new ConfigView(tree);
        String secret = error == null ? view.string("network.secret", "").trim() : scrapeSecret(text);

        if (error == null && secret.isEmpty()) {
            secret = NetCodec.generateSecret();
            Files2.writeAtomic(file, withSecret(text, secret));
            generated = true;
        }
        return new Result(RelaxedConfig.from(view, secret), generated, view.warnings(), error);
    }

    /** Writes the secret into the existing text, keeping everything else untouched. */
    static String withSecret(String text, String secret) {
        Matcher m = SECRET_LINE.matcher(text);
        if (m.find()) {
            return text.substring(0, m.start()) + m.group(1) + '"' + secret + '"' + text.substring(m.end());
        }
        Matcher n = NETWORK_LINE.matcher(text);
        if (n.find()) {
            return text.substring(0, n.end()) + "\n  secret: \"" + secret + "\"" + text.substring(n.end());
        }
        return text + (text.endsWith("\n") || text.isEmpty() ? "" : "\n") + "\nnetwork:\n  secret: \"" + secret + "\"\n";
    }

    /** Best-effort secret extraction when the YAML is broken, so zones keep working. */
    private static String scrapeSecret(String text) {
        Matcher m = SECRET_LINE.matcher(text);
        if (!m.find()) return "";
        String v = m.group(2).trim();
        int hash = v.indexOf(" #");
        if (hash >= 0) v = v.substring(0, hash).trim();
        if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) {
            v = v.substring(1, v.length() - 1);
        }
        return v.trim();
    }

    private static String template() throws IOException {
        try (InputStream in = ConfigLoader.class.getResourceAsStream(TEMPLATE)) {
            if (in == null) return "network:\n  secret: \"%SECRET%\"\n";
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
