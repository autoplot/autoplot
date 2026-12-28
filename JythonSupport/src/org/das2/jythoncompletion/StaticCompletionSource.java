package org.das2.jythoncompletion;

/** Replace the unfinished caret line with a statement in the same lexical scope.
 * Earlier incomplete multiline statements are intentionally left to legacy recovery. */
public final class StaticCompletionSource {
    
    /** Preferred switch; accept the original experimental spelling as an alias.
     * The preferred spelling wins over its alias; within each spelling,
     * a system property wins over an environment variable.
     */
    public static boolean isEnabled() {
        String value = setting("staticCompletions",
                               "autoplot.staticCompletions");
        return value == null || Boolean.parseBoolean(value);
    }

    public static boolean isTraceEnabled() {
        return Boolean.parseBoolean(setting("staticCompletions.trace", "autoplot.staticCompletions.trace"));
    }

    private static String setting(String preferred, String alias) {
        String value = property(preferred);
        if (value == null) value = environment(preferred);
        if (value == null) value = property(alias);
        if (value == null) value = environment(alias);
        return value;
    }

    private static String property(String key) {
        try {
            return System.getProperty(key);
        } catch (SecurityException ex) {
            return null;
        }
    }

    private static String environment(String key) {
        try {
            return System.getenv(key);
        } catch (SecurityException ex) {
            return null;
        }
    }

    public final String source;
    public final int line;
    private StaticCompletionSource(String source, int line) {
        this.source = source;
        this.line = line;
    }
    /** Receiver (or null) and identifier prefix, outside strings and comments. */
    public static String[] expressionPrefix(String before) {
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < before.length(); i++) {
            char c = before.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (quote != 0) {
                if (c == '\\') escaped = true;
                else if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') quote = c;
            else if (c == '#') return null;
        }
        if (quote != 0 || before.trim().matches("^(from|import)\\b.*")) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:^|[^A-Za-z0-9_.])([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*|)$").matcher(before);
        if (m.find()) return new String[]{m.group(1), m.group(2)};
        m = java.util.regex.Pattern.compile("(?:^|[^A-Za-z0-9_.])([A-Za-z_][A-Za-z0-9_]*)$").matcher(before);
        return m.find() ? new String[]{null, m.group(1)} : null;
    }
    public static StaticCompletionSource prepare(String source, int caret) {
        StaticCompletionSource prefix = prepare(source.substring(0, caret));
        int start = source.lastIndexOf('\n', caret - 1) + 1;
        int end = start, depth = 0;
        char quote = 0;
        boolean escaped = false, comment = false;
        StringBuilder padding = new StringBuilder();
        for (; end < source.length(); end++) {
            char c = source.charAt(end);
            if (c == '\n') {
                boolean continuation = escaped && !comment;
                if (end >= caret && depth <= 0 && !continuation && quote == 0) break;
                padding.append('\n');
                comment = false;
                escaped = false;
                continue;
            }
            if (comment) continue;
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (c == '#') {
                comment = true;
                continue;
            }
            if (c == '(' || c == '[' || c == '{') depth++;
            if (c == ')' || c == ']' || c == '}') depth--;
        }
        // An unfinished expression must not consume the remainder of the script.
        if (end == source.length() && (depth > 0 || quote != 0)) {
            end = source.indexOf('\n', caret);
            if (end < 0) end = source.length();
            padding.setLength(0);
        }
        String repaired = prefix.source;
        if (repaired.endsWith(": pass\n") && end < source.length()) {
            String tail = source.substring(end + 1);
            int n = 0;
            while (n < tail.length() && (tail.charAt(n) == ' ' || tail.charAt(n) == '\t')) n++;
            int indent = 0;
            while (start + indent < source.length() && (source.charAt(start + indent) == ' ' || source.charAt(start + indent) == '\t')) indent++;
            if (n > indent) repaired = repaired.substring(0, repaired.length() - 6) + "\n";
        }
        return new StaticCompletionSource(repaired + padding
                + (end == source.length() ? "" : source.substring(end + 1)), prefix.line);
    }
    static StaticCompletionSource prepare(String prefix) {
        int start = prefix.lastIndexOf('\n') + 1;
        int indent = start;
        while (indent < prefix.length() && (prefix.charAt(indent) == ' ' || prefix.charAt(indent) == '\t')) indent++;
        int line = 1;
        for (int i = 0; i < start; i++) if (prefix.charAt(i) == '\n') line++;
        String text = prefix.substring(indent).trim();
        String replacement = "pass";
        if (text.matches("^(if|elif|while)\\b.*")) replacement = text.split("\\s+", 2)[0] + " True: pass";
        // A real following suite needs a header without an inline body.
        return new StaticCompletionSource(prefix.substring(0, indent) + replacement + "\n", line);
    }
}
