package com.overdrive.app.monitor

import android.car.Car
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import com.overdrive.app.logging.DaemonLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Read-only diagnostic for #1522. After a head-unit-only reboot with the car still in READY,
 * car_service's event history is empty, and shell can't read the vehicle HAL directly
 * (`get-property-value` needs a non-user build, `lshal debug` is denied by SELinux). The app
 * process has the Car API, so this logs one direct read of the power and READY properties per
 * process: whether they can be read here, and their current values. Nothing is written and no
 * decision uses the result yet.
 */
object DiLink5IgnitionPropertyProbe {
    private val logger = DaemonLogger.getInstance("DI5IgnitionProbe")
    private val done = AtomicBoolean(false)

    /** power, READY, evReady; the same ids DiLink5IgnitionEvidence reads from the event history. */
    internal val PROPERTIES = linkedMapOf(
        "power" to 0x2140500f,
        "ready" to 0x21405065,
        "evReady" to 0x21405091,
    )

    @JvmStatic
    fun runOnce(context: Context?) {
        if (context == null || !done.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        Thread({ probe(app) }, "DI5IgnitionProbe").apply { isDaemon = true }.start()
    }

    private fun probe(context: Context) {
        var car: Car? = null
        val parts = ArrayList<String>()
        try {
            car = Car.createCar(context)
            val manager = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            if (manager == null) {
                parts.add("carProperty=unavailable")
            } else {
                for ((name, id) in PROPERTIES) parts.add(name + "=" + readOne(manager, id))
            }
        } catch (t: Throwable) {
            parts.add("carProperty=" + describe(t))
        } finally {
            try { car?.disconnect() } catch (_: Throwable) {}
        }
        // Second source: the BYD SDK's own power level (0 OFF, 1 ACC, 2 ON, 3 OK), which the
        // DiLink 5 producer loads in this process.
        parts.add("sdkPowerLevel=" + readSdkPowerLevel(context))
        // warn: DiLink 5 builds drop info lines (persist.log.tag=W) unless a tag is set by hand.
        logger.warn("DI5 ignition property probe (#1522, read-only): " + parts.joinToString(", "))
    }

    private fun readSdkPowerLevel(context: Context): String = try {
        com.overdrive.app.byd.dilink5.Dilink5SdkInjector.ensure(context)
        val device = com.overdrive.app.byd.BydDeviceHelper.getDevice(
            "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice", context)
        if (device == null) "no-device"
        else com.overdrive.app.byd.BydDeviceHelper.callGetter(device, "getPowerLevel")?.toString() ?: "null"
    } catch (t: Throwable) {
        describe(t)
    }

    private fun readOne(manager: CarPropertyManager, id: Int): String = try {
        val config = manager.getCarPropertyConfig(id)
        if (config == null) {
            "no-config(0x" + Integer.toHexString(id) + ")"
        } else {
            val value = manager.getIntProperty(id, 0)
            value.toString() + "(0x" + Integer.toHexString(id) + ")"
        }
    } catch (t: Throwable) {
        describe(t) + "(0x" + Integer.toHexString(id) + ")"
    }

    internal fun describe(t: Throwable): String {
        val msg = t.message?.replace('\n', ' ')?.take(160)
        return t.javaClass.simpleName + (if (msg.isNullOrEmpty()) "" else ": $msg")
    }
}
