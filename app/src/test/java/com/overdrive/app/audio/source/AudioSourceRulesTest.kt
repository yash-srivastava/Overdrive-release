package com.overdrive.app.audio.source

import com.overdrive.rails.widgets.AudioSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audiosrc: core's audio-source rules: which sources a head unit has (and in what order), why one can't play now, which
 * one plays, the next one the key moves to, and how the radio's frequency reads.
 */
class AudioSourceRulesTest {
    private fun dilink3() = AudioSourceRules.Car().apply {
        mediaCentre = true
        dab = "none"
        carplay = "com.byd.carplay.ui"
        androidAuto = "com.byd.androidauto"
        carplayPhone = AudioSourceRules.NO
        androidAutoPhone = AudioSourceRules.NO
        bluetoothAudio = AudioSourceRules.YES
        apps += AudioSourceRules.App("com.example.tunes", "Tunes")
        apps += AudioSourceRules.App("com.example.casts", "Ambient casts")
    }

    private fun ids(car: AudioSourceRules.Car) = AudioSourceRules.sources(car).map { it.id }

    @Test
    fun aDiLink3HeadUnitListsTheCarsOwnSourcesThenTheProjectionsThenAppsByName() {
        assertEquals(listOf("radio", "bluetooth", "usb", "local", "carplay", "androidauto", "app:com.example.casts", "app:com.example.tunes"),
            ids(dilink3()))
    }

    @Test
    fun dabShowsOnlyWhereTheFirmwareSaysATunerIsFittedAndPlaysThroughItsOwnPlayerWhenNamed() {
        assertFalse("dab" in ids(dilink3()))
        val centre = dilink3().apply { dab = "dab2" }
        val inCentre = AudioSourceRules.sources(centre).first { it.id == "dab" }
        assertEquals(AudioSourceRules.MEDIA_CENTRE, inCentre.pkg)
        assertEquals(1, ids(centre).indexOf("dab"))
        val app = dilink3().apply { dab = "dab1"; dabApp = AudioSourceRules.DAB_APP }
        assertEquals(AudioSourceRules.DAB_APP, AudioSourceRules.sources(app).first { it.id == "dab" }.pkg)
        assertFalse(AudioSourceRules.dabFitted(null))
        assertFalse(AudioSourceRules.dabFitted(""))
        assertFalse(AudioSourceRules.dabFitted("NONE"))
        assertTrue(AudioSourceRules.dabFitted("dab1"))
    }

    @Test
    fun withoutTheMediaCentreOnlyTheProjectionsAndAppsShow() {
        val di5 = AudioSourceRules.Car().apply {
            carplay = "com.ts.carplay.app"
            apps += AudioSourceRules.App("com.example.tunes", "Tunes")
        }
        assertEquals(listOf("carplay", "app:com.example.tunes"), ids(di5))
        // DiLink 5's receiver doesn't say whether a phone is on it: it stays choosable
        assertEquals(AudioSources.READY, AudioSourceRules.sources(di5)[0].ready)
    }

    @Test
    fun aSourceThatCantPlayNowSaysWhyAndAnUnreadOneStaysChoosable() {
        val car = dilink3().apply { bluetoothAudio = AudioSourceRules.NO; usb = AudioSourceRules.UNKNOWN; carplayPhone = AudioSourceRules.YES }
        val by = AudioSourceRules.sources(car).associateBy { it.id }
        assertEquals(AudioSources.NO_PHONE, by.getValue("bluetooth").ready)
        assertEquals(AudioSources.READY, by.getValue("usb").ready)
        assertEquals(AudioSources.READY, by.getValue("carplay").ready)
        assertEquals(AudioSources.NO_PROJECTION, by.getValue("androidauto").ready)
        assertEquals(AudioSources.NO_DRIVE, AudioSourceRules.sources(car.apply { usb = AudioSourceRules.NO }).first { it.id == "usb" }.ready)
    }

