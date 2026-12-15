package com.overdrive.app.ui.daemon

import com.overdrive.app.launcher.ProcessSnapshot
import com.overdrive.app.launcher.TailscaleLauncher
import com.overdrive.app.launcher.TunnelLauncher
import com.overdrive.app.launcher.ZrokLauncher
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** With no screen open, the poll still does what the always-on poll did besides drawing cards. */
class TunnelUpkeepTest {

    /** The real snapshot rules; [commands] lists what the view model would run through the shell. */
    private class Tunnels : TunnelUpkeep.Tunnels {
        val commands = mutableListOf<String>()
        private fun tailscaled(snapshot: ProcessSnapshot?): Boolean {
            if (snapshot == null) commands += "pidof tailscaled"
            return snapshot != null && TailscaleLauncher.fingerprintIn(snapshot) != null
        }
        override fun cloudflaredBackoffArmed() = TunnelLauncher.autoStartBackoffArmed()
        override fun cloudflaredConfigured() = true
        override fun cloudflaredRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit) {
            if (snapshot == null) commands += "ps | grep cloudflared"
            callback(snapshot != null && TunnelLauncher.isRunningIn(snapshot))
        }
        override fun refreshCloudflaredUrl() {
            commands += "cloudflared url"
            TunnelLauncher.resetAutoStartBackoff()  // CloudflaredController does this when its live log has a URL
        }
        override fun zrokRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit) {
            if (snapshot == null) commands += "ps | grep 'zrok share'"
            callback(snapshot != null && ZrokLauncher.isShareRunningIn(snapshot))
        }
        override fun refreshZrokUrl() {
            commands += "zrok url"  // the `printf …; tail -n 200` that refreshes last_zrok_url
        }
        override fun tailscaleNeedsLogin(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit) {
            if (tailscaled(snapshot)) commands += "tailscale status"
            callback(false)
        }
        override fun tailscaleRunning(snapshot: ProcessSnapshot?, callback: (Boolean) -> Unit) =
            callback(tailscaled(snapshot))
        override fun refreshTailscaleUrl(snapshot: ProcessSnapshot?) {
            commands += "tailscale url"
        }
    }

    private val idle = ProcessSnapshot.parse("  PID     ELAPSED ARGS\n    1       06:28 init second_stage")!!
    private val running = ProcessSnapshot.parse(
        "  PID     ELAPSED ARGS\n" +
            " 2205       00:11 cloudflared tunnel --no-autoupdate --protocol http2 run --token abc\n" +
            " 2213       00:11 tailscaled --tun userspace-networking --socket 127.0.0.1:8532"
    )!!

    private val zrokShare = ProcessSnapshot.parse(
        "  PID     ELAPSED ARGS\n" +
            " 2208       00:11 sh /data/local/tmp/start_zrok.sh\n" +
            " 2209       00:11 zrok share public http://127.0.0.1:8080 --headless"
    )!!

    @After
    fun clearBackoff() = TunnelLauncher.resetAutoStartBackoff()

    @Test
    fun aRunningZrokShareKeepsItsCachedUrlFresh() {
        val tunnels = Tunnels()
        repeat(3) { TunnelUpkeep.run(tunnels, zrokShare) }  // a restarted share's new URL lands within one tick
        assertEquals(List(3) { "zrok url" }, tunnels.commands)
    }

    @Test
    fun withoutAZrokShareItsUrlIsNotRead() {
        val tunnels = Tunnels()
        TunnelUpkeep.run(tunnels, idle)
        TunnelUpkeep.run(tunnels, running)
        assertFalse(tunnels.commands.toString(), tunnels.commands.contains("zrok url"))
    }

    @Test
    fun aHealthyCloudflaredStillEndsItsBackoff() {
        armBackoff()
        val tunnels = Tunnels()
        TunnelUpkeep.run(tunnels, running)
        assertFalse(TunnelLauncher.autoStartBackoffArmed())
        assertEquals(0L, TunnelLauncher.autoStartDelayMs())
        assertEquals(listOf("cloudflared url", "tailscale status", "tailscale url"), tunnels.commands)
    }

    @Test
    fun withNoFailedLaunchAndNoTailscaleNothingRunsButTheSnapshot() {
        val tunnels = Tunnels()
        repeat(20) { TunnelUpkeep.run(tunnels, idle) }  // ten minutes of ticks with no screen
        assertEquals(emptyList<String>(), tunnels.commands)
    }

    @Test
    fun withNoFailedLaunchCloudflaredIsNotProbed() {
        val tunnels = Tunnels()
        TunnelUpkeep.run(tunnels, running)
        assertEquals(listOf("tailscale status", "tailscale url"), tunnels.commands)
    }

    @Test
    fun aFailedSnapshotFallsBackToEachLaunchersOwnCommand() {
        armBackoff()
        val tunnels = Tunnels()
        TunnelUpkeep.run(tunnels, null)
        assertEquals(listOf("ps | grep cloudflared", "ps | grep 'zrok share'", "pidof tailscaled", "pidof tailscaled"),
            tunnels.commands)
        assertTrue(TunnelLauncher.autoStartBackoffArmed())
    }

    @Test
    fun theHealthCheckAndTheBackoffResetDoNotWaitForAScreen() {
        val startup = read("app/src/main/java/com/overdrive/app/ui/daemon/DaemonStartupManager.kt")
        for (ui in listOf("DaemonsPoll", "TunnelUpkeep", "DAEMONS_POLL", "daemonStates")) {
            assertFalse(ui, startup.contains(ui))
        }
        val schedule = between(startup, "private fun scheduleNextHealthCheck()", "private fun startupPhaseOf(")
        assertTrue(schedule.contains("healthCheckHandler.postDelayed({"))
        assertTrue(schedule.contains("runHealthCheck()"))
        assertTrue(schedule.contains("}, HEALTH_CHECK_INTERVAL_MS)"))

        val controller = read("app/src/main/java/com/overdrive/app/ui/daemon/CloudflaredController.kt")
        val refresh = between(controller, "fun refreshTunnelUrl(", "override fun cleanup()")
        assertTrue(refresh.indexOf("if (url != null)") in 0 until refresh.indexOf("resetAutoStartBackoff()"))

        val viewModel = read("app/src/main/java/com/overdrive/app/ui/viewmodel/DaemonsViewModel.kt")
        assertTrue(viewModel.contains("override fun refreshCloudflaredUrl() = cloudflaredController.refreshTunnelUrl()"))
        assertTrue(viewModel.contains("override fun refreshZrokUrl() = zrokController.refreshTunnelUrl()"))
        assertTrue(viewModel.contains("else TunnelUpkeep.run(upkeepTunnels, snapshot)"))
    }

    private fun armBackoff() {
        TunnelLauncher::class.java.getDeclaredField("consecutiveFailures").apply { isAccessible = true }.setInt(null, 2)
        assertTrue(TunnelLauncher.autoStartBackoffArmed())
    }

    private fun between(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        val to = source.indexOf(end, from)
        assertTrue("$start … $end", from >= 0 && to > from)
        return source.substring(from, to)
    }

    private fun read(path: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            listOf(File(dir, path), File(dir, path.removePrefix("app/"))).firstOrNull { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
        }
        throw AssertionError("missing $path")
    }
}
