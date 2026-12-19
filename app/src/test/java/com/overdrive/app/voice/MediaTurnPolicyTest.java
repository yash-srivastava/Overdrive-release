package com.overdrive.app.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The duck-vs-pause-vs-nothing decision a command turn makes about media on the cabin speakers,
 * where "media is playing" comes from (the daemon's media sessions, isMusicActive() only when the
 * daemon cannot see them), the rule that only media the engine paused is ever resumed, and when a
 * pause counts as confirmed.
 */
public class MediaTurnPolicyTest {

    @Test
    public void activeMediaIsPausedWhenTheUserAllowsIt() {
        assertEquals(MediaTurnPolicy.Focus.PAUSE, MediaTurnPolicy.forTurn(true, true, true));
    }

    @Test
    public void activeMediaIsOnlyDuckedWhenTheToggleIsOff() {
        assertEquals(MediaTurnPolicy.Focus.DUCK, MediaTurnPolicy.forTurn(true, true, false));
    }

    @Test
    public void silenceKeepsTodaysDuckRegardlessOfTheToggle() {
        assertEquals(MediaTurnPolicy.Focus.DUCK, MediaTurnPolicy.forTurn(true, false, true));
        assertEquals(MediaTurnPolicy.Focus.DUCK, MediaTurnPolicy.forTurn(true, false, false));
    }

    @Test
    public void withoutAnAudioManagerNothingIsRequestedOrPaused() {
        assertEquals(MediaTurnPolicy.Focus.NONE, MediaTurnPolicy.forTurn(false, true, true));
        assertEquals(MediaTurnPolicy.Focus.NONE, MediaTurnPolicy.forTurn(false, false, true));
    }

    @Test
    public void theDaemonsSessionStateDecidesAndIsMusicActiveOnlyWhenItCannotSee() {
        // Field log 2026-10-11: isMusicActive() stayed true while the player was paused.
        assertFalse(MediaTurnPolicy.mediaPlaying("session", false, true));
        assertFalse(MediaTurnPolicy.mediaPlaying("dumpsys", false, true));
        assertTrue(MediaTurnPolicy.mediaPlaying("session", true, false));
        assertTrue(MediaTurnPolicy.mediaPlaying("dumpsys", true, false));
        // The daemon cannot see the sessions: today's isMusicActive() decides.
        assertTrue(MediaTurnPolicy.mediaPlaying("unknown", false, true));
        assertFalse(MediaTurnPolicy.mediaPlaying("unknown", true, false));
        assertTrue(MediaTurnPolicy.mediaPlaying(null, false, true));
    }

    @Test
    public void newMediaIsHeldOnlyWhenTheSourceIsKnownPlayingAndNothingHolds() {
        assertTrue(MediaTurnPolicy.holdsNewMedia("session", true, false));
        assertTrue(MediaTurnPolicy.holdsNewMedia("dumpsys", true, false));
        // Not playing: nothing to hold.
        assertFalse(MediaTurnPolicy.holdsNewMedia("session", false, false));
        assertFalse(MediaTurnPolicy.holdsNewMedia("dumpsys", false, false));
        // Unknown or no source: the daemon cannot see the media sessions at all.
        assertFalse(MediaTurnPolicy.holdsNewMedia("unknown", true, false));
        assertFalse(MediaTurnPolicy.holdsNewMedia(null, true, false));
        // Already held: the existing hold keeps the volume down.
        assertFalse(MediaTurnPolicy.holdsNewMedia("session", true, true));
        assertEquals("started_in_turn", MediaTurnPolicy.NEW_MEDIA_HOLD_REASON);
    }

    @Test
    public void onlyADifferentPlayingPackageReplacesThePausedMedia() {
        // Another package playing replaces the paused one: the resume is no longer owed.
        assertTrue(MediaTurnPolicy.replacesPausedMedia("com.a", "com.b"));
        // No package was paused (null or ""): a known playing one replaces it.
        assertTrue(MediaTurnPolicy.replacesPausedMedia(null, "com.a"));
        assertTrue(MediaTurnPolicy.replacesPausedMedia("", "com.a"));
        // The same package playing again (a late pause confirmation) keeps the debt.
        assertFalse(MediaTurnPolicy.replacesPausedMedia("com.a", "com.a"));
        // The playing package is unknown (null or ""): nothing replaces the paused one.
        assertFalse(MediaTurnPolicy.replacesPausedMedia("com.a", null));
        assertFalse(MediaTurnPolicy.replacesPausedMedia("com.a", ""));
        assertFalse(MediaTurnPolicy.replacesPausedMedia(null, null));
    }

    @Test
    public void mediaVolumeIsLoweredOnlyWithTheToggleOffAndMediaPlaying() {
        assertTrue(MediaTurnPolicy.lowersVolume(true, false, true, false));
        assertFalse(MediaTurnPolicy.lowersVolume(false, false, true, false));
        assertFalse(MediaTurnPolicy.lowersVolume(true, true, true, false));
        assertFalse(MediaTurnPolicy.lowersVolume(true, false, false, false));
        assertFalse(MediaTurnPolicy.lowersVolume(true, false, true, true));
        assertFalse(MediaTurnPolicy.lowersVolume(false, true, false, true));
    }

    @Test
    public void onlyMediaTheEnginePausedIsResumedAndOnlyWhenTheUserWantsItBack() {
        assertTrue(MediaTurnPolicy.shouldResume(true, true));
        assertFalse(MediaTurnPolicy.shouldResume(true, false));
        assertFalse(MediaTurnPolicy.shouldResume(false, true));
        assertFalse(MediaTurnPolicy.shouldResume(false, false));
    }

    @Test
    public void aPauseIsConfirmedOnlyByAVisibleSessionThatStoppedPlaying() {
        assertTrue(MediaTurnPolicy.pauseConfirmed("session", false));
        assertTrue(MediaTurnPolicy.pauseConfirmed("dumpsys", false));
        assertFalse(MediaTurnPolicy.pauseConfirmed("session", true));
        assertFalse(MediaTurnPolicy.pauseConfirmed("unknown", false));
        assertFalse(MediaTurnPolicy.pauseConfirmed(null, false));
    }

    @Test
    public void theConfirmationIsBoundedAndTheDiagnosticCodesAreDistinct() {
        assertEquals(400, MediaTurnPolicy.CONFIRM_POLL_MS);
        assertEquals(150, MediaTurnPolicy.SPEAKER_DECAY_MS);
        assertTrue(MediaTurnPolicy.CONFIRM_POLL_INTERVAL_MS < MediaTurnPolicy.CONFIRM_POLL_MS);
        assertTrue(MediaTurnPolicy.PAUSE_REPLY_WAIT_MS <= 1000);
        assertEquals(-1, MediaTurnPolicy.PAUSE_UNCONFIRMED);
        assertTrue(MediaTurnPolicy.PAUSE_NONE < MediaTurnPolicy.PAUSE_UNCONFIRMED);
        assertEquals("unknown", MediaTurnPolicy.SOURCE_UNKNOWN);
    }
}
