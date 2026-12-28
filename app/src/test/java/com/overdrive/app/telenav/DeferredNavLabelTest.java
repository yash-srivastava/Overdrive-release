package com.overdrive.app.telenav;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Untrusted destination text (Muse's labels, map search names) as the card shows it. */
public class DeferredNavLabelTest {

    private static String clean(String s) {
        return DeferredNavEntry.cleanText(s, DeferredNavEntry.MAX_LABEL);
    }

    @Test
    public void plainTextIsKept() {
        assertEquals("Dentist", clean("Dentist"));
        assertEquals("Caf\u00E9 \u6771\u4EAC\u99C5 \u041C\u043E\u0441\u043A\u0432\u0430",
                clean("Caf\u00E9 \u6771\u4EAC\u99C5 \u041C\u043E\u0441\u043A\u0432\u0430"));
        // Markup is text: the card never interprets it.
        assertEquals("<script>alert(1)</script> & 'x'", clean("<script>alert(1)</script> & 'x'"));
    }

    @Test
    public void controlCharactersAndLineBreaksBecomeOneSpace() {
        assertEquals("Dentist 3pm", clean("\n\tDentist\r\n\u0007 3pm\u0000\u001b"));
        assertEquals("a b", clean("a  b"));
        assertEquals("a b", clean("a\u0085\u009bb"));
        assertEquals("a b", clean("a \u3000 b"));
        assertEquals("a b", clean("a\u2028\u2029b"));
    }

    @Test
    public void invisibleFormattingIsDropped() {
        // Bidi overrides, isolates and marks can't reorder what the driver reads.
        assertEquals("abc", clean("a\u202Eb\u2066c\u2069\u200E\u200F\u202C"));
        assertEquals("cod.exe", clean("\u202Ecod.exe"));
        // Zero-width space, word joiner, BOM, soft hyphen, private use.
        assertEquals("abc", clean("a\u200Bb\u2060\uFEFFc\u00AD\uE000"));
    }

    @Test
    public void joinersStayForScriptsAndEmoji() {
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
        assertEquals(family, clean(family));
        String persian = "\u0645\u06CC\u200C\u0631\u0648\u0645";
        assertEquals(persian, clean(persian));
    }

    @Test
    public void nothingVisibleIsEmpty() {
        assertEquals("", clean(null));
        assertEquals("", clean(""));
        assertEquals("", clean(" \n\t "));
        assertEquals("", clean("\u200D\u200C\u200B"));
        assertEquals("", DeferredNavEntry.cleanText("x", 0));
    }

    @Test
    public void longTextIsCappedWithAnEllipsis() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 100; i++) s.append('a');
        String capped = clean(s.toString());
        assertEquals(60, capped.length());
        assertTrue(capped.endsWith("\u2026"));
        StringBuilder exact = new StringBuilder();
        for (int i = 0; i < 60; i++) exact.append('b');
        assertEquals(exact.toString(), clean(exact.toString()));
        // No space before the ellipsis.
        assertEquals("ab\u2026", DeferredNavEntry.cleanText("ab cdef", 4));
    }

    @Test
    public void surrogatePairsAreNeverSplit() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 70; i++) s.append("\uD83D\uDE97"); // a car emoji, two chars
        String capped = clean(s.toString());
        assertEquals(60, capped.codePointCount(0, capped.length()));
        for (int i = 0; i < capped.length(); i++) {
            if (Character.isHighSurrogate(capped.charAt(i))) {
                assertTrue(Character.isLowSurrogate(capped.charAt(i + 1)));
            }
        }
        assertEquals("ab", clean("a\uD800b")); // a lone surrogate is dropped
    }

    @Test
    public void placeTextHasItsOwnCap() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 300; i++) s.append('p');
        assertEquals(DeferredNavEntry.MAX_PLACE,
                DeferredNavEntry.cleanText(s.toString(), DeferredNavEntry.MAX_PLACE).length());
    }
}
