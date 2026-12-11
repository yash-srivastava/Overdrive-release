package com.overdrive.app.ui.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingsListSettingsTest {
    private fun reply(recordings: String, appearance: String? = null) = JSONObject(
        """{"success":true,"config":{"recordings":$recordings${if (appearance != null) ""","appearance":$appearance""" else ""}}}"""
    )

    @Test
    fun advancedOptionsFollowTheSettingOutsideSimpleMode() {
        val s = RecordingsApiClient.parseListSettings(reply("""{"listGroupBy":"event","listAdvanced":true}"""))!!
        assertEquals(RecordingsApiClient.ListSettings("event", true), s)
        val newUiAdvanced = reply("""{"listAdvanced":true}""", """{"newInterface":true,"advanced":true}""")
        assertEquals(true, RecordingsApiClient.parseListSettings(newUiAdvanced)!!.advanced)
    }

    @Test
    fun simpleModeKeepsThemOff() {
        val simple = reply("""{"listAdvanced":true}""", """{"newInterface":true,"advanced":false}""")
        assertEquals(RecordingsApiClient.ListSettings("video", false), RecordingsApiClient.parseListSettings(simple))
    }

    @Test
    fun missingKeysMeanVideosWithoutAdvancedOptionsAndAFailedReplyMeansUnknown() {
        assertEquals(RecordingsApiClient.ListSettings("video", false), RecordingsApiClient.parseListSettings(reply("{}")))
        val noSection = JSONObject("""{"success":true,"config":{}}""")
        assertEquals(RecordingsApiClient.ListSettings("video", false), RecordingsApiClient.parseListSettings(noSection))
        assertNull(RecordingsApiClient.parseListSettings(JSONObject("""{"success":false}""")))
    }
}