    @Test
    fun theCarsOwnPlayersAndCoreItselfAreNeverListedAsApps() {
        val car = dilink3().apply {
            apps += AudioSourceRules.App(AudioSourceRules.MEDIA_CENTRE, "Media")
            apps += AudioSourceRules.App("com.byd.carplay.ui", "CarPlay")
            apps += AudioSourceRules.App("com.android.bluetooth", "Bluetooth")
            apps += AudioSourceRules.App("com.overdrive.app", "OverDrive")
            apps += AudioSourceRules.App("com.example.tunes", "Tunes again")
        }
        val apps = AudioSourceRules.sources(car).filter { it.kind == AudioSources.APP }
        assertEquals(listOf("com.example.casts", "com.example.tunes"), apps.map { it.pkg })
    }

    @Test
    fun anAppHoldingASessionIsASourceByItsNameWhateverItsManifestDeclares() {
        // BYD's preinstalled streaming build declares no browser, music category or media button receiver
        val car = dilink3().apply {
            sessions += AudioSourceRules.Session("com.vivid.music.byd", true, "Midnight City", "Spotify")
            sessions += AudioSourceRules.Session("com.example.unlaunchable", false, "Track", null) // not offered here
            sessions += AudioSourceRules.Session(AudioSourceRules.MEDIA_CENTRE, false, "Phone track", "Media")
            sessions += AudioSourceRules.Session("com.byd.carplay.ui", false, "Song", "CarPlay")
            sessions += AudioSourceRules.Session("com.example.tunes", false, "Track", "Tunes") // listed once
        }
        val apps = AudioSourceRules.sources(car).filter { it.kind == AudioSources.APP }
        assertEquals(listOf("app:com.example.casts", "app:com.vivid.music.byd", "app:com.example.tunes"), apps.map { it.id })
        assertEquals("Spotify", apps[1].label)
        assertEquals("com.vivid.music.byd", apps[1].pkg)
        // so the source that plays is one the picker has, by its name
        val c = AudioSourceRules.current(car, null)
        assertEquals("app:com.vivid.music.byd", c.id)
        assertTrue(AudioSourceRules.sources(car).any { it.id == c.id })
    }

    @Test
    fun whenTheAppsDontAllFitTheOnesWithASessionStay() {
        val car = dilink3().apply {
            for (i in 0 until 40) apps += AudioSourceRules.App("com.example.app$i", "App $i")
            sessions += AudioSourceRules.Session("com.telenav.scoutivi.spotify.byd", false, "Track", "Spotify")
        }
        val list = AudioSourceRules.sources(car)
        assertEquals(AudioSources.MAX, list.size)
        assertTrue(list.any { it.id == "app:com.telenav.scoutivi.spotify.byd" })
        // still by name among the apps
        val names = list.filter { it.kind == AudioSources.APP }.map { it.label!! }
        assertEquals(names.sortedWith(String.CASE_INSENSITIVE_ORDER), names)
    }

    @Test
    fun bydsStreamingBuildsAreKnownMusicAppsBeforeTheyHoldASession() {
        assertTrue("com.vivid.music.byd" in AudioSourceRules.BYD_PLAYERS)
        assertTrue("com.telenav.scoutivi.spotify.byd" in AudioSourceRules.BYD_PLAYERS)
        assertFalse(AudioSourceRules.BYD_PLAYERS.any { AudioSourceRules.systemPlayer(it) || !AudioSources.validPackage(it) })
    }

    @Test
    fun aPlayerBufferingConnectingOrSkippingToATrackPlays() {
        for (st in intArrayOf(android.media.session.PlaybackState.STATE_PLAYING, android.media.session.PlaybackState.STATE_BUFFERING,
                android.media.session.PlaybackState.STATE_CONNECTING, android.media.session.PlaybackState.STATE_SKIPPING_TO_NEXT,
                android.media.session.PlaybackState.STATE_SKIPPING_TO_PREVIOUS, android.media.session.PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM,
                android.media.session.PlaybackState.STATE_FAST_FORWARDING, android.media.session.PlaybackState.STATE_REWINDING)) {
            assertTrue("state $st", AudioSources.plays(st))
        }
        for (st in intArrayOf(android.media.session.PlaybackState.STATE_NONE, android.media.session.PlaybackState.STATE_PAUSED,
                android.media.session.PlaybackState.STATE_STOPPED, android.media.session.PlaybackState.STATE_ERROR, -1)) {
            assertFalse("state $st", AudioSources.plays(st))
        }
    }

