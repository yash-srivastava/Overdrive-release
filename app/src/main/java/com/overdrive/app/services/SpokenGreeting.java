package com.overdrive.app.services;

import android.content.Context;
import com.overdrive.app.R;
import com.overdrive.app.genai.GenAiTripBriefing;
import com.overdrive.app.util.AppLocaleContext;
import java.util.Calendar;

/**
 * Resolves the {@code ${greeting}} token in Speak Text: "Good morning", "Good afternoon"
 * or "Good evening" by the head unit's clock, using the same split as the Trip Briefing.
 * Pure for testing; the Context overload reads the app-language strings.
 */
public final class SpokenGreeting {
    private static final String TOKEN = "${greeting}";

    private SpokenGreeting() {}

    public static String apply(String text, int hour, String morning, String afternoon, String evening) {
        if (text == null || !text.contains(TOKEN)) return text;
        String part = GenAiTripBriefing.partOfDay(hour);
        String value = GenAiTripBriefing.PART_MORNING.equals(part) ? morning
                : GenAiTripBriefing.PART_AFTERNOON.equals(part) ? afternoon : evening;
        return text.replace(TOKEN, trimEnd(value));
    }

    public static String apply(Context context, String text) {
        if (text == null || !text.contains(TOKEN)) return text;
        try {
            Context ctx = AppLocaleContext.INSTANCE.of(context);
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            return apply(text, hour, ctx.getString(R.string.speak_greeting_morning),
                    ctx.getString(R.string.speak_greeting_afternoon), ctx.getString(R.string.speak_greeting_evening));
        } catch (Throwable ignored) {
            // Fall back to English rather than reading the token aloud.
            int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
            return apply(text, hour, "Good morning", "Good afternoon", "Good evening");
        }
    }

    private static String trimEnd(String value) {
        if (value == null) return value;
        int end = value.length();
        while (end > 0 && ".!。।".indexOf(value.charAt(end - 1)) >= 0) end--;
        return value.substring(0, end).trim();
    }
}
