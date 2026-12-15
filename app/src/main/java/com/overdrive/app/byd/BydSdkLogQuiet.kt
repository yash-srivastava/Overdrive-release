package com.overdrive.app.byd

import com.overdrive.app.util.OptSwitch
import java.lang.reflect.InvocationTargetException

/**
 * Drops the BYD SDK device classes' debug lines (`log.tag.<tag>=I`): they flood logcat and cost CPU, while info,
 * warnings and errors still show. System-wide until reboot. The camera daemon applies it at start and on each ACC on;
 * with the switch off it clears the tags still at our value. A level set by anyone else always stays.
 */
object BydSdkLogQuiet {
    /** Our level: info and up still log. */
    private const val LEVEL = "I"

    /** The SDK's tags; each `log.tag.<tag>` fits the old 31-character property name limit. */
    val TAGS: List<String> = listOf(
        "AbsBYDAutoDevice", "BYDAutoOTAdevice",
        "BYDAutoAcDevice", "BYDAutoADASDevice", "BYDAutoBodyworkDevice", "BYDAutoChargingDevice",
        "BYDAutoEnergyDevice", "BYDAutoEngineDevice", "BYDAutoGearboxDevice", "BYDAutoInstrumentDevice",
        "BYDAutoLightDevice", "BYDAutoOtaDevice", "BYDAutoPM2p5Device", "BYDAutoPowerDevice",
        "BYDAutoRadarDevice", "BYDAutoSafetyBeltDevice", "BYDAutoSensorDevice", "BYDAutoSettingDevice",
        "BYDAutoSpeedDevice", "BYDAutoStatisticDevice", "BYDAutoTyreDevice",
    )

    /**
     * Sets each of [TAGS] to "I" through [set] only where nothing sets its level: `persist.log.tag.<tag>` and
     * `log.tag.<tag>` empty, and the global default (`persist.log.tag`, else `log.tag`) empty or V/D. A tag is
     * quiet at "I" or quieter, from whichever of those sets its level, or once set. With [enabled] false it clears ("")
     * only the tags at "I", so anyone else's value stays. Reads through [get] are local (no IPC). Returns the line to
     * log, with the first failure's cause; never throws.
     */
    @JvmStatic
    @JvmOverloads
    fun apply(
        enabled: Boolean = OptSwitch.on(OptSwitch.SDK_LOGS),
        set: (String, String) -> Unit = ::setProp,
        get: (String) -> String = ::getProp,
    ): String {
        var done = 0
        var failure: Throwable? = null
        var globalLevel: String? = null
        fun global(): String =
            globalLevel ?: get("persist.log.tag").ifEmpty { get("log.tag") }.also { globalLevel = it }
        for (tag in TAGS) {
            val key = "log.tag.$tag"
            try {
                if (!enabled) {
                    if (get(key) == LEVEL) {
                        set(key, "")
                        done++
                    }
                    continue
                }
                // liblog's order: persist before plain, for the tag and then for the global default.
                val own = get("persist.log.tag.$tag").ifEmpty { get(key) }
                val level = own.ifEmpty { global() }
                if (own.isEmpty() && (level.isEmpty() || verbose(level))) {
                    set(key, LEVEL)
                    done++
                } else if (quiet(level)) {
                    done++
                }
            } catch (t: Throwable) {
                // Unreadable or denied on this firmware: that tag stays as it is.
                if (failure == null) failure = t
            }
        }
        if (!enabled) return "BYD SDK debug logs: off (${OptSwitch.PREFIX}${OptSwitch.SDK_LOGS}=0), restored $done"
        val cause = failure?.let { " (${((it as? InvocationTargetException)?.cause ?: it).javaClass.simpleName})" }
        return "BYD SDK debug logs quiet: $done of ${TAGS.size} tags${cause ?: ""}"
    }

    // liblog reads a level by its first letter, so "WARN" is W.
    private fun verbose(level: String) = level.isNotEmpty() && level[0].uppercaseChar() in "VD"

    private fun quiet(level: String) = level.isNotEmpty() && level[0].uppercaseChar() in "IWEFAS"

    private fun setProp(key: String, value: String) {
        Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
    }

    private fun getProp(key: String): String =
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as String
}
