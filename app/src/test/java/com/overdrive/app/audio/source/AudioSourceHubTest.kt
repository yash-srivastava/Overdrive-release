package com.overdrive.app.audio.source

import com.overdrive.rails.CommandResult
import com.overdrive.rails.widgets.AudioSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audiosrc: the hub follows the car only while someone holds a lease, reads once a burst of callbacks settles, and a
 * switch is confirmed only when the car reads the source chosen (or reverted with why).
 */
class AudioSourceHubTest {
    /** A head unit on a virtual clock: the test sets what it reads, and runs the hub's thread by hand. */
    private class FakeCar : AudioSourceHub.Platform {
        var now = 0L
        val queue = ArrayList<Pair<Long, Runnable>>()
        var follows = 0
        var radioFollowed = false
        var reads = 0
        var fullReads = 0
        var started = ArrayList<String>()
        var startResult = AudioSourceHub.STARTED
        var changed: Runnable? = null
        var bydChanged: Runnable? = null
        val lines = ArrayList<String>()
        // what the car reads
        var bydType = -1
        var bydPlay = -1
        var playing: String? = null
        var paused: String? = null
        var bluetooth = AudioSourceRules.YES
        /** The names of the apps whose sessions the picker can offer. */
        val labels = HashMap<String, String>()
        /** What [remember] kept (it outlives a hub: a new hub on this car is core restarted). */
        var memory: AudioSourceRules.Remembered? = null
        var writes = 0

        override fun recall() = memory

        override fun remember(last: AudioSourceRules.Remembered) {
            memory = last
            writes++
        }

        override fun read(car: AudioSourceRules.Car, full: Boolean) {
            reads++
            if (full) fullReads++
            car.mediaCentre = true
            car.dab = "none"
            car.carplay = "com.byd.carplay.ui"
            car.carplayPhone = AudioSourceRules.YES
            car.bluetoothAudio = bluetooth
            car.apps += AudioSourceRules.App("com.example.tunes", "Tunes")
            car.bydType = bydType
            car.bydPlay = bydPlay
            playing?.let { car.sessions += AudioSourceRules.Session(it, true, "Track", labels[it]) }
            paused?.let { car.sessions += AudioSourceRules.Session(it, false, "Track", labels[it]) }
        }

        override fun follow(changed: Runnable, bydChanged: Runnable, radio: Boolean) {
            follows++
            this.changed = changed
            this.bydChanged = bydChanged
            radioFollowed = radio
        }

        override fun unfollow() {
            follows = 0
            changed = null
            bydChanged = null
            radioFollowed = false
        }

        override fun start(s: AudioSourceRules.Source, car: AudioSourceRules.Car): Int {
            started += s.id
            return startResult
        }

        val transports = ArrayList<Pair<String, Int>>()
        override fun transport(s: AudioSourceRules.Source, key: Int, car: AudioSourceRules.Car): Boolean {
            transports += s.id to key
            return s.pkg == AudioSourceRules.MEDIA_CENTRE || car.sessions.any { it.pkg == s.pkg }
        }

        override fun canStart(s: AudioSourceRules.Source, car: AudioSourceRules.Car) =
            AudioSourceRules.MEDIA_CENTRE == s.pkg || car.sessions.any { it.pkg == s.pkg }

        override fun switchesByd() = true
        override fun nowMs() = now
        override fun post(r: Runnable, delayMs: Long) { queue += (now + delayMs) to r }
        override fun cancel(r: Runnable) { queue.removeAll { it.second === r } }
        override fun log(line: String) { lines += line }

        /** Runs what is due within [ms], in time order. */
        fun advance(ms: Long = 0L) {
            val until = now + ms
            while (true) {
                val next = queue.filter { it.first <= until }.minByOrNull { it.first } ?: break
                queue.remove(next)
                now = maxOf(now, next.first)
                next.second.run()
            }
            now = until
        }
    }

