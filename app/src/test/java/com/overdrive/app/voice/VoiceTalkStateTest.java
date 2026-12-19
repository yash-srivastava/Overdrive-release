package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.voice.ui.VoiceOrbView;
import com.overdrive.rails.bar.VoiceTalk;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The launcher's talk buttons read a turn's phase from the overlay every turn shows: what it shows is what they show,
 * a finish or a hide is the end of the turn, and the level reaches the link only while the turn listens.
 */
public class VoiceTalkStateTest {
    private final List<Float> sunk = new ArrayList<>();
    private int heard;

    @Before
    public void setUp() {
        VoiceTalkState.resetForTest();
        VoiceTalkState.setListener(() -> heard++);
        VoiceTalkState.setLevelSink(sunk::add);
    }

    @After
    public void tearDown() {
        VoiceTalkState.setListener(null);
        VoiceTalkState.setLevelSink(null);
        VoiceTalkState.resetForTest();
    }

    @Test
    public void eachOrbStateIsATalkPhase() {
        assertEquals(VoiceTalk.LISTENING, VoiceTalkState.phaseFor(VoiceOrbView.STATE_LISTENING));
        assertEquals(VoiceTalk.THINKING, VoiceTalkState.phaseFor(VoiceOrbView.STATE_THINKING));
        assertEquals(VoiceTalk.SPEAKING, VoiceTalkState.phaseFor(VoiceOrbView.STATE_SPEAKING));
        // a confirmation or a refusal shown mid-turn is the assistant answering
        assertEquals(VoiceTalk.SPEAKING, VoiceTalkState.phaseFor(VoiceOrbView.STATE_SUCCESS));
        assertEquals(VoiceTalk.SPEAKING, VoiceTalkState.phaseFor(VoiceOrbView.STATE_ERROR));
        assertEquals(VoiceTalk.IDLE, VoiceTalkState.phase());
        VoiceTalkState.shown(VoiceOrbView.STATE_THINKING);
        assertEquals(VoiceTalk.THINKING, VoiceTalkState.phase());
    }

    @Test
    public void aFinishOrHideIsIdle() {
        VoiceTalkState.shown(VoiceOrbView.STATE_LISTENING);
        VoiceTalkState.ended();
        assertEquals(VoiceTalk.IDLE, VoiceTalkState.phase());
    }

    @Test
    public void theListenerHearsOnlyChanges() {
        VoiceTalkState.shown(VoiceOrbView.STATE_LISTENING);
        VoiceTalkState.shown(VoiceOrbView.STATE_LISTENING);
        assertEquals(1, heard);
        VoiceTalkState.ended();
        assertEquals(2, heard);
        VoiceTalkState.ended();
        assertEquals(2, heard);
    }

    @Test
    public void levelsReachTheSinkOnlyWhileListening() {
        VoiceTalkState.shown(VoiceOrbView.STATE_THINKING);
        VoiceTalkState.level(0.4f);
        assertEquals(0, sunk.size());
        VoiceTalkState.shown(VoiceOrbView.STATE_LISTENING);
        VoiceTalkState.level(0.6f);
        assertEquals(1, sunk.size());
        assertEquals(0.6f, sunk.get(0), 0f);
        assertEquals(0.6f, VoiceTalkState.lastLevel(), 0f);
        // out of range is clamped
        VoiceTalkState.level(3f);
        assertEquals(1f, VoiceTalkState.lastLevel(), 0f);
        // leaving listening lets the level go
        VoiceTalkState.shown(VoiceOrbView.STATE_SPEAKING);
        assertEquals(0f, VoiceTalkState.lastLevel(), 0f);
    }

    @Test
    public void offAndUnavailableWinOverThePhase() {
        assertEquals(VoiceTalk.OFF, VoiceTalkState.of(false, true, VoiceTalk.LISTENING));
        assertEquals(VoiceTalk.OFF, VoiceTalkState.of(false, false, VoiceTalk.IDLE));
        assertEquals(VoiceTalk.UNAVAILABLE, VoiceTalkState.of(true, false, VoiceTalk.IDLE));
        assertEquals(VoiceTalk.UNAVAILABLE, VoiceTalkState.of(true, false, VoiceTalk.LISTENING));
        assertEquals(VoiceTalk.THINKING, VoiceTalkState.of(true, true, VoiceTalk.THINKING));
        assertEquals(VoiceTalk.IDLE, VoiceTalkState.of(true, true, VoiceTalk.IDLE));
    }
}
