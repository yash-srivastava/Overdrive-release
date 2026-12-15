package com.overdrive.app.byd

import com.overdrive.app.util.OptSwitch

/**
 * Drops the BYD SDK device classes' debug lines (`log.tag.<tag>=I`): they flood logcat and cost CPU, while info,
 * warnings and errors still show. System-wide until reboot. The camera daemon applies it at start and on each ACC on;
 * with the switch off it clears the tags still at our value.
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
     * Sets each of [TAGS] to "I" through [set], skipping those [get] already reads as "I" (a local read, no IPC).
     * With [enabled] false it clears ("") only the tags at "I", so anyone else's value stays. Returns the line to log;
     * never throws.
     */
    @JvmStatic
    @JvmOverloads
    fun apply(
        enabled: Boolean = OptSwitch.on(OptSwitch.SDK_LOGS),
        set: (String, String) -> Unit = ::setProp,
        get: (String) -> String = ::getProp,
    ): String {
        var done = 0
        for (tag in TAGS) {
            val key = "log.tag.$tag"
            try {
                val atLevel = get(key) == LEVEL
                if (enabled) {
                    if (!atLevel) set(key, LEVEL)
                    done++
                } else if (atLevel) {
                    set(key, "")
                    done++
                }
            } catch (_: Throwable) {
                // Unreadable or denied on this firmware: that tag stays as it is.
            }
        }
        return if (enabled) {
            "BYD SDK debug logs quiet: $done of ${TAGS.size} tags"
        } else {
            "BYD SDK debug logs: off (${OptSwitch.PREFIX}${OptSwitch.SDK_LOGS}=0), restored $done"
        }
    }

    private fun setProp(key: String, value: String) {
        Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
    }

    private fun getProp(key: String): String =
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, key, "") as String
}
