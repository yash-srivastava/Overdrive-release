package com.overdrive.app.genai;

import com.overdrive.app.server.Messages;

/** User-facing GenAI text from server-i18n, in the app language. */
public final class GenAiText {

    private GenAiText() {
    }

    /**
     * The catalog text for {@code key}, or {@code english} when no catalog has it: Messages
     * returns the key itself in JVM tests and at boot, before the new catalog is extracted.
     */
    public static String get(String key, String english, Object... args) {
        try {
            String value = Messages.get(key, args);
            return value == null || value.isEmpty() || key.equals(value) ? english : value;
        } catch (Throwable ignored) {
            return english;
        }
    }
}
