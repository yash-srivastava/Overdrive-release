package com.overdrive.app.ui.daemon

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shown refresh reads every process check from the tick's one snapshot. A dropped override or argument
 * would quietly fall back to each launcher's own `ps`/`pidof`, so the wiring is pinned here.
 */
class DaemonsSnapshotRefreshContractTest {

    @Test
    fun eachPolledTunnelAnswersFromTheSnapshot() {
        // ProcessSnapshotTest proves each rule against the old command on recorded tables.
        val rules = mapOf(
            "CloudflaredController.kt" to "TunnelLauncher.isRunningIn(snapshot)",
            "ZrokController.kt" to "ZrokLauncher.isShareRunningIn(snapshot)",
            "TailscaleController.kt" to "TailscaleLauncher.fingerprintIn(snapshot) != null",
            "WireGuardController.kt" to "WireGuardLauncher.isRunningIn(snapshot)"
        )
        for ((file, rule) in rules) {
            val controller = read("app/src/main/java/com/overdrive/app/ui/daemon/$file")
            assertTrue(file, controller.contains("override fun isRunning(snapshot: ProcessSnapshot): Boolean = $rule"))
        }
    }

    @Test
    fun theRefreshHandsTheSnapshotToEveryProcessRead() {
        val vm = read("app/src/main/java/com/overdrive/app/ui/viewmodel/DaemonsViewModel.kt")
        assertTrue(vm.contains("POLLED_TUNNELS.forEach { refreshDaemonStatus(it, snapshot = snapshot) }"))

        val refresh = between(vm, "fun refreshDaemonStatus(", "private fun isRunning(controller")
        assertEquals(4, count(refresh, "doRefreshDaemonStatus(type, controller, logResult, snapshot)"))
        assertTrue(refresh.contains("tailscaleController.needsLogin(snapshot)"))

        val probe = between(vm, "private fun isRunning(controller", "private fun processUptime(")
        assertTrue(probe.contains("snapshot?.let { controller.isRunning(it) }"))

        val body = between(vm, "private fun doRefreshDaemonStatus(", "private fun publishNotRunning(")
        for (call in listOf(
            "isRunning(controller, snapshot) { isRunning ->",
            "processUptime(processName, snapshot) { uptime ->",
            "subprocesses(subprocessPatterns, snapshot) { processes ->",
            "tailscaleController.refreshTunnelUrl(snapshot) { url ->"
        )) {
            assertTrue(call, body.contains(call))
        }
    }

    private fun count(haystack: String, needle: String): Int =
        haystack.windowed(needle.length).count { it == needle }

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
