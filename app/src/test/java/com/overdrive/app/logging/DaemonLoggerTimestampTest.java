package com.overdrive.app.logging;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Date;
import java.util.Locale;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

public class DaemonLoggerTimestampTest {
    private static final String PATTERN = "yyyy-MM-dd HH:mm:ss.SSS";

    private DaemonLogger logger;
    private ThreadLocal<LongFunction<String>> timestamps;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() throws Exception {
        logger = DaemonLogger.getInstance("DaemonLoggerTimestampTest");
        Field field = DaemonLogger.class.getDeclaredField("timestampFormat");
        field.setAccessible(true);
        timestamps = (ThreadLocal<LongFunction<String>>) field.get(logger);
    }

    @After
    public void cleanUp() {
        timestamps.remove();
        logger.close();
    }

    private static SimpleDateFormat original(TimeZone zone) {
        SimpleDateFormat format = new SimpleDateFormat(PATTERN, Locale.US);
        format.setTimeZone(zone);
        return format;
    }

    private LongFunction<String> formatter(TimeZone zone) {
        TimeZone saved = TimeZone.getDefault();
        try {
            TimeZone.setDefault(zone);
            timestamps.remove();
            return timestamps.get();
        } finally {
            TimeZone.setDefault(saved);
        }
    }

    @Test
    public void reuseRequiresTheExactMostRecentMillisecondEvenAtLongExtremes() {
        TimeZone utc = TimeZone.getTimeZone("UTC");
        LongFunction<String> actual = formatter(utc);
        SimpleDateFormat expected = original(utc);
        String first = actual.apply(Long.MIN_VALUE);
        assertEquals(expected.format(new Date(Long.MIN_VALUE)), first);
        assertSame(first, actual.apply(Long.MIN_VALUE));

        String next = actual.apply(Long.MIN_VALUE + 1);
        assertEquals(expected.format(new Date(Long.MIN_VALUE + 1)), next);
        assertNotSame(first, next);
        assertSame(next, actual.apply(Long.MIN_VALUE + 1));

        String maximum = actual.apply(Long.MAX_VALUE);
        assertEquals(expected.format(new Date(Long.MAX_VALUE)), maximum);
        assertSame(maximum, actual.apply(Long.MAX_VALUE));
        String rolledBack = actual.apply(Long.MIN_VALUE);
        assertEquals(first, rolledBack);
        assertNotSame(first, rolledBack);
    }

    @Test
    public void everyMillisecondAndBackwardMovementMatchOriginalFormatting() {
        TimeZone zone = new SimpleTimeZone(123, "SubSecondOffset");
        SimpleDateFormat expected = original(zone);
        LongFunction<String> actual = formatter(zone);
        for (long second : new long[]{-1_000L, 0L, 1_767_225_599_000L}) {
            for (int step = 0; step < 1000; step++) {
                long time = second + (step * 379 % 1000);
                assertEquals(expected.format(new Date(time)), actual.apply(time));
            }
        }
    }

    @Test
    public void daylightSavingTransitionsMatchOriginalFormatting() {
        TimeZone zone = TimeZone.getTimeZone("America/Los_Angeles");
        SimpleDateFormat expected = original(zone);
        LongFunction<String> actual = formatter(zone);
        long spring = Instant.parse("2026-03-08T10:00:00Z").toEpochMilli();
        long fall = Instant.parse("2026-11-01T09:00:00Z").toEpochMilli();
        for (long time : new long[]{spring - 1, spring, spring + 999, spring - 1,
                fall - 1, fall, fall + 1, fall - 1}) {
            assertEquals(expected.format(new Date(time)), actual.apply(time));
        }
    }

    @Test
    public void threadsKeepTheirOriginalDefaultTimeZoneAndUseUsDigits() throws Exception {
        TimeZone savedZone = TimeZone.getDefault();
        Locale savedLocale = Locale.getDefault(Locale.Category.FORMAT);
        try {
            TimeZone utc = TimeZone.getTimeZone("UTC");
            TimeZone tokyo = TimeZone.getTimeZone("Asia/Tokyo");
            TimeZone.setDefault(utc);
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG"));
            LongFunction<String> first = timestamps.get();
            assertEquals(original(utc).format(new Date(123)), first.apply(123));

            TimeZone.setDefault(tokyo);
            FutureTask<String> other = new FutureTask<>(() -> timestamps.get().apply(123));
            new Thread(other).start();
            assertEquals(original(tokyo).format(new Date(123)), other.get(5, TimeUnit.SECONDS));
            assertEquals(original(utc).format(new Date(124)), first.apply(124));
        } finally {
            TimeZone.setDefault(savedZone);
            Locale.setDefault(Locale.Category.FORMAT, savedLocale);
        }
    }
}
