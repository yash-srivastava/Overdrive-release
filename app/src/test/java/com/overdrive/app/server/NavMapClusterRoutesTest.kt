package com.overdrive.app.server

import com.overdrive.app.launcher.layout.LayoutModeGate
import com.overdrive.app.surveillance.ClusterSizeSeed
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress

/** The cluster map's routes say where the map would go, so the app asks before it takes a layout's place. */
class NavMapClusterRoutesTest {
    private fun call(method: String, path: String, body: String? = null): JSONObject {
        val out = ByteArrayOutputStream()
        assertTrue("$method $path", NavMapApiHandler.handle(method, path, body, out))
        return JSONObject(out.toString("UTF-8").substringAfter("\r\n\r\n"))
    }

    private fun whileLayoutsHasTheCluster(block: () -> Unit) {
        assertTrue(LayoutModeGate.reserveLayout(1))
        try { block() } finally { LayoutModeGate.releaseLayout(1) }
    }

    @Test fun statusSaysWhereTheMapWouldGo() {
        val free = call("GET", "/api/navmap/cluster/status")
        assertTrue(free.getBoolean("success"))
        assertFalse(free.getBoolean("projecting"))
        assertEquals("free", free.getString("place"))
        assertEquals("nothing saved here, and no car to ask", ClusterSizeSeed.SIZE_10_25, free.getInt("clusterSize"))
        whileLayoutsHasTheCluster {
            assertEquals("blocked", call("GET", "/api/navmap/cluster/status").getString("place"))
        }
    }

    @Test fun aStartThatLayoutsRefusesIsNoTripsMap() = whileLayoutsHasTheCluster {
        for (body in listOf("""{"trip":true,"takeOver":true}""", """{"trip":true}""", "{}", "", null, "not json")) {
            val reply = call("POST", "/api/navmap/cluster/start", body)
            assertFalse("$body", reply.getBoolean("projecting"))
            assertEquals("$body", "blocked", reply.getString("place"))
        }
    }

    @Test fun theTripsWordIsAPost() {
        for (body in listOf("""{"on":true}""", """{"on":false}""", null))
            assertTrue("$body", call("POST", "/api/navmap/cluster/trip", body).getBoolean("success"))
        assertFalse(NavMapApiHandler.handle("GET", "/api/navmap/cluster/trip", null, ByteArrayOutputStream()))
    }

    /** Only a session or OverDrive's own apps move the cluster: another program on the head unit, or a tunnel, does not. */
    @Test fun nobodyElseSpeaksForTheTrip() {
        val here = InetSocketAddress(InetAddress.getByName("127.0.0.1"), 50123)
        for (route in listOf("start", "trip", "status")) for (tunnel in listOf(false, true)) {
            val out = ByteArrayOutputStream()
            assertFalse(route, AuthMiddleware.checkAuth("/api/navmap/cluster/$route", null, null, out, here, tunnel, null,
                8080, "127.0.0.1:8080") { OverDriveApps.SHELL_UID })
            assertTrue(route, out.toString("UTF-8").contains("401 Unauthorized"))
        }
    }
}
