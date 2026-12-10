package org.autoplot.jythonsupport.ui;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Pattern;

/**
 * Refines Python syntax error locations reported by the parser.
 *
 * All line and column numbers are one-based.
 * Compatible with Python 2.2 syntax.
 */
public final class SyntaxErrorRefiner {

    private SyntaxErrorRefiner() {
    }

    public static final class Location {

        public final int line;
        public final int column;
        public final int length;
        public final String message;

        public Location(int line, int column,
                int length, String message) {
            this.line = line;
            this.column = column;
            this.length = length;
            this.message = message;
        }

        @Override
        public String toString() {
            return line + ":" + column + ": " + message;
        }
    }

    private static final class Delimiter {

        final char ch;
        final int line;
        final int column;

        Delimiter(char ch, int line, int column) {
            this.ch = ch;
            this.line = line;
            this.column = column;
        }
    }

    private static final Pattern COMPOUND_STATEMENT =
            Pattern.compile(
                "^(if|elif|else|for|while|def|class|"
                + "try|except|finally)\\b.*");

    private static char closing(char ch) {
        switch (ch) {
            case '(': return ')';
            case '[': return ']';
            case '{': return '}';
            default: return ch;
        }
    }

    /**
     * Examine the source preceding a parser error to see
     * if a more useful error location can be identified.
     * @param script
     * @param errorLine
     * @param errorColumn
     * @param message
     * @return 
     */
    public static Location refine(String script,
            int errorLine, int errorColumn,
            String message) {

        Location original = new Location(
                errorLine, errorColumn, 1, message);

        String[] lines = script.split("\\r\\n|\\n|\\r", -1);

        Deque<Delimiter> stack = new ArrayDeque<>();

        char quote = 0;
        boolean triple = false;
        int quoteLine = 0;
        int quoteColumn = 0;

        Location missingColon = null;

        for (int i = 0; i < lines.length; i++) {

            int line = i + 1;

            if (line > errorLine) {
                break;
            }

            String s = lines[i];
            StringBuilder code = new StringBuilder();

            boolean continuation = false;
            boolean startsStatement =
                    stack.isEmpty() && quote == 0;

            for (int j = 0; j < s.length(); j++) {

                char ch = s.charAt(j);
                int column = j + 1;

                if (line == errorLine
                        && column > errorColumn) {
                    break;
                }

                if (quote != 0) {

                    if (ch == '\\') {
                        if (j == s.length() - 1) {
                            continuation = true;
                        }
                        j++;
                        continue;
                    }

                    if (ch == quote) {
                        if (!triple) {
                            quote = 0;
                        } else if (j + 2 < s.length()
                                && s.charAt(j + 1) == quote
                                && s.charAt(j + 2) == quote) {
                            quote = 0;
                            triple = false;
                            j += 2;
                        }
                    }

                    continue;
                }

                if (ch == '#') {
                    break;
                }

                if (ch == '\'' || ch == '"') {

                    quote = ch;
                    quoteLine = line;
                    quoteColumn = column;

                    triple = j + 2 < s.length()
                            && s.charAt(j + 1) == ch
                            && s.charAt(j + 2) == ch;

                    // Represent the string as a single token.
                    code.append('S');

                    if (triple) {
                        j += 2;
                    }

                    continue;
                }

                if (ch == '(' || ch == '[' || ch == '{') {

                    stack.push(new Delimiter(
                            ch, line, column));

                } else if (ch == ')' || ch == ']'
                        || ch == '}') {

                    if (stack.isEmpty()) {
                        return new Location(
                                line, column, 1,
                                "Unexpected '" + ch + "'");
                    }

                    Delimiter d = stack.peek();

                    if (closing(d.ch) != ch) {
                        return new Location(
                                line, column, 1,
                                "Expected '" + closing(d.ch)
                                + "' to match '" + d.ch
                                + "' on line " + d.line);
                    }

                    stack.pop();
                }

                code.append(ch);
            }

            if (quote != 0 && !triple && !continuation
                    && line < errorLine) {

                return new Location(
                        quoteLine, quoteColumn, 1,
                        "Possibly unterminated string");
            }

            String statement = code.toString().trim();

            if (line < errorLine
                    && startsStatement
                    && stack.isEmpty()
                    && quote == 0
                    && COMPOUND_STATEMENT.matcher(
                            statement).matches()
                    && statement.indexOf(':') == -1
                    && !statement.endsWith("\\")) {

                missingColon = new Location(
                        line,
                        lastNonWhitespaceColumn(s),
                        1,
                        "Possibly missing ':' at end "
                        + "of statement");
            }
        }

        if (quote != 0 && quoteLine < errorLine) {
            return new Location(
                    quoteLine, quoteColumn,
                    triple ? 3 : 1,
                    "Possibly unterminated string");
        }

        if (!stack.isEmpty()) {

            Delimiter d = stack.peek();

            if (d.line < errorLine) {
                return new Location(
                        d.line, d.column, 1,
                        "Possibly missing '"
                        + closing(d.ch)
                        + "' to match '" + d.ch + "'");
            }
        }

        if (missingColon != null) {
            return missingColon;
        }

        return original;
    }

    private static int lastNonWhitespaceColumn(String s) {

        int i = s.length() - 1;

        while (i > 0 && Character.isWhitespace(s.charAt(i))) {
            i--;
        }

        return i + 1;
    }
}