    @Test
    fun aPlayingSessionWinsInAndroidsOrder() {
        val car = dilink3().apply {
            sessions += AudioSourceRules.Session("com.example.casts", false, "Episode 4")
            sessions += AudioSourceRules.Session("com.example.tunes", true, "Track")
            bydType = AudioSourceRules.TYPE_FM; bydPlay = 1
        }
        val c = AudioSourceRules.current(car, null)
        assertEquals("app:com.example.tunes", c.id)
        assertTrue(c.playing)
        assertEquals("session", c.why)
        assertEquals("com.example.tunes", AudioSourceRules.player(c.id, car))
    }

    @Test
    fun theRadioPlayingWithNoSessionIsReadFromBydsMediaCentre() {
        val car = dilink3().apply {
            sessions += AudioSourceRules.Session("com.example.tunes", false, "Paused track")
            bydType = AudioSourceRules.TYPE_FM; bydPlay = AudioSourceRules.BYD_PLAYING
            radioBand = 1; radioFreq = 101_300
        }
        val c = AudioSourceRules.current(car, "app:com.example.tunes")
        assertEquals("radio", c.id)
        assertTrue(c.playing)
        assertEquals("FM 101.3", c.detail)
        assertNull(AudioSourceRules.player(c.id, car))
    }

    @Test
    fun aSourceTheDriverChangedInBydsScreenOutranksAPausedPlayer() {
        val car = dilink3().apply {
            sessions += AudioSourceRules.Session("com.example.tunes", false, "Paused track")
            bydType = AudioSourceRules.TYPE_BT
        }
        assertEquals("app:com.example.tunes", AudioSourceRules.current(car, null).id)
        car.bydLatest = true
        val c = AudioSourceRules.current(car, null)
        assertEquals("bluetooth", c.id)
        assertFalse(c.playing)
        assertEquals("byd-latest", c.why)
    }

    @Test
    fun withNothingPlayingTheMostRecentPausedPlayerThenBydsModeThenTheLastDecisionStand() {
        val paused = dilink3().apply { sessions += AudioSourceRules.Session("com.byd.carplay.ui", false, "Song") }
        assertEquals("carplay", AudioSourceRules.current(paused, null).id)
        val mode = dilink3().apply { bydMode = AudioSourceRules.MODE_RADIO }
        assertEquals("byd-mode", AudioSourceRules.current(mode, null).why)
        assertEquals("radio", AudioSourceRules.current(mode, null).id)
        val nothing = dilink3()
        val kept = AudioSourceRules.current(nothing, "usb")
        assertEquals("usb", kept.id)
        assertFalse(kept.live)
        assertNull(AudioSourceRules.current(nothing, null).id)
    }

    @Test
    fun theSourceThatPlayedLastStandsWhileNothingPlaysOverBydsResumeAndALeftoverSession() {
        val last = AudioSourceRules.Remembered("app:com.example.tunes", AudioSources.BLUETOOTH)
        val car = dilink3().apply {
            bydMode = AudioSourceRules.MODE_BLUETOOTH_MUSIC
            sessions += AudioSourceRules.Session("com.example.casts", false, "Episode 4")
        }
        assertEquals("app:com.example.casts", AudioSourceRules.current(car, null).id)
        val c = AudioSourceRules.current(car, null, last)
        assertEquals("app:com.example.tunes", c.id)
        assertFalse(c.playing)
        assertFalse("remembered, not read from the car", c.live)
        assertEquals("remembered", c.why)
        assertEquals("bluetooth", AudioSourceRules.current(dilink3().apply { bydMode = AudioSourceRules.MODE_BLUETOOTH_MUSIC }, null).id)
    }

    @Test
    fun anythingPlayingOutranksTheSourceThatPlayedLast() {
        val last = AudioSourceRules.Remembered("app:com.example.tunes", null)
        val app = dilink3().apply { sessions += AudioSourceRules.Session("com.example.casts", true, "Episode 4") }
        assertEquals("app:com.example.casts", AudioSourceRules.current(app, null, last).id)
        val radio = dilink3().apply { bydType = AudioSourceRules.TYPE_FM; bydPlay = AudioSourceRules.BYD_PLAYING }
        val c = AudioSourceRules.current(radio, null, last)
        assertEquals("radio", c.id)
        assertTrue(c.playing)
    }

