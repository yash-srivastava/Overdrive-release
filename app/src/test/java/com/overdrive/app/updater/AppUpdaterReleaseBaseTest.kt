package com.overdrive.app.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * updnotice: a debug build on an emulator checks a mock of GitHub's release API instead of GitHub (the scratch file
 * lv2_debug_release names it), and only a plain loopback one: no other host, scheme, path or user part.
 */
class AppUpdaterReleaseBaseTest {
    @Test
    fun onlyAPlainLoopbackBaseIsAMock() {
        assertEquals("http://127.0.0.1:18765", AppUpdater.loopbackBase("http://127.0.0.1:18765"))
        assertEquals("http://127.0.0.1:18765", AppUpdater.loopbackBase(" http://127.0.0.1:18765\n"))
        assertEquals("http://127.0.0.1:1024", AppUpdater.loopbackBase("http://127.0.0.1:1024"))
        assertEquals("http://127.0.0.1:65535", AppUpdater.loopbackBase("http://127.0.0.1:65535"))
        for (s in listOf(null, "", "http://127.0.0.1", "http://127.0.0.1:", "http://127.0.0.1:80", "http://127.0.0.1:1023",
                "http://127.0.0.1:70000", "http://127.0.0.1:018765", "https://127.0.0.1:18765", "http://10.0.2.2:18765",
                "http://localhost:18765", "http://127.0.0.1:18765/x", "http://127.0.0.1:18765@evil.example",
                "http://127.0.0.2:18765", "http://127.0.0.1:18765 http://evil.example:1")) {
            assertNull("$s", AppUpdater.loopbackBase(s))
        }
    }

    @Test
    fun aReleaseBuildAndAPlainTestRunAskGitHub() {
        // no seam file in a JVM test: the base is GitHub's
        assertEquals("https://api.github.com", AppUpdater.releaseBase())
    }
}
