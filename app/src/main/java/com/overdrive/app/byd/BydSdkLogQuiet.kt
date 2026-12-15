package com.overdrive.app.byd

import com.overdrive.app.util.OptSwitch

/**
 * Silences the BYD SDK device classes' log tags (`log.tag.<tag>=S`): their debug lines flood logcat and cost CPU.
 * System-wide until reboot; the camera daemon sets them at start and on each ACC on.
 */
object BydSdkLogQuiet {
    /** The SDK's tags; each `log.tag.<tag>` fits the old 31-character property name limit. */
    val TAGS: List<String> = listOf(
        "AbsBYDAutoDevice", "BYDAutoOTAdevice",
        "BYDAutoAcDevice", "BYDAutoADASDevice", "BYDAutoBodyworkDevice", "BYDAutoChargingDevice",
        "BYDAutoEnergyDevice", "BYDAutoEngineDevice", "BYDAutoGearboxDevice", "BYDAutoInstrumentDevice",
        "BYDAutoLightDevice", "BYDAutoOtaDevice", "BYDAutoPM2p5Device", "BYDAutoPowerDevice",
        "BYDAutoRadarDevice", "BYDAutoSafetyBeltDevice", "BYDAutoSensorDevice", "BYDAutoSettingDevice",
        "BYDAutoSpeedDevice", "BYDAutoStatisticDevice", "BYDAutoTyreDevice",
    )

    /** Sets `log.tag.<tag>` to "S" for each of [TAGS] through [set]; returns how many were set. Never throws. */
    @JvmStatic
    @JvmOverloads
    fun apply(enabled: Boolean = OptSwitch.on(OptSwitch.SDK_LOGS), set: (String, String) -> Unit = ::setProp): Int {
        if (!enabled) return 0
        var done = 0
        for (tag in TAGS) {
            try {
                set("log.tag.$tag", "S")
                done++
            } catch (_: Throwable) {
                // Denied on this firmware: that tag keeps logging.
            }
        }
        return done
    }

    private fun setProp(key: String, value: String) {
        Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
    }
}