    private class Phases : AudioSourceHub.Done {
        val got = ArrayList<Pair<Int, Int>>()
        override fun done(phase: Int, reason: Int) { got += phase to reason }
        val last get() = got.lastOrNull()
    }

    @Test
    fun nothingIsFollowedUntilSomeoneHoldsALeaseAndNothingAfterTheLastLetsGo() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        car.advance()
        assertEquals(0, car.follows)
        assertEquals(0, car.reads)
        assertEquals(AudioSourceState.NONE, hub.state())
        val a = hub.acquire("card")
        val b = hub.acquire("cluster")
        car.advance()
        assertEquals(1, car.follows)
        assertEquals(1, car.fullReads)
        a.release()
        car.advance()
        assertEquals(1, car.follows)
        b.release()
        b.release() // twice is once
        car.advance()
        assertEquals(0, car.follows)
        val reads = car.reads
        car.changed?.run()
        car.advance(1_000)
        assertEquals(reads, car.reads)
    }

    @Test
    fun aBurstOfCallbacksIsReadOnceWhenItSettlesAndListenersHearTheChange() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        val heard = ArrayList<AudioSourceState>()
        hub.addListener { heard += it }
        hub.acquire("card")
        car.advance()
        assertEquals("app:com.example.tunes", hub.state().sources.last().id)
        val reads = car.reads
        car.playing = "com.example.tunes"
        repeat(5) { car.changed!!.run() }
        car.advance(AudioSourceHub.SETTLE_MS - 1)
        assertEquals(reads, car.reads)
        car.advance(1)
        assertEquals(reads + 1, car.reads)
        assertEquals("app:com.example.tunes", hub.state().current)
        assertTrue(hub.state().playing)
        assertEquals("com.example.tunes", hub.state().player)
        assertEquals("app:com.example.tunes", heard.last().current)
    }

    @Test
    fun bydsOwnCallbackMakesItsSourceOutrankAPausedPlayer() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.paused = "com.example.tunes"
        car.bydType = AudioSourceRules.TYPE_FM
        car.advance()
        assertEquals("app:com.example.tunes", hub.state().current)
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("radio", hub.state().current)
        assertTrue("the radio's station is followed while it is the source", car.radioFollowed)
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("app:com.example.tunes", hub.state().current)
        assertFalse(car.radioFollowed)
    }

    @Test
    fun aSwitchIsConfirmedOnlyOnceTheCarReadsTheSourceChosen() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        val lease = hub.acquire("card")
        car.playing = "com.example.tunes"
        car.advance()
        val p = Phases()
        hub.select("radio", p)
        car.advance()
        assertEquals(listOf("radio"), car.started)
        assertEquals(CommandResult.PHASE_REQUESTED, p.last!!.first)
        // the media centre takes the audio: the player pauses, BYD reports the radio playing
        car.playing = null
        car.paused = "com.example.tunes"
        car.bydType = AudioSourceRules.TYPE_FM
        car.bydPlay = AudioSourceRules.BYD_PLAYING
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(CommandResult.PHASE_CONFIRMED to CommandResult.REASON_OK, p.last)
        assertEquals("radio", hub.state().current)
        // the switch's own lease went with it: the card's still holds the hub
        lease.release()
        car.advance()
        assertEquals(0, car.follows)
    }

    @Test
    fun aSwitchThatNeverReadsBackIsRevertedAfterItsDeadlineAndTheHubLetsGo() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        val p = Phases()
        hub.select("usb", p)
        car.advance()
        assertEquals(1, car.follows)
        car.advance(AudioSourceHub.CONFIRM_MS)
        assertEquals(CommandResult.PHASE_REVERTED to CommandResult.REASON_TIMEOUT, p.last)
        car.advance()
        assertEquals("no lease is left once the switch is over", 0, car.follows)
    }

    @Test
    fun anAppWithNoSessionNeedsItsScreenAndASourceThatCantPlayIsRefused() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.advance()
        car.startResult = AudioSourceHub.NEEDS_SCREEN
        val app = Phases()
        hub.select("app:com.example.tunes", app)
        car.advance()
        assertEquals(listOf(CommandResult.PHASE_REVERTED to CommandResult.REASON_UNSUPPORTED), app.got)
        car.bluetooth = AudioSourceRules.NO
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        val bt = Phases()
        hub.select("bluetooth", bt)
        car.advance()
        assertEquals(listOf(CommandResult.PHASE_REVERTED to CommandResult.REASON_BLOCKED), bt.got)
        val bad = Phases()
        hub.select("app:not a package", bad)
        car.advance()
        assertEquals(CommandResult.REASON_INVALID, bad.last!!.second)
        assertEquals(listOf("app:com.example.tunes"), car.started)
    }

    @Test
    fun nextMovesToTheNextSourceCoreCanStartAndCyclesFromTheOneOnItsWay() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        car.bydType = AudioSourceRules.TYPE_FM
        car.bydPlay = AudioSourceRules.BYD_PLAYING
        val first = Phases()
        hub.next(first)
        car.advance()
        // radio plays: Bluetooth is next (the media centre starts it)
        assertEquals(listOf("bluetooth"), car.started)
        assertEquals(CommandResult.PHASE_REQUESTED, first.last!!.first)
        val second = Phases()
        hub.next(second)
        car.advance()
        // from Bluetooth, still on its way: USB
        assertEquals(listOf("bluetooth", "usb"), car.started)
        assertEquals(CommandResult.PHASE_REVERTED to CommandResult.REASON_BUSY, first.last)
    }

    @Test
    fun theCurrentSourcesTransportGoesToItsOwnPlayerAndPlayOnAnotherSwitches() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.bydType = AudioSourceRules.TYPE_FM
        car.bydPlay = AudioSourceRules.BYD_PLAYING
        car.advance()
        val next = Phases()
        hub.transport("radio", com.overdrive.rails.widgets.WidgetsContract.AUDIO_NEXT, next)
        car.advance()
        assertEquals(listOf("radio" to com.overdrive.rails.widgets.WidgetsContract.AUDIO_NEXT), car.transports)
        assertEquals(CommandResult.PHASE_CONFIRMED to CommandResult.REASON_OK, next.last)
        // an app with no session has no transport here
        val none = Phases()
        hub.transport("app:com.example.tunes", com.overdrive.rails.widgets.WidgetsContract.AUDIO_PAUSE, none)
        car.advance()
        assertEquals(CommandResult.PHASE_REVERTED to CommandResult.REASON_UNSUPPORTED, none.last)
        // play on a source that isn't current is a switch
        val play = Phases()
        hub.transport("usb", com.overdrive.rails.widgets.WidgetsContract.AUDIO_PLAY, play)
        car.advance()
        assertEquals(listOf("usb"), car.started)
        assertEquals(CommandResult.PHASE_REQUESTED, play.last!!.first)
    }

    @Test
    fun aPlayerThatGetsASessionIsChoosableAtTheNextReadWithoutListingTheAppsAgain() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.advance()
        assertNull(hub.state().source("app:com.vivid.music.byd"))
        // BYD's streaming build starts playing: its session names it, no full read needed
        car.labels["com.vivid.music.byd"] = "Spotify"
        car.playing = "com.vivid.music.byd"
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(1, car.fullReads)
        val s = hub.state().source("app:com.vivid.music.byd")
        assertEquals("Spotify", s?.label)
        assertEquals("app:com.vivid.music.byd", hub.state().current)
        assertEquals("Spotify", hub.state().currentLabel())
        assertTrue(hub.state().playing)
        // its session gone (the app stopped), it leaves the list again
        car.playing = null
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertNull(hub.state().source("app:com.vivid.music.byd"))
    }

    @Test
    fun anOpenPickerListsTheReceiversAndAppsAgainOnEveryRead() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.advance()
        assertEquals(1, car.fullReads)
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(1, car.fullReads)
        hub.setPicker(true)
        car.advance()
        assertEquals(2, car.fullReads)
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(3, car.fullReads)
        hub.setPicker(false)
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(3, car.fullReads)
    }

    @Test
    fun theSourceThatPlayedLastIsKeptOnceAndStandsAfterCoreRestartsOverBydsResume() {
        val car = FakeCar()
        car.bydType = AudioSourceRules.TYPE_BT
        val first = AudioSourceHub(car)
        first.acquire("card")
        car.playing = "com.example.tunes"
        car.advance()
        assertEquals("app:com.example.tunes", first.state().current)
        assertEquals(AudioSourceRules.Remembered("app:com.example.tunes", AudioSources.BLUETOOTH), car.memory)
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("written only when it changes", 1, car.writes)
        // a reboot: no session yet, BYD's media centre on Bluetooth (what it would resume)
        car.playing = null
        car.lines.clear()
        val second = AudioSourceHub(car)
        second.acquire("card")
        car.advance()
        assertEquals("app:com.example.tunes", second.state().current)
        assertFalse(second.state().playing)
        assertTrue(car.lines.any { it.contains("app played last before core started") })
        assertTrue(car.lines.any { it.contains("by remembered") })
        assertEquals(1, car.writes)
    }

    @Test
    fun anotherSourcePlayingBecomesTheOneThatPlayedLast() {
        val car = FakeCar()
        car.memory = AudioSourceRules.Remembered("app:com.example.tunes", null)
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.advance()
        assertEquals("app:com.example.tunes", hub.state().current)
        car.bydType = AudioSourceRules.TYPE_FM
        car.bydPlay = AudioSourceRules.BYD_PLAYING
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("radio", hub.state().current)
        assertEquals(AudioSourceRules.Remembered("radio", "radio"), car.memory)
        car.bydPlay = 1
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("radio", hub.state().current)
        assertEquals(1, car.writes)
    }

    @Test
    fun bydsCallbackOutranksTheSourceThatPlayedLastOnlyOnceBydReadsAnotherSource() {
        val car = FakeCar()
        car.bydType = AudioSourceRules.TYPE_BT
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.playing = "com.example.tunes"
        car.advance()
        car.playing = null
        car.paused = "com.example.tunes"
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("app:com.example.tunes", hub.state().current)
        car.bydType = AudioSourceRules.TYPE_FM
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals("radio", hub.state().current)
    }

    @Test
    fun bydsSourceIsNotedWhenTheSourceStartsPlayingNotWhileItGoesOn() {
        val car = FakeCar()
        car.bydType = AudioSourceRules.TYPE_BT
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.playing = "com.example.tunes"
        car.advance()
        // a switch-off while it plays: BYD's media centre reads another source
        car.bydType = AudioSourceRules.TYPE_SD_AUDIO
        car.bydChanged!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(AudioSourceRules.Remembered("app:com.example.tunes", AudioSources.BLUETOOTH), car.memory)
        assertEquals(1, car.writes)
        // paused, then playing again later: noted again as it starts
        car.playing = null
        car.paused = "com.example.tunes"
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        car.paused = null
        car.playing = "com.example.tunes"
        car.changed!!.run()
        car.advance(AudioSourceHub.SETTLE_MS)
        assertEquals(AudioSourceRules.Remembered("app:com.example.tunes", AudioSources.MEDIA), car.memory)
        assertEquals(2, car.writes)
        assertEquals("app:com.example.tunes", hub.state().current)
    }

    @Test
    fun theLogNamesKindsAndCountsNeverTitles() {
        val car = FakeCar()
        val hub = AudioSourceHub(car)
        hub.acquire("card")
        car.playing = "com.example.tunes"
        car.advance()
        assertTrue(car.lines.any { it.contains("current app playing") })
        assertFalse(car.lines.any { it.contains("Track") || it.contains("Tunes") || it.contains("com.example") })
        assertNull(hub.state().source("app:com.example.other"))
    }
}
