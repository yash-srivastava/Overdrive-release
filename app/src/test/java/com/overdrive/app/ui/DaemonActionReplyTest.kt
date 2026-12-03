package com.overdrive.app.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonActionReplyTest {

    @Test
    fun onlyAnExplicitSuccessCountsAsDone() {
        assertNull(DaemonActionReply.failureReason(200, """{"success":true}"""))
        assertNull(DaemonActionReply.failureReason(204, """{"success":true,"newSoh":97.0}"""))
    }

    @Test
    fun daemonFailureOnHttp200ShowsItsReason() {
        assertEquals("Could not commit reset SOH estimator tombstone",
            DaemonActionReply.failureReason(200,
                """{"success":false,"error":"Could not commit reset SOH estimator tombstone"}"""))
    }

    @Test
    fun failureWithoutAUsableReasonFallsBackToTheStatus() {
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, """{"success":false}"""))
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, """{"success":false,"error":""}"""))
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, """{"success":false,"error":null}"""))
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, "{\"success\":false,\"error\":\"a\"b\"}"))
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, null))
        assertEquals("HTTP 200", DaemonActionReply.failureReason(200, ""))
    }

    @Test
    fun nonSuccessStatusIsNeverDone() {
        assertEquals("HTTP 500", DaemonActionReply.failureReason(500, """{"success":true}"""))
        assertEquals("HTTP 401", DaemonActionReply.failureReason(401, "Unauthorized"))
        assertEquals("denied", DaemonActionReply.failureReason(403, """{"error":"denied"}"""))
    }

    @Test
    fun errorTextIgnoresMissingAndBlankReasons() {
        assertEquals("Trip in progress", DaemonActionReply.errorText(JSONObject("""{"error":"Trip in progress"}""")))
        assertNull(DaemonActionReply.errorText(JSONObject("""{"success":false}""")))
        assertNull(DaemonActionReply.errorText(JSONObject("""{"error":"   "}""")))
        assertNull(DaemonActionReply.errorText(JSONObject("""{"error":null}""")))
    }
}
