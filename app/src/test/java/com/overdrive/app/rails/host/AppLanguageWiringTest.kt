package com.overdrive.app.rails.host

import com.overdrive.app.server.LocaleManager
import com.overdrive.rails.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** applang: the language picked in OverDrive (the app or the web UI) reaches the launcher within seconds, as it is kept. */
class AppLanguageWiringTest {

    @Test
    fun aLanguagePickIsReadOnTheReadersNextPass() {
        // both pickers write nativeShell.locale in the daemon (the app's over its config IPC); a restore saves "all"
        assertTrue(DaemonVehicleSource.configWatches("nativeShell"))
        assertTrue(DaemonVehicleSource.configWatches("all"))
        assertTrue("a write in another process: at most 5 s", DaemonVehicleSource.CONFIG_MS <= 5_000L)
    }

    @Test
    fun theSnapshotCarriesThePickedLanguageOrAuto() {
        // every language the pickers offer goes as itself
        for (tag in LocaleManager.SUPPORTED) assertEquals(tag, DaemonVehicleSource.appLanguage(tag))
        // "Auto (follow system)", or no pick yet: core follows the system, and so does the launcher
        assertEquals(VehicleSnapshot.LANGUAGE_AUTO, DaemonVehicleSource.appLanguage(LocaleManager.AUTO_TAG))
        assertEquals(VehicleSnapshot.LANGUAGE_AUTO, DaemonVehicleSource.appLanguage("AUTO"))
        assertEquals(VehicleSnapshot.LANGUAGE_AUTO, DaemonVehicleSource.appLanguage(null))
        assertEquals(VehicleSnapshot.LANGUAGE_AUTO, DaemonVehicleSource.appLanguage(""))
        // what core resolves on its side, it sends resolved
        assertEquals("he", DaemonVehicleSource.appLanguage("iw"))
        assertEquals("zh-TW", DaemonVehicleSource.appLanguage("zh-Hant-HK"))
        assertEquals("pt-BR", DaemonVehicleSource.appLanguage("pt"))
        // a tag core can't keep reads as no pick
        assertEquals(VehicleSnapshot.LANGUAGE_AUTO, DaemonVehicleSource.appLanguage("tlh"))
    }
}
