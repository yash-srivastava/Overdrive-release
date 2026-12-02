package com.overdrive.app.remoteaccess;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class KeyFobDaemonReceiverTest {
    @Test public void framesAfterTheBaselineKeepTheirReceiveTime() throws Exception {
        KeyFobDaemonReceiver.Frames frames = new KeyFobDaemonReceiver.Frames(3);
        frames.record(8, 1_000L);
        frames.record(4, 23_000L);
        JSONObject state = frames.since(1);
        assertEquals(3, state.getLong("generation"));
        assertEquals(2, state.getLong("latestSequence"));
        JSONArray events = state.getJSONArray("events");
        assertEquals(1, events.length());
        assertEquals(4, events.getJSONObject(0).getInt("rawMask"));
        assertEquals(23_000L, events.getJSONObject(0).getLong("observedAtElapsedMs"));
    }

    @Test public void droppedHistoryShowsAsAGap() throws Exception {
        KeyFobDaemonReceiver.Frames frames = new KeyFobDaemonReceiver.Frames(1);
        for (int i = 0; i < KeyFobDaemonReceiver.HISTORY + 2; i++) frames.record(8, i);
        JSONObject state = frames.since(0);
        assertEquals(KeyFobDaemonReceiver.HISTORY, state.getJSONArray("events").length());
        // The app's baseline was 0, so sequences 1 and 2 were lost.
        assertEquals(3, state.getLong("oldestSequence"));
        JSONObject empty = new KeyFobDaemonReceiver.Frames(1).since(0);
        assertEquals(1, empty.getLong("oldestSequence"));
        assertEquals(0, empty.getJSONArray("events").length());
    }

    @Test public void relayAcceptsOnlyTheMatchingGrantedReply() throws Exception {
        JSONObject receiver = new JSONObject().put("active", true);
        JSONObject reply = new JSONObject().put("command", "remoteAccessKeyFobReceiverResponse")
                .put("requestId", "a").put("revision", 7).put("success", true).put("receiver", receiver);
        assertSame(receiver, KeyFobReceiverRelay.receiver(reply, "a", 7));
        try { KeyFobReceiverRelay.receiver(reply, "b", 7); fail(); } catch (SecurityException expected) { }
        try { KeyFobReceiverRelay.receiver(reply, "a", 8); fail(); } catch (SecurityException expected) { }
        reply.put("success", false);
        try { KeyFobReceiverRelay.receiver(reply, "a", 7); fail(); } catch (IllegalStateException expected) { }
    }
}
