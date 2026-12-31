package com.overdrive.app.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Reads Java and Kotlin source for the Service Mode gate tests, which check Android-bound code in its source: a
 * method's body by brace matching, code without comments, and how often a call occurs. Each test reads its own files.
 */
public final class SourceTextForTest {
    private SourceTextForTest() {}

    /** The code of the method that starts at {@code signature}, through its closing brace, without comments. */
    public static String body(String source, String signature) {
        String code = withoutComments(source);
        int start = code.indexOf(signature);
        assertTrue("missing: " + signature, start >= 0);
        assertEquals("not unique: " + signature, start, code.lastIndexOf(signature));
        int depth = 0;
        for (int i = code.indexOf('{', start); i >= 0 && i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '"' || c == '\'') {
                i = endOfLiteral(code, i);
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return code.substring(start, i + 1);
            }
        }
        throw new AssertionError("unbalanced: " + signature);
    }

    /** {@code source} without its line and block comments; string and char literals are kept as they are. */
    public static String withoutComments(String source) {
        StringBuilder code = new StringBuilder(source.length());
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '"' || c == '\'') {
                int end = endOfLiteral(source, i);
                code.append(source, i, end + 1);
                i = end;
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '/') {
                int lineEnd = source.indexOf('\n', i);
                i = (lineEnd < 0 ? source.length() : lineEnd) - 1;
            } else if (c == '/' && i + 1 < source.length() && source.charAt(i + 1) == '*') {
                int commentEnd = source.indexOf("*/", i + 2);
                i = commentEnd < 0 ? source.length() : commentEnd + 1;
            } else {
                code.append(c);
            }
        }
        return code.toString();
    }

    /** How often {@code needle} occurs in {@code text}, without overlaps. */
    public static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) n++;
        return n;
    }

    private static int endOfLiteral(String source, int open) {
        char quote = source.charAt(open);
        for (int i = open + 1; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') i++;
            else if (c == quote) return i;
        }
        throw new AssertionError("unterminated literal at " + open);
    }
}
