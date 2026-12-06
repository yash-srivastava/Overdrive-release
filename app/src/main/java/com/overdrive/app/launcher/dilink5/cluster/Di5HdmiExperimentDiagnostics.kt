package com.overdrive.app.launcher.dilink5.cluster

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.overdrive.app.camera.dilink5.ClusterTransport
import com.overdrive.app.daemon.CameraDaemon
import com.overdrive.app.launcher.classifyDiLink5ProjectionTopology
import com.overdrive.app.monitor.BoundedShell
import com.overdrive.app.ui.view.AaosMapAreaCheck
import java.util.concurrent.atomic.AtomicReference

/**
 * #1827: the facts needed to judge widening the full HDMI window, written to the camera daemon log on
 * untested HDMI-cluster head units only. Each state and step is logged once, when it changes.
 */
object Di5HdmiExperimentDiagnostics {
    private const val PREFIX = "[DI5 HDMI test] "
    internal val SETTINGS = listOf(
        "moet_extension_navi_display_mode", CarPlayClusterArbiter.FOCUS_SETTING,
    )
    private val lastSwitch = AtomicReference<String?>(null)
    private val lastState = AtomicReference<String?>(null)
    private val lastStep = AtomicReference<String?>(null)

    /**
     * The switch as the status route reads it; logs the snapshot once per change. True only when this call
     * logged a change, so the caller can act once on the switch turning off.
     */
    @JvmStatic
    fun switchObserved(context: Context?, experimentOn: Boolean): Boolean {
        if (!Sealion7HdmiProjection.isExperimentHeadUnit()) return false
        val key = if (experimentOn) "on" else "off"
        if (!shouldLog(lastSwitch, key, experimentOn)) return false
        log("switch=$key ${snapshot(context)}")
        return true
    }

    /**
     * Logs [state] with the full identity and display snapshot when it differs from the last one.
     * Nothing is logged while the test mode has never been on in this process. Returns whether it logged.
     */
    @JvmStatic
    @JvmOverloads
    fun state(
        context: Context?, state: String, experimentOn: Boolean = Sealion7HdmiProjection.isExperimentActive(),
    ): Boolean {
        if (!Sealion7HdmiProjection.isExperimentHeadUnit()) return false
        val key = (if (experimentOn) "on " else "off ") + state
        if (!shouldLog(lastState, key, experimentOn)) return false
        log("state=$key ${snapshot(context)}")
        return true
    }

    /** One step's result (commands sent, replies, readbacks), with the instrument settings after it. */
    @JvmStatic
    @JvmOverloads
    fun step(context: Context?, detail: String, withSettings: Boolean = true) {
        if (!Sealion7HdmiProjection.isExperimentHeadUnit() || lastStep.getAndSet(detail) == detail) return
        log("step $detail" + if (withSettings) " settings{${readSettings()}}" else "")
    }

    /** Off is logged only as the change from on, so an untouched head unit stays silent. */
    internal fun shouldLog(last: AtomicReference<String?>, key: String, experimentOn: Boolean): Boolean {
        if (!experimentOn && last.get() == null) return false
        return last.getAndSet(key) != key
    }

    private fun log(message: String) = try {
        CameraDaemon.log(PREFIX + message)
    } catch (_: Throwable) {
    }

    internal fun snapshot(context: Context?): String = buildString {
        append("build{fingerprint=").append(Build.FINGERPRINT)
            .append(" incremental=").append(Build.VERSION.INCREMENTAL)
            .append(" display=").append(Build.DISPLAY)
            .append(" id=").append(Build.ID)
            .append(" sdk=").append(Build.VERSION.SDK_INT)
            .append(" model=").append(Build.MODEL)
            .append(" product=").append(Build.PRODUCT)
            .append(" device=").append(Build.DEVICE)
            .append(" manufacturer=").append(Build.MANUFACTURER)
            .append(" inswver=").append(systemProperty("apps.setting.product.inswver"))
            .append("} ")
        append("gates{testedFirmware=").append(Sealion7HdmiProjection.isTestedFirmware())
            .append(" experimentHeadUnit=").append(Sealion7HdmiProjection.isExperimentHeadUnit())
            .append(" transport=").append(try { ClusterTransport.current() } catch (_: Throwable) { "unknown" })
        val displays = try {
            context?.getSystemService(DisplayManager::class.java)?.displays?.toList()
        } catch (_: Throwable) {
            null
        }.orEmpty()
        val automotive = try {
            context?.packageManager?.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) == true
        } catch (_: Throwable) {
            false
        }
        val topology = try {
            classifyDiLink5ProjectionTopology(
                Build.PRODUCT, Build.DEVICE, Build.FINGERPRINT, automotive,
                systemProperty("ro.build.system.fission_single_os").ifEmpty { null }, displays.map { it.name },
            ).name
        } catch (_: Throwable) {
            "unknown"
        }
        append(" automotive=").append(automotive).append(" topology=").append(topology)
        val eligible = context?.let { Sealion7HdmiProjection.findPhysicalDisplay(it)?.displayId }
        append(" hdmiTarget=").append(eligible ?: "none").append("} ")
        append("displays[")
        displays.forEachIndexed { index, display ->
            if (index > 0) append("; ")
            append(describe(context, display))
        }
        append("] settings{").append(readSettings()).append("}")
    }

    private fun describe(context: Context?, display: Display): String = try {
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        val (type, uniqueId) = identity(display)
        "id=${display.displayId} name=${display.name} ${size.x}x${size.y} " +
            "flags=0x${Integer.toHexString(display.flags)} state=${display.state} valid=${display.isValid} " +
            "type=${type ?: "?"} uniqueId=${uniqueId ?: "?"} " +
            "target=${context != null && AaosMapAreaCheck.isTarget(context, display)}"
    } catch (error: Throwable) {
        "id=${display.displayId} unreadable(${error.javaClass.simpleName})"
    }

    // Hidden DisplayInfo fields, as AaosMapAreaCheck reads them on Android 11.
    private fun identity(display: Display): Pair<Int?, String?> = try {
        val infoClass = Class.forName("android.view.DisplayInfo")
        val info = infoClass.getConstructor().newInstance()
        if (Display::class.java.getMethod("getDisplayInfo", infoClass).invoke(display, info) != true) null to null
        else infoClass.getField("type").getInt(info) to infoClass.getField("uniqueId").get(info) as? String
    } catch (_: Throwable) {
        null to null
    }

    private fun readSettings(): String = SETTINGS.joinToString(" ") { key ->
        val result = BoundedShell.run("exec /system/bin/settings get global $key", BoundedShell.DEFAULT_DEADLINE_MS)
        "$key=" + if (result.ok()) result.output else "<unavailable exit=${result.exitCode}>"
    }

    private fun systemProperty(name: String): String = try {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, name, "") as? String ?: ""
    } catch (_: Throwable) {
        ""
    }
}
