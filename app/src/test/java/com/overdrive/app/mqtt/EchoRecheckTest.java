package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.util.Collections;
import java.util.Set;

/** A command's echo goes straight to the state topic; the car's own reading has to win in the end. */
public class EchoRecheckTest {

    private static final String KEY = "adas_dow";
    private static final Set<String> NOTHING = Collections.emptySet();
    private static final Set<String> THE_KEY = Collections.singleton(KEY);

    private final TelemetryDiffer differ = new TelemetryDiffer();

    @Before
    public void theCarWasOnAndTheCommandSaidOff() throws Exception {
        differ.markAllSent(reading(1), 1_000L);
        differ.markEchoed(KEY, 10_000L);
    }

    private static JSONObject reading(Object value) throws Exception {
        return new JSONObject().put(KEY, value);
    }

    private Set<String> publishedAt(long now, JSONObject reading) {
        differ.recheckEchoes(reading, now);
        Set<String> changed = differ.changedKeys(reading);
        differ.markKeysSent(reading, changed, now);
        return changed;
    }

    @Test
    public void aStateThatNeverChangedIsSentAgain() throws Exception {
        long due = 10_000L + TelemetryDiffer.ECHO_CHECK_MS;
        assertEquals("the reading may still be from before the command", NOTHING, publishedAt(due - 1, reading(1)));
        assertEquals(THE_KEY, publishedAt(due, reading(1)));
        assertEquals("once", NOTHING, publishedAt(due + 5_000L, reading(1)));
    }

    @Test
    public void aStateThatFollowedIsSentWhenItIsRead() throws Exception {
        assertEquals(THE_KEY, publishedAt(30_000L, reading(0)));
    }

    @Test
    public void withoutAReadingTheEchoStays() throws Exception {
        differ.markAllSent(reading(JSONObject.NULL), 2_000L);
        assertEquals(NOTHING, publishedAt(200_000L, reading(JSONObject.NULL)));
        assertEquals(NOTHING, publishedAt(200_000L, new JSONObject()));
    }
}