    @Test
    fun bydsSourceChangedSinceTheOneThatPlayedLastStartedOutranksIt() {
        val last = AudioSourceRules.Remembered("app:com.example.tunes", AudioSources.BLUETOOTH)
        val same = dilink3().apply { bydType = AudioSourceRules.TYPE_BT; bydLatest = true }
        assertEquals("a callback from BYD still on its source changes nothing", "app:com.example.tunes",
            AudioSourceRules.current(same, null, last).id)
        val moved = dilink3().apply { bydType = AudioSourceRules.TYPE_FM; bydLatest = true }
        val c = AudioSourceRules.current(moved, null, last)
        assertEquals("radio", c.id)
        assertEquals("byd-latest", c.why)
        // not since core started: what BYD's media centre would resume doesn't outrank it
        assertEquals("app:com.example.tunes", AudioSourceRules.current(dilink3().apply { bydType = AudioSourceRules.TYPE_FM }, null, last).id)
    }

    @Test
    fun aSourceThatPlayedLastButCantPlayNowOrIsGoneDoesntStand() {
        val car = dilink3().apply { bydMode = AudioSourceRules.MODE_RADIO }
        val noPhone = AudioSourceRules.current(car, null, AudioSourceRules.Remembered("carplay", null))
        assertEquals("radio", noPhone.id)
        assertEquals("byd-mode", noPhone.why)
        assertEquals("radio", AudioSourceRules.current(car, null, AudioSourceRules.Remembered("app:com.example.removed", null)).id)
        assertNull(AudioSourceRules.recalled(car, null))
    }

    @Test
    fun bydsOwnSourceThatPlayedLastStandsOnlyWhileBydsMediaCentreReadsIt() {
        val last = AudioSourceRules.Remembered("radio", "radio")
        val onIt = dilink3().apply {
            bydMode = AudioSourceRules.MODE_RADIO
            sessions += AudioSourceRules.Session("com.example.casts", false, "Episode 4")
        }
        val c = AudioSourceRules.current(onIt, null, last)
        assertEquals("radio", c.id)
        assertEquals("remembered", c.why)
        assertTrue("BYD reads it too", c.live)
        val elsewhere = dilink3().apply { bydType = AudioSourceRules.TYPE_BT }
        assertEquals("bluetooth", AudioSourceRules.current(elsewhere, null, last).id)
        assertEquals("radio", AudioSourceRules.current(dilink3(), null, last).id) // BYD reads no source yet
    }

    @Test
    fun withoutBydsMediaCentreTheSourceThatPlayedLastStandsInsteadOfNone() {
        val di5 = AudioSourceRules.Car().apply { apps += AudioSourceRules.App("com.example.tunes", "Tunes") }
        assertNull(AudioSourceRules.current(di5, null).id)
        val c = AudioSourceRules.current(di5, null, AudioSourceRules.Remembered("app:com.example.tunes", null))
        assertEquals("app:com.example.tunes", c.id)
        assertFalse(c.playing)
    }

    @Test
    fun aKeptSourceReadsBackOnlyAsASourceId() {
        assertNull(AudioSourceRules.Remembered.of(null, null))
        assertNull(AudioSourceRules.Remembered.of("speakers", "radio"))
        assertNull(AudioSourceRules.Remembered.of("app:", null))
        val r = AudioSourceRules.Remembered.of("app:com.example.tunes", "nonsense")!!
        assertEquals("app:com.example.tunes", r.id)
        assertNull(r.byd)
        assertEquals(AudioSourceRules.Remembered("usb", "usb"), AudioSourceRules.Remembered.of("usb", "usb"))
    }

