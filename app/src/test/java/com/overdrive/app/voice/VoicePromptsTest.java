package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Only English and Chinese have clip sets; other translated app languages get the earcon, never English speech. */
public class VoicePromptsTest {

    @Test
    public void clipSetFollowsTheAppLanguage() {
        assertEquals("en", VoicePrompts.langOf("en"));
        assertEquals("en", VoicePrompts.langOf("en-US"));
        assertEquals("zh", VoicePrompts.langOf("zh-CN"));
        assertEquals("zh", VoicePrompts.langOf("zh-Hant-TW"));
    }

    @Test
    public void languagesWithoutAClipSetGetNone() {
        assertNull(VoicePrompts.langOf("fr"));
        assertNull(VoicePrompts.langOf("fr-FR"));
        assertNull(VoicePrompts.langOf("de-DE"));
        assertNull(VoicePrompts.langOf(""));
        assertNull(VoicePrompts.langOf(null));
    }

    @Test
    public void untranslatedLanguagesKeepTheEnglishClips() {
        assertEquals("en", VoicePrompts.langOf("pl-PL"));
        assertEquals("en", VoicePrompts.langOf("sv-SE"));
    }
}
