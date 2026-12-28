package com.overdrive.app.launcher.dilink5.cluster

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.overdrive.app.camera.dilink5.ClusterTransport
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.config.VehicleModelSelection
import com.overdrive.app.ui.view.AaosMapAreaCheck
import org.json.JSONObject

/** Opt-in full HDMI navigation window for the vehicle and firmware measured on-car. */
object Sealion7HdmiProjection {
    const val CONFIG_KEY = "sealion7FullHdmiProjection"
    /**
     * #1827 opt-in test mode, off by default: lets an untested HDMI-cluster head unit of the same
     * firmware family (e.g. Shark 6) try this full window and Custom Layouts. It bypasses only the
     * firmware pin and the Sealion 7 model selection; the physical panel check stays.
     */
    const val EXPERIMENT_KEY = "di5HdmiClusterExperiment"
    internal const val WIDTH = 1920
    internal const val HEIGHT = 720
    /**
     * Builds with the HDMI cluster measured on-car: June 2026 (0603), and September 2026 "2609"
     * (0920, #1677: same DX_BYD_AUTO Android 11 product and the same local:3 1920x720 panel).
     * They keep the direct QNX instrument messages and the ignition evidence; the window itself needs no build list.
     */
    private val SUPPORTED_FIRMWARE = setOf("eng.scm.20260603.212028", "eng.scm.20260920.214554")
    /**
     * The first build whose instrument is known to come back from messages that BYD's cluster service passes straight to it.
     * After such messages the April build kept the car's own map in the middle band, through Android's restarts and until the
     * car had been off for long (#1426). An older build hears only what BYD's own software says to it.
     */
    private const val STRAIGHT_SINCE = 20260603
    private val BUILD_DAY = Regex("""^eng\.scm\.(20\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01]))\.\d+$""")
    /** [windowProblem]'s answer when the durable config could not be read: no evidence either way. */
    internal const val UNREAD = "unread"
    // The admission texts [notReadyReason] names; the other two are the untested-firmware ones.
    private const val UNSUPPORTED_FIRMWARE = "unsupported firmware"
    private const val MODEL_NOT_USER_SET = "vehicle model is not explicitly set to Sealion 7"
    private const val OPT_IN_OFF = "Full HDMI opt-in is disabled"

    /** The Sealion 7 switch, for an owner-picked Sealion 7 with the panel (unmeasured builds: Android 11); the #1827 test mode is separate. */
    @JvmStatic
    fun isSupported(context: Context): Boolean = findDisplay(context, requireOptIn = false) != null

    /** The Sealion 7 row's state: its own switch, or on an unmeasured Android 11 build also the test mode. */
    @JvmStatic
    fun isWindowSwitchOn(projection: JSONObject?): Boolean = isOptedIn(projection) ||
        isExperimentHeadUnit() && Build.VERSION.SDK_INT == Build.VERSION_CODES.R && isExperimentOn(projection)

    @JvmStatic
    fun isEnabled(context: Context): Boolean = findDisplay(context) != null

    @JvmStatic
    fun isTestedFirmware(): Boolean =
        matchesFirmware(Build.PRODUCT, Build.VERSION.SDK_INT, Build.VERSION.INCREMENTAL)

    /** Returns the only eligible display, with the opt-in checked against the durable config. */
    fun findDisplay(context: Context): Display? = findDisplay(context, requireOptIn = true)

    // The HDMI sink may disappear during shutdown. Ignition observation only needs
    // the same explicit model, build and switch that authorize this transport.
    // Never widened by the #1827 test mode: ACC detection stays as it is on every other car.
    @JvmStatic
    fun isIgnitionEvidenceEnabled(): Boolean = isTestedFirmware() && isVehicleConfigured(requireOptIn = true)

    /**
     * An HDMI-cluster head unit that may offer the #1827 test mode: the same Android 11-13 DX_BYD_AUTO
     * family, not a measured Sealion 7 build, and not a D50F (its cluster never shows our windows, #1750).
     */
    @JvmStatic
    fun isExperimentHeadUnit(): Boolean =
        isExperimentHeadUnit(Build.PRODUCT, Build.VERSION.SDK_INT, Build.VERSION.INCREMENTAL, Build.MODEL)

    internal fun isExperimentHeadUnit(product: String?, sdk: Int, incremental: String?, model: String?): Boolean =
        ClusterTransport.isAaosHdmiFirmware(product, sdk) && !matchesFirmware(product, sdk, incremental) &&
            !model.orEmpty().trim().startsWith("D50F", ignoreCase = true)

    @JvmStatic
    fun isExperimentOn(projection: JSONObject?): Boolean = projection?.opt(EXPERIMENT_KEY) == true

    /** True while this head unit runs the full window under the #1827 test mode. */
    @JvmStatic
    fun isExperimentActive(): Boolean = isExperimentHeadUnit() && try {
        isExperimentOn(UnifiedConfigManager.readDurableConfigStrict().optJSONObject("projection"))
    } catch (_: Exception) {
        false
    }

