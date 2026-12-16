package com.overdrive.app.surveillance.impact

/**
 * Which accelerometer the parked impact watch uses. The dual-sensor head units expose a real
 * "-iner" accelerometer beside a stub; DiLink 5 has a single real one and no stub, which
 * [com.overdrive.app.roadsense.detect.ImuSource.resolveDiLink5] only returns on that table shape.
 */
enum class ImpactSensorPath(val label: String) {
    INERTIAL("inertial"),
    DILINK5_SINGLE("dilink5-single");

    companion object {
        /** Null when there is no accelerometer the watch may trust. */
        fun select(inertialUsable: Boolean, diLink5Requested: Boolean, diLink5SingleFound: Boolean)
                : ImpactSensorPath? = when {
            inertialUsable -> INERTIAL
            diLink5Requested && diLink5SingleFound -> DILINK5_SINGLE
            else -> null
        }
    }
}
