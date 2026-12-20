package com.overdrive.app.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app's own recovery when the camera daemon is down past a visit's end: for a hidden visit it puts OverDrive's
 * entry back itself and asks the ADB bridge for the app-info icons setting and the apps.
 */
class ServiceModeAppRecoveryTest {

    @Test
    fun appRecoveryRestoresEntryAndGlobal() {
        // The setting was unset before the visit: it is deleted, never written.
        val unset = mutableListOf<Int>()
        val deleting = ServiceModeAppRecovery.restoreCommands(
            hiddenVisit(JSONObject().put("entryState", 1).put("globalApplies", true)
                .put("showHiddenIconApps", JSONObject.NULL))) { unset.add(it) }
        assertEquals("the app turns its own entry back on, as it was", listOf(1), unset)
        assertEquals(listOf(
            "settings delete global show_hidden_icon_apps_enabled",
            "pm default-state --user 0 'com.example.app'"), deleting)

        // It had a value: that value goes back.
        val shown = mutableListOf<Int>()
        val putting = ServiceModeAppRecovery.restoreCommands(
            hiddenVisit(JSONObject().put("entryState", 0).put("globalApplies", true)
                .put("showHiddenIconApps", "1"))) { shown.add(it) }
        assertEquals(listOf(0), shown)
        assertEquals(listOf(
            "settings put global show_hidden_icon_apps_enabled '1'",
            "pm default-state --user 0 'com.example.app'"), putting)
    }

    @Test
    fun appRecoveryLeavesTheGlobalAloneBelowAndroid10() {
        // Android 9 has no app-info icons: the visit never recorded or changed the setting.
        val shown = mutableListOf<Int>()
        val commands = ServiceModeAppRecovery.restoreCommands(
            hiddenVisit(JSONObject().put("entryState", 0).put("globalApplies", false))) { shown.add(it) }

        assertEquals(listOf(0), shown)
        assertEquals(listOf("pm default-state --user 0 'com.example.app'"), commands)
    }

    @Test
    fun appRecoveryOfAVisitWithoutHideOverDriveIsUnchanged() {
        val shown = mutableListOf<Int>()
        val state = JSONObject()
            .put("enabled", true)
            .put("ending", true)
            .put("targetUser", 0)
            .put("originalStates", JSONArray()
                .put(JSONObject().put("package", "com.example.app").put("state", 1))
                .put(JSONObject().put("package", "com.overdrive.app").put("state", 0))
                .put(JSONObject().put("package", "com.example.other").put("state", 0)))

        val commands = ServiceModeAppRecovery.restoreCommands(state) { shown.add(it) }

        assertTrue("its entry is never touched", shown.isEmpty())
        assertEquals(listOf(
            "pm enable --user 0 'com.example.app'",
            "pm default-state --user 0 'com.example.other'"), commands)
    }

    private fun hiddenVisit(snapshot: JSONObject): JSONObject = JSONObject()
        .put("enabled", true)
        .put("ending", true)
        .put("hidden", true)
        .put("targetUser", 0)
        .put("originalStates", JSONArray().put(JSONObject().put("package", "com.example.app").put("state", 0)))
        .put("snapshot", snapshot)
}
