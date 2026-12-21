package com.overdrive.app.services

import android.content.Context
import android.os.Build
import com.overdrive.app.launcher.adb.AccessibilityServiceList
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject

/**
 * Turns the cluster keyboard's accessibility service on from core, never through the Settings screen (AAOS head units
 * have none). The daemon, as the shell, lists it in enabled_accessibility_services after every other entry. BYD
 * force-stops the app at each switch-off, and Android 11 (the Sealion 7's) then drops all its services from that list.
 */
object ClusterTextInputAccess {
    const val COMPONENT = "com.overdrive.app/com.overdrive.app.services.ClusterTextInputService"
    const val SHORT_COMPONENT = "com.overdrive.app/.services.ClusterTextInputService"

    /** POST: the daemon lists the service. OverDrive's main app on this head unit only. */
    const val PATH = "/api/cluster/apps/keyboard"

    private const val LIST = "enabled_accessibility_services"
    private const val MASTER = "accessibility_enabled"

    /** What may go to the shell inside single quotes: component names, nothing it could read as syntax. */
    private val QUOTABLE = Regex("[A-Za-z0-9._/:$-]*")

    /**
     * The settings writes that list the service after every other entry of [enabled] and turn accessibility on.
     * Empty when both already hold; null for a list the shell could not be handed safely.
     */
    @JvmStatic
    fun writes(enabled: String?, masterOn: Boolean): List<String>? {
        val raw = enabled?.trim()?.takeUnless { it == "null" }.orEmpty()
        if (!QUOTABLE.matches(raw)) return null
        val writes = ArrayList<String>(2)
        if (!AccessibilityServiceList.containsTarget(raw, COMPONENT, SHORT_COMPONENT)) {
            val listed = AccessibilityServiceList.plan(raw, COMPONENT, SHORT_COMPONENT).withTarget
            writes += "settings put secure $LIST '$listed'"
        }
        if (!masterOn) writes += "settings put secure $MASTER 1"
        return writes
    }

    /**
     * Daemon: lists the service where it is missing and reads the result back. [shell] runs one command and returns its
     * output, or null when it failed. True when the service is listed and accessibility is on. Blocking.
     */
    @JvmStatic
    fun ensureListed(shell: (String) -> String?): Boolean {
        val enabled = shell("settings get secure $LIST") ?: return false
        val pending = writes(enabled, shell("settings get secure $MASTER")?.trim() == "1") ?: return false
        if (pending.isEmpty()) return true
        for (write in pending) shell(write) ?: return false
        val after = shell("settings get secure $LIST") ?: return false
        return AccessibilityServiceList.containsTarget(after, COMPONENT, SHORT_COMPONENT) &&
            shell("settings get secure $MASTER")?.trim() == "1"
    }

    /** After the app starts: the switch-off took the service out of the list, and the daemon may still be starting. */
    private val RELIST_DELAYS_MS = longArrayOf(5_000L, 30_000L, 90_000L)

    /** Automatic prompts need the service listed before a field is focused; nothing else needs it in advance. */
    internal fun shouldRelist(sdk: Int, autoPrompt: Boolean, running: Boolean): Boolean =
        sdk >= 30 && autoPrompt && !running

    /** Asks after each delay while [wanted], until the first listing. Returns how many times it asked. */
    internal fun relist(delaysMs: LongArray, sleep: (Long) -> Boolean, wanted: () -> Boolean, ask: () -> Boolean): Int {
        var asked = 0
        for (delay in delaysMs) {
            if (!sleep(delay) || !wanted()) return asked
            asked++
            if (ask()) return asked
        }
        return asked
    }

    /** App start (main process): lists the service again for an owner who keeps automatic prompts on. */
    @JvmStatic
    fun relistAfterStart(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val app = context.applicationContext
        // The preference is read on this thread too: nothing here touches disk on the main thread.
        Thread({
            relist(RELIST_DELAYS_MS,
                sleep = { ms ->
                    try {
                        Thread.sleep(ms)
                        true
                    } catch (_: InterruptedException) {
                        false
                    }
                },
                wanted = {
                    shouldRelist(Build.VERSION.SDK_INT, ClusterTextInputService.isAutoPromptEnabled(app),
                        ClusterTextInputService.getInstance() != null)
                },
                ask = ::requestListing)
        }, "ClusterTextRelist").apply { isDaemon = true }.start()
    }

    /** App: asks the daemon to list the service. Blocking for its few shell reads, so never on the main thread. */
    @JvmStatic
    fun requestListing(): Boolean {
        val connection = try {
            DaemonHttpClient.open(PATH, "POST", 2_000, 20_000)
        } catch (_: Exception) {
            return false
        }
        return try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write("{}".toByteArray()) }
            val code = connection.responseCode
            listingReplyOk(code, if (code == 200) connection.inputStream.bufferedReader().use { it.readText() } else null)
        } catch (_: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }

    /** The daemon's answer to [PATH]: true only for a 200 that reports success. */
    @JvmStatic
    fun listingReplyOk(code: Int, body: String?): Boolean =
        code == 200 && body != null && try {
            JSONObject(body).optBoolean("success", false)
        } catch (_: Exception) {
            false
        }
}
