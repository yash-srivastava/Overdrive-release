package com.overdrive.rails.widgets

import android.os.Parcel
import com.overdrive.app.audio.source.AudioSourceHub
import com.overdrive.app.audio.source.AudioSourceRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audiosrc: the audio section (contract 9) on the wire, between cores and launchers of different ages: new to new, an
 * older core that never sends it (the launcher then has no picker), an older launcher that skips it by its size, and
 * what a reader leaves out (a malformed id, a kind that isn't its id's, more than it holds).
 */
class WidgetsStateAudioParcelTest {
    private fun sample(): WidgetsState = WidgetsState().apply {
        calibratedKm = 388
        connRadios = WidgetsContract.RADIO_BIT_WIFI
        reset(WidgetsState.SECTION_AUDIO)
        assertTrue(putAudio("radio", "radio", null, "com.byd.mediacenter", AudioSources.READY))
        assertTrue(putAudio("bluetooth", "bluetooth", null, "com.byd.mediacenter", AudioSources.NO_PHONE))
        assertTrue(putAudio("app:com.example.tunes", "app", "Tunes · \"Live\"", "com.example.tunes", AudioSources.READY))
        audioCurrent = "radio"
        audioPlaying = WidgetsState.YES
        audioDetail = "FM 101.3"
        audioFlags = AudioSources.FLAG_SWITCHES or AudioSources.FLAG_LIVE
    }

    private fun roundTrip(s: WidgetsState): WidgetsState {
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        val bytes = p.marshall()
        val q = Parcel.obtain()
        q.unmarshall(bytes, 0, bytes.size)
        q.setDataPosition(0)
        return WidgetsState.CREATOR.createFromParcel(q)
    }

    @Test
    fun aNewCoreAndANewLauncherAgreeOnTheSources() {
        val a = sample().apply { changed = WidgetsState.SECTIONS_ALL }
        val b = roundTrip(a)
        assertTrue(b.changed and WidgetsState.SECTION_AUDIO != 0)
        assertEquals(0, b.differingSections(a))
        assertEquals(3, b.audioCount)
        assertEquals(listOf("radio", "bluetooth", "app:com.example.tunes"), (0 until b.audioCount).map { b.audioId[it] })
        assertEquals(AudioSources.NO_PHONE, b.audioReady[1])
        assertNull(b.audioLabel[0])
        assertEquals("Tunes · \"Live\"", b.audioLabel[2])
        assertEquals("radio", b.audioCurrent)
        assertEquals(WidgetsState.YES, b.audioPlaying)
        assertEquals("FM 101.3", b.audioDetail)
        assertEquals(2, b.audioIndex("app:com.example.tunes"))
        assertEquals(-1, b.audioIndex("usb"))
    }

    @Test
    fun anOlderCoreSendsNoSourcesAndTheLauncherHasNoPicker() {
        // a core of contract 8 writes its twelve sections and nothing more
        val old = sample().apply { changed = (1 shl 12) - 1 }
        val b = roundTrip(old)
        assertEquals((1 shl 12) - 1, b.changed)
        assertEquals(388, b.calibratedKm)
        assertEquals(0, b.audioCount)
        assertNull(b.audioCurrent)
        assertEquals(WidgetsState.UNKNOWN, b.audioPlaying)
    }

    @Test
    fun anOlderLauncherSkipsTheSectionBySize() {
        val s = sample().apply { changed = WidgetsState.SECTION_CONNECTIONS or WidgetsState.SECTION_AUDIO }
        val p = Parcel.obtain()
        s.writeToParcel(p, 0)
        p.setDataPosition(0)
        p.readLong(); p.readLong()
        assertEquals(WidgetsState.SECTION_CONNECTIONS or WidgetsState.SECTION_AUDIO, p.readInt())
        val connSize = p.readInt()
        p.setDataPosition(p.dataPosition() + connSize)
        val audioSize = p.readInt()
        val start = p.dataPosition()
        p.setDataPosition(start + audioSize)
        assertEquals("the audio section is the last thing written", p.dataSize(), p.dataPosition())
        assertTrue(audioSize > 0)
    }

    @Test
    fun aReaderLeavesOutWhatIsntASource() {
        val s = WidgetsState()
        assertFalse(s.putAudio("app:not a package", "app", "x", null, AudioSources.READY))
        assertFalse(s.putAudio("radio", "dab", null, null, AudioSources.READY))
        assertFalse(s.putAudio("tape", "tape", null, null, AudioSources.READY))
        assertTrue(s.putAudio("radio", "radio", null, "not a package!", AudioSources.READY))
        assertNull("an invalid package is not kept", s.audioPkg[0])
        assertFalse("never twice", s.putAudio("radio", "radio", null, null, AudioSources.READY))
        for (i in 0 until 40) s.putAudio("app:com.example.a$i", "app", "A$i", "com.example.a$i", AudioSources.READY)
        assertEquals(WidgetsState.AUDIO_MAX, s.audioCount)
        s.audioCurrent = "app:com.example.a3"
        s.changed = WidgetsState.SECTION_AUDIO
        val b = roundTrip(s)
        assertEquals(WidgetsState.AUDIO_MAX, b.audioCount)
        assertEquals("app:com.example.a3", b.audioCurrent)
    }

    @Test
    fun theHubsStateFillsTheSection() {
        // a hub on a still car: one read, then its decision written into the section
        val car = object : AudioSourceHub.Platform {
            val queue = ArrayList<Runnable>()
            override fun read(car: AudioSourceRules.Car, full: Boolean) {
                car.mediaCentre = true
                car.bydType = 1 // FM
                car.bydPlay = 0
                car.radioBand = 1
                car.radioFreq = 98_700
                car.apps += AudioSourceRules.App("com.example.tunes", "Tunes")
            }
            override fun follow(changed: Runnable, bydChanged: Runnable, radio: Boolean) {}
            override fun unfollow() {}
            override fun start(s: AudioSourceRules.Source, car: AudioSourceRules.Car) = AudioSourceHub.FAILED
            override fun canStart(s: AudioSourceRules.Source, car: AudioSourceRules.Car) = false
            override fun transport(s: AudioSourceRules.Source, key: Int, car: AudioSourceRules.Car) = false
            override fun switchesByd() = true
            override fun nowMs() = 0L
            override fun post(r: Runnable, delayMs: Long) { queue += r }
            override fun cancel(r: Runnable) { queue.remove(r) }
            override fun log(line: String) {}
        }
        val hub = AudioSourceHub(car)
        hub.acquire("test")
        while (car.queue.isNotEmpty()) car.queue.removeAt(0).run()
        val s = WidgetsState()
        hub.state().fill(s)
        assertEquals(listOf("radio", "bluetooth", "usb", "local", "app:com.example.tunes"), (0 until s.audioCount).map { s.audioId[it] })
        assertEquals("radio", s.audioCurrent)
        assertEquals(WidgetsState.YES, s.audioPlaying)
        assertEquals("FM 98.7", s.audioDetail)
        assertEquals(AudioSources.FLAG_SWITCHES or AudioSources.FLAG_LIVE, s.audioFlags)
        assertEquals("Tunes", s.audioLabel[4])
    }
}
