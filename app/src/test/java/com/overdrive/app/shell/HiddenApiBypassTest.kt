package com.overdrive.app.shell

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

class HiddenApiBypassTest {

    @Before
    @After
    fun forget() {
        for (name in listOf("bypassed", "failed")) {
            val field = HiddenApiBypass::class.java.getDeclaredField(name)
            field.isAccessible = true
            field.setBoolean(HiddenApiBypass, false)
        }
    }

    @Test
    fun aFailedBypassIsNeitherRetriedNorLoggedAgain() {
        var attempts = 0
        var logged = 0
        val exempt: () -> Unit = {
            attempts++
            throw ClassNotFoundException("dalvik.system.VMRuntime")
        }
        val log: (Exception) -> Unit = { logged++ }

        assertFalse(HiddenApiBypass.bypass(exempt, log))
        assertEquals(1, attempts)
        assertEquals(1, logged)

        // Hot callers ask again 1-2.5 times a second: no reflection, no log.
        assertFalse(HiddenApiBypass.bypass(exempt, log))
        assertFalse(HiddenApiBypass.bypass(exempt, log))
        assertEquals(1, attempts)
        assertEquals(1, logged)
        assertFalse(HiddenApiBypass.isBypassed())

        // The real entry point too: on the JVM its reflection fails and android.util.Log throws, so neither ran.
        assertFalse(HiddenApiBypass.bypass())
    }
}
