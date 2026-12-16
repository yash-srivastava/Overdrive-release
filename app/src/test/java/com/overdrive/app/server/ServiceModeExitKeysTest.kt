package com.overdrive.app.server

import com.overdrive.app.services.ExitCombo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The on-car watcher runs in the app process, which never loads ServiceModeManager, so it keeps its own copy of the
 * preset's exit-combo rules: the same default, lengths and key codes as the manager's.
 */
class ServiceModeExitKeysTest {

    @Test
    fun watcherCopiesTheManagersComboRules() {
        assertArrayEquals(ServiceModeManager.DEFAULT_EXIT_KEYS, ExitCombo.DEFAULT_KEYS)
        assertEquals(ServiceModeManager.MIN_EXIT_KEYS, ExitCombo.MIN_KEYS)
        assertEquals(ServiceModeManager.MAX_EXIT_KEYS, ExitCombo.MAX_KEYS)
        assertEquals(ServiceModeManager.MAX_KEY_CODE, ExitCombo.MAX_KEY_CODE)
    }
}
