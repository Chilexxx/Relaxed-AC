package dev.relaxedac.velocity.util;

import dev.relaxedac.common.style.AlertFormat;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/** Draws a box around legacy-colored lines, padding by visible width. */
public final class ConsoleBox {
    private static final boolean UNICODE = detectUnicode();

    private ConsoleBox() {
    }

    /**
     * Whether the real console can show box-drawing characters. Velocity redirects
     * {@code System.out}, so the JVM's {@code stdout.encoding} (the terminal's charset) is used.
     */
    public static boolean unicode() {
        return UNICODE;
    }

    public static List<String> box(String borderColor, List<String> lines) {
        String h = UNICODE ? "─" : "-", v = UNICODE ? "│" : "|";
        int width = 0;
        for (String l : lines) width = Math.max(width, AlertFormat.strip(l).length());
        List<String> out = new ArrayList<>(lines.size() + 2);
        out.add(borderColor + (UNICODE ? "╭" : "+") + h.repeat(width + 2) + (UNICODE ? "╮" : "+"));
        for (String l : lines) {
            int pad = width - AlertFormat.strip(l).length();
            out.add(borderColor + v + " " + Text.S + "r" + l + " ".repeat(pad) + " " + borderColor + v);
        }
        out.add(borderColor + (UNICODE ? "╰" : "+") + h.repeat(width + 2) + (UNICODE ? "╯" : "+"));
        return out;
    }

    private static boolean detectUnicode() {
        try {
            String enc = System.getProperty("stdout.encoding");
            return enc == null || Charset.forName(enc).newEncoder().canEncode("╦═╗│✔▸");
        } catch (RuntimeException e) {
            return true;
        }
    }
}