    /**
     * Whether the Instrument Full owner journal is restored on this head unit. Independent of every
     * switch, so turning the test mode off (or a restart) still puts the instrument mode back.
     */
    @JvmStatic
    fun mayRestoreInstrumentMode(): Boolean =
        mayRestoreInstrumentMode(Build.PRODUCT, Build.VERSION.SDK_INT, Build.VERSION.INCREMENTAL, Build.MODEL)

    internal fun mayRestoreInstrumentMode(product: String?, sdk: Int, incremental: String?, model: String?): Boolean =
        matchesFirmware(product, sdk, incremental) || isExperimentHeadUnit(product, sdk, incremental, model)

    /** Whether a new Instrument Full session may open now (tested firmware, or the test mode on). */
    @JvmStatic
    fun mayOpenInstrumentMode(): Boolean = isTestedFirmware() || isExperimentActive()

    /**
     * An unmeasured Android 11 build of the family with an owner-picked Sealion 7, whose instrument BYD's size request
     * raises. False when the durable config cannot be read.
     */
    @JvmStatic
    fun isUnmeasuredSealion7(): Boolean = try {
        isUnmeasuredSealion7(Build.PRODUCT, Build.VERSION.SDK_INT, Build.VERSION.INCREMENTAL, Build.MODEL) {
            UnifiedConfigManager.readDurableConfigStrict()
        }
    } catch (_: Exception) {
        false
    }

    /** Whether this build may get messages straight to its instrument at all; one that does not say its day may not. */
    internal fun takesStraightMessages(incremental: String? = Build.VERSION.INCREMENTAL): Boolean =
        (BUILD_DAY.find(incremental.orEmpty())?.groupValues?.get(1)?.toInt() ?: 0) >= STRAIGHT_SINCE

    /** [config] is read only for an unmeasured Android 11 build of the family. */
    internal fun isUnmeasuredSealion7(
        product: String?, sdk: Int, incremental: String?, model: String?, config: () -> JSONObject,
    ): Boolean = sdk == Build.VERSION_CODES.R && isExperimentHeadUnit(product, sdk, incremental, model) &&
        config().optJSONObject("vehicle").let { isUserSelected(it?.opt("modelId"), it?.opt("modelSource")) }

    private fun isVehicleConfigured(requireOptIn: Boolean): Boolean = try {
        admissionRejection(
            isTestedFirmware(), isExperimentHeadUnit(), UnifiedConfigManager.readDurableConfigStrict(), requireOptIn,
        ) == null
    } catch (_: Exception) {
        false
    }

    /** Null when the full window is admitted; [requireOptIn] false asks only whether the measured switch is offered. */
    internal fun admissionRejection(
        testedFirmware: Boolean,
        experimentHeadUnit: Boolean,
        config: JSONObject,
        requireOptIn: Boolean,
        android11: Boolean = Build.VERSION.SDK_INT == Build.VERSION_CODES.R,
    ): String? = when {
        testedFirmware -> configRejection(config, requireOptIn)
        !experimentHeadUnit -> UNSUPPORTED_FIRMWARE
        // Another Android 11 build of the family: a picked Sealion 7 with either switch on; the panel and placement decide.
        android11 && config.optJSONObject("vehicle").let { isUserSelected(it?.opt("modelId"), it?.opt("modelSource")) } ->
            config.optJSONObject("projection").let { projection ->
                if (!requireOptIn || isOptedIn(projection) || isExperimentOn(projection)) null else OPT_IN_OFF
            }
        !requireOptIn -> "untested firmware"
        isExperimentOn(config.optJSONObject("projection")) -> null
        else -> "untested firmware and the HDMI cluster test mode is off"
    }

    internal fun matchesVehicleConfig(config: JSONObject, requireOptIn: Boolean): Boolean {
        return configRejection(config, requireOptIn) == null
    }

    private fun configRejection(config: JSONObject, requireOptIn: Boolean): String? {
        val vehicle = config.optJSONObject("vehicle")
        if (!isUserSelected(vehicle?.opt("modelId"), vehicle?.opt("modelSource"))) {
            return MODEL_NOT_USER_SET
        }
        if (requireOptIn && !isOptedIn(config.optJSONObject("projection"))) return OPT_IN_OFF
        return null
    }

    /** Called on the hosted service's worker before it posts the window operation to the main thread. */
    internal fun createConfigRejection(
        deadlineMs: Long,
        testedFirmware: Boolean = isTestedFirmware(),
        experimentHeadUnit: Boolean = isExperimentHeadUnit(),
        read: (Long) -> JSONObject? = UnifiedConfigManager::readDurableConfigBefore,
    ): String? {
        if (!testedFirmware && !experimentHeadUnit) return UNSUPPORTED_FIRMWARE
        return try {
            val config = read(deadlineMs) ?: return "durable config lock busy"
            admissionRejection(testedFirmware, experimentHeadUnit, config, requireOptIn = true)
        } catch (error: Exception) {
            "durable config unavailable (${error.javaClass.simpleName})"
        }
    }

