package dev.relaxedac.velocity.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parser for the small YAML subset used by {@code config.yml}: nested mappings by indentation
 * (spaces), {@code # comments}, plain / single-quoted / double-quoted scalars, block lists
 * ({@code - item}) and inline lists ({@code [a, b]}). Scalars are returned as strings; typing is
 * done by {@link ConfigView}. Anything outside the subset is a clear error with a line number.
 */
public final class MiniYaml {

    public static final class YamlException extends Exception {
        YamlException(int line, String message) {
            super("line " + line + ": " + message);
        }
    }

    private record Line(int number, int indent, String text) {
    }

    private final List<Line> lines;
    private int pos;

    private MiniYaml(List<Line> lines) {
        this.lines = lines;
    }

    public static Map<String, Object> parse(String source) throws YamlException {
        MiniYaml y = new MiniYaml(tokenize(source));
        if (y.lines.isEmpty()) return new LinkedHashMap<>();
        Line first = y.lines.get(0);
        if (isListItem(first.text)) throw new YamlException(first.number, "the top level must be 'key: value' entries");
        Map<String, Object> root = y.parseMap(first.indent);
        if (y.pos < y.lines.size()) {
            throw new YamlException(y.lines.get(y.pos).number, "unexpected indentation");
        }
        return root;
    }

    // ---------------------------------------------------------------- structure

    private Map<String, Object> parseMap(int indent) throws YamlException {
        Map<String, Object> map = new LinkedHashMap<>();
        while (pos < lines.size()) {
            Line l = lines.get(pos);
            if (l.indent < indent) break;
            if (l.indent > indent) throw new YamlException(l.number, "unexpected indentation");
            if (isListItem(l.text)) throw new YamlException(l.number, "list item where 'key: value' was expected");
            int colon = findColon(l.text);
            if (colon < 0) throw new YamlException(l.number, "expected 'key: value'");
            String key = unquoteKey(l.text.substring(0, colon).trim(), l.number);
            if (key.isEmpty()) throw new YamlException(l.number, "empty key");
            String rest = l.text.substring(colon + 1).trim();
            pos++;
            if (rest.isEmpty()) {
                if (pos < lines.size()) {
                    Line next = lines.get(pos);
                    if (next.indent > indent || (next.indent == indent && isListItem(next.text))) {
                        map.put(key, isListItem(next.text) ? parseList(next.indent) : parseMap(next.indent));
                        continue;
                    }
                }
                map.put(key, "");
            } else {
                map.put(key, value(rest, l.number));
            }
        }
        return map;
    }

    private List<Object> parseList(int indent) throws YamlException {
        List<Object> list = new ArrayList<>();
        while (pos < lines.size()) {
            Line l = lines.get(pos);
            if (l.indent < indent || !isListItem(l.text)) break;
            if (l.indent > indent) throw new YamlException(l.number, "unexpected indentation in list");
            String rest = l.text.substring(1).trim();
            pos++;
            if (rest.isEmpty()) {
                if (pos < lines.size() && lines.get(pos).indent > indent) {
                    Line next = lines.get(pos);
                    list.add(isListItem(next.text) ? parseList(next.indent) : parseMap(next.indent));
                } else {
                    list.add("");
                }
            } else {
                list.add(value(rest, l.number));
            }
        }
        return list;
    }

    private static boolean isListItem(String text) {
        return text.equals("-") || text.startsWith("- ");
    }

    // ---------------------------------------------------------------- scalars

    private static Object value(String raw, int line) throws YamlException {
        if (raw.startsWith("[")) return inlineList(raw, line);
        if (raw.equals("{}")) return new LinkedHashMap<String, Object>();
        if (raw.startsWith("{")) throw new YamlException(line, "inline maps are not supported; use indented 'key: value' lines");
        if (raw.equals("|") || raw.equals(">") || raw.startsWith("|-") || raw.startsWith(">-")) {
            throw new YamlException(line, "block scalars (| or >) are not supported; use a list of lines or \\n");
        }
        return scalar(raw, line);
    }

    private static List<Object> inlineList(String raw, int line) throws YamlException {
        if (!raw.endsWith("]")) throw new YamlException(line, "inline list must end with ']'");
        String body = raw.substring(1, raw.length() - 1).trim();
        List<Object> out = new ArrayList<>();
        if (body.isEmpty()) return out;
        int start = 0;
        char quote = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                if (quote == '"' && c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if ((c == '"' || c == '\'') && body.substring(start, i).isBlank()) {
                quote = c;
            } else if (c == ',') {
                out.add(scalar(body.substring(start, i).trim(), line));
                start = i + 1;
            }
        }
        if (quote != 0) throw new YamlException(line, "unterminated quote in list");
        String last = body.substring(start).trim();
        if (!last.isEmpty()) out.add(scalar(last, line));
        return out;
    }

    private static String scalar(String raw, int line) throws YamlException {
        if (raw.startsWith("\"")) {
            StringBuilder sb = new StringBuilder();
            int i = 1;
            for (; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '"') break;
                if (c == '\\' && i + 1 < raw.length()) {
                    char e = raw.charAt(++i);
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 't' -> sb.append('\t');
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case 'u' -> {
                            if (i + 4 >= raw.length()) throw new YamlException(line, "bad \\u escape");
                            try {
                                sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                            } catch (NumberFormatException ex) {
                                throw new YamlException(line, "bad \\u escape");
                            }
                            i += 4;
                        }
                        default -> sb.append('\\').append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            if (i >= raw.length()) throw new YamlException(line, "unterminated double quote");
            if (!raw.substring(i + 1).isBlank()) throw new YamlException(line, "text after closing quote");
            return sb.toString();
        }
        if (raw.startsWith("'")) {
            StringBuilder sb = new StringBuilder();
            int i = 1;
            for (; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c == '\'') {
                    if (i + 1 < raw.length() && raw.charAt(i + 1) == '\'') {
                        sb.append('\'');
                        i++;
                        continue;
                    }
                    break;
                }
                sb.append(c);
            }
            if (i >= raw.length()) throw new YamlException(line, "unterminated single quote");
            if (!raw.substring(i + 1).isBlank()) throw new YamlException(line, "text after closing quote");
            return sb.toString();
        }
        return raw.trim();
    }

    private static String unquoteKey(String key, int line) throws YamlException {
        return key.startsWith("\"") || key.startsWith("'") ? scalar(key, line) : key;
    }

    // ---------------------------------------------------------------- lexing

    private static List<Line> tokenize(String src) throws YamlException {
        List<Line> out = new ArrayList<>();
        String[] raw = src.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < raw.length; i++) {
            String s = raw[i];
            if (i == 0 && s.startsWith("﻿")) s = s.substring(1);
            int indent = 0;
            while (indent < s.length() && s.charAt(indent) == ' ') indent++;
            if (indent < s.length() && s.charAt(indent) == '\t') {
                throw new YamlException(i + 1, "tabs are not allowed for indentation; use spaces");
            }
            String body = stripComment(s.substring(indent)).stripTrailing();
            if (body.isEmpty() || body.equals("---") || body.equals("...")) continue;
            out.add(new Line(i + 1, indent, body));
        }
        return out;
    }

    /** Index of the first {@code :} outside quotes that is followed by a space or the end. */
    private static int findColon(String text) {
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (quote == '"' && c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if ((c == '"' || c == '\'') && opensQuote(text, i)) {
                quote = c;
            } else if (c == ':' && (i + 1 == text.length() || text.charAt(i + 1) == ' ')) {
                return i;
            }
        }
        return -1;
    }

    /** Removes a trailing comment: a {@code #} at the start or after whitespace, outside quotes. */
    private static String stripComment(String text) {
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (quote == '"' && c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if ((c == '"' || c == '\'') && opensQuote(text, i)) {
                quote = c;
            } else if (c == '#' && (i == 0 || text.charAt(i - 1) == ' ')) {
                return text.substring(0, i);
            }
        }
        return text;
    }

    /** A quote only opens a quoted scalar at the start of a value (so "it's" stays plain text). */
    private static boolean opensQuote(String text, int i) {
        if (i == 0) return true;
        char p = text.charAt(i - 1);
        return p == ' ' || p == '[' || p == ',' || p == ':' || p == '-';
    }
}