    @Test
    fun sessionsMapToTheirSources() {
        val car = dilink3().apply { dabApp = AudioSourceRules.DAB_APP }
        assertEquals("carplay", AudioSourceRules.sourceOf("com.byd.carplay.ui", car))
        assertEquals("carplay", AudioSourceRules.sourceOf("com.ts.carplay.app", car))
        assertEquals("androidauto", AudioSourceRules.sourceOf("com.google.android.projection.sink", car))
        assertEquals("bluetooth", AudioSourceRules.sourceOf("com.android.bluetooth", car))
        assertEquals("dab", AudioSourceRules.sourceOf(AudioSourceRules.DAB_APP, car))
        assertEquals("app:com.example.tunes", AudioSourceRules.sourceOf("com.example.tunes", car))
        assertNull(AudioSourceRules.sourceOf("com.overdrive.launcher", car))
        assertNull(AudioSourceRules.sourceOf("", car))
        // the media centre's own session: its type, else its mode, else the media centre as such
        assertEquals("usb", AudioSourceRules.sourceOf(AudioSourceRules.MEDIA_CENTRE, car.apply { bydType = AudioSourceRules.TYPE_USB_AUDIO }))
        assertEquals("media", AudioSourceRules.sourceOf(AudioSourceRules.MEDIA_CENTRE, AudioSourceRules.Car()))
    }

    @Test
    fun bydsTypeIsFinerThanItsModeAndAnUnofferedOneIsTheMediaCentreAsSuch() {
        assertEquals("radio", AudioSourceRules.bydSource(AudioSourceRules.TYPE_AM, -1))
        assertEquals("dab", AudioSourceRules.bydSource(AudioSourceRules.TYPE_DAB, AudioSourceRules.MODE_MUSIC))
        assertEquals("local", AudioSourceRules.bydSource(AudioSourceRules.TYPE_LOCAL_AUDIO, AudioSourceRules.MODE_MUSIC))
        assertEquals("media", AudioSourceRules.bydSource(AudioSourceRules.TYPE_SD_AUDIO, -1))
        assertEquals("bluetooth", AudioSourceRules.bydSource(-1, AudioSourceRules.MODE_BLUETOOTH_MUSIC))
        assertEquals("dab", AudioSourceRules.bydSource(-1, AudioSourceRules.MODE_DAB))
        assertEquals("media", AudioSourceRules.bydSource(-1, AudioSourceRules.MODE_MUSIC))
        assertNull(AudioSourceRules.bydSource(-1, -1))
    }

    @Test
    fun theNextSourceSkipsWhatCantPlayOrCantBeStartedAndCycles() {
        val list = AudioSourceRules.sources(dilink3().apply { bluetoothAudio = AudioSourceRules.NO })
        val all = AudioSourceRules.Startable { true }
        assertEquals("usb", AudioSourceRules.next(list, "radio", all)) // Bluetooth has no phone
        assertEquals("radio", AudioSourceRules.next(list, "app:com.example.tunes", all)) // wraps
        assertEquals("radio", AudioSourceRules.next(list, null, all))
        val ownOnly = AudioSourceRules.Startable { it.kind != AudioSources.APP && !AudioSources.projection(it.kind) }
        assertEquals("radio", AudioSourceRules.next(list, "local", ownOnly))
        assertNull(AudioSourceRules.next(list, "radio", AudioSourceRules.Startable { it.id == "radio" }))
        assertNull(AudioSourceRules.next(emptyList(), "radio", all))
    }

    @Test
    fun theRadioReadsAsTheCarShowsItInWhateverUnitTheFirmwareReports() {
        assertEquals("FM 101.3", AudioSourceRules.radioText(1, 101_300)) // kHz
        assertEquals("FM 101.3", AudioSourceRules.radioText(1, 10_130)) // tens of kHz
        assertEquals("FM 101.3", AudioSourceRules.radioText(1, 1_013)) // hundreds of kHz
        assertEquals("FM 87.55", AudioSourceRules.radioText(1, 87_550))
        assertEquals("FM 98.0", AudioSourceRules.radioText(1, 98_000))
        assertEquals("AM 774", AudioSourceRules.radioText(2, 774))
        assertEquals("AM 774", AudioSourceRules.radioText(2, 774_000)) // Hz
        assertEquals("FM 101.3", AudioSourceRules.radioText(-1, 101_300)) // only FM reads it
        assertEquals("AM 531", AudioSourceRules.radioText(-1, 531)) // only AM reads it
        assertNull(AudioSourceRules.radioText(-1, 1_013)) // FM in hundreds of kHz, or AM: not guessed
        assertNull(AudioSourceRules.radioText(1, 0))
        assertNull(AudioSourceRules.radioText(2, 50))
    }
}