    private fun findDisplay(context: Context, requireOptIn: Boolean): Display? =
        if (isVehicleConfigured(requireOptIn)) findPhysicalDisplay(context) else null

    /** The panel watchdog's [findDisplay]: null while [displayId] stays eligible, else "opt_in" or "display"; [UNREAD]. */
    internal fun windowProblem(context: Context, displayId: Int): String? {
        val rejection = try {
            admissionRejection(isTestedFirmware(), isExperimentHeadUnit(), UnifiedConfigManager.readDurableConfigStrict(), true)
        } catch (_: Exception) {
            return UNREAD
        }
        return when {
            rejection != null -> "opt_in"
            findPhysicalDisplay(context)?.displayId != displayId -> "display"
            else -> null
        }
    }

    /**
     * Why [isEnabled] is false, as a fixed code: config_unread, unsupported_firmware, untested_firmware,
     * model_not_user_set, opt_in_off, or panel:<check> ([panelReason]). Null when admitted and the panel is found.
     */
    @JvmStatic
    fun notReadyReason(context: Context): String? {
        val rejection = try {
            admissionRejection(isTestedFirmware(), isExperimentHeadUnit(), UnifiedConfigManager.readDurableConfigStrict(), true)
        } catch (_: Exception) {
            return "config_unread"
        }
        return when (rejection) {
            null -> panelReason(context)
            UNSUPPORTED_FIRMWARE -> "unsupported_firmware"
            MODEL_NOT_USER_SET -> "model_not_user_set"
            OPT_IN_OFF -> "opt_in_off"
            else -> "untested_firmware"
        }
    }

    /**
     * Null when exactly one display is the panel, as for [findPhysicalDisplay]; else "panel:" and the first
     * [AaosMapAreaCheck.mismatch] of the non-default display that passes the most checks, "none" without one.
     */
    private fun panelReason(context: Context): String? {
        val checks = try {
            context.getSystemService(DisplayManager::class.java)?.displays.orEmpty()
                .filter { it.displayId > 0 }.map { AaosMapAreaCheck.mismatch(context, it) }
        } catch (_: Exception) {
            emptyList()
        }
        val failed = checks.filterNotNull()
        return when (checks.size - failed.size) {
            1 -> null
            0 -> "panel:" + (failed.maxByOrNull { AaosMapAreaCheck.CHECKS.indexOf(it) } ?: "none")
            else -> "panel:none" // two displays match, so none is the single panel
        }
    }

    /** Hardware-only check; CREATE rechecks the physical HDMI target after the worker admits the config. */
    internal fun findPhysicalDisplay(context: Context): Display? = try {
        context.getSystemService(DisplayManager::class.java)?.displays
            ?.singleOrNull { AaosMapAreaCheck.isTarget(context, it) }
    } catch (_: Exception) {
        null
    }

    // The direct instrument messages and the ignition evidence stay pinned to the Android 11 builds measured
    // on-car, even though the HDMI cast transport now also covers Android 12-13 (#1677).
    internal fun matchesFirmware(product: String?, sdk: Int, incremental: String?): Boolean =
        sdk == Build.VERSION_CODES.R && ClusterTransport.isAaosHdmiFirmware(product, sdk) &&
            incremental in SUPPORTED_FIRMWARE

    internal fun isUserSelected(modelId: Any?, modelSource: Any?): Boolean =
        modelId is String && modelSource is String &&
            VehicleModelSelection.SOURCE_USER == VehicleModelSelection.normalizeSource(modelSource, modelId) &&
            "sealion7".equals(VehicleModelSelection.resolvedModelId(modelId, modelSource), ignoreCase = true)

    @JvmStatic
    fun isOptedIn(projection: JSONObject?): Boolean = projection?.opt(CONFIG_KEY) == true

    internal fun matchesGeometry(
        left: Int, top: Int, width: Int, height: Int, bufferWidth: Int, bufferHeight: Int,
    ): Boolean = left == 0 && top == 0 && width == WIDTH && height == HEIGHT &&
        bufferWidth == WIDTH && bufferHeight == HEIGHT

    fun geometry(appDisplay: DiLink5HostedProjectionBridge.AppDisplayInfo): HostedProjectionGeometry? {
        if (appDisplay.displayId <= 0 || appDisplay.width != WIDTH || appDisplay.height != HEIGHT ||
            appDisplay.densityDpi !in 1..10_000) return null
        return HostedProjectionGeometry(
            WIDTH, HEIGHT, appDisplay.densityDpi, HostedProjectionGeometry.Bounds(0, 0, WIDTH, HEIGHT),
            WIDTH, HEIGHT,
        )
    }
}
