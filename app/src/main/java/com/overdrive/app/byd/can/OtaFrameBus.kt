package com.overdrive.app.byd.can

import android.content.Context
import com.overdrive.app.byd.BydDeviceHelper
import com.overdrive.app.byd.OtaReportListeners
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * The process's one dynamic-report listener. The SDK keeps a single narrow listener per process and
 * hands it the frames of every receive-table ID, so each table client attaches here for its own keys.
 */
class OtaFrameBus internal constructor(private val sdk: Sdk) {

    /** Runs on the SDK callback thread: never block there or take a lock that is held around SDK calls. */
    interface Client {
        /** The whole report: the six-byte header, then the payload. Read it only; it is shared. */
        fun onFrame(frame: ByteArray)

        /** The listener reported an error or an unreadable frame. Re-attach to get a fresh listener. */
        fun onError()
    }

    /** One client's keys. [close] detaches it; when it cannot remove the SDK listener it throws and can be retried. */
    inner class Attachment internal constructor(internal val keys: Set<Long>, internal val client: Client) : AutoCloseable {
        @Throws(Exception::class)
        override fun close() = detach(this)
    }

    internal fun interface Sdk {
        /** Registers a listener that forwards each callback's method name and arguments to [sink]. */
        @Throws(Exception::class)
        fun register(context: Context?, sink: (String, Array<out Any?>?) -> Unit): Registration
    }

    internal fun interface Registration {
        /** Throws when the SDK still holds the listener afterwards. */
        @Throws(Exception::class)
        fun unregister()
    }

    private val lock = Any()
    private val attachments = ArrayList<Attachment>()
    private var registration: Registration? = null
    @Volatile private var generation = 0
    @Volatile private var failed = false
    @Volatile private var routes: Routes = Routes.EMPTY
    @Volatile private var clients: Array<Client> = emptyArray()
    // The SDK's event value class and its frame field, looked up once instead of per frame.
    private class FrameField(val owner: Class<*>, val field: java.lang.reflect.Field)
    @Volatile private var frameField: FrameField? = null

    /** Starts [client] on [keys], registering the SDK listener first if none is live. */
    @Throws(Exception::class)
    fun attach(context: Context?, keys: Collection<CanKey>, client: Client): Attachment = synchronized(lock) {
        val current = registration
        if (current != null && failed) {
            // A failed listener is replaced for every client, as each owner used to re-register its own.
            current.unregister()
            registration = null
        }
        // Published first, so an error or a frame during registration reaches the client.
        val attachment = Attachment(keys.mapTo(HashSet()) { it.packed }, client)
        attachments += attachment
        publish()
        if (registration == null) {
            val next = generation + 1
            generation = next
            failed = false
            try {
                registration = sdk.register(context) { method, args -> deliver(next, method, args) }
            } catch (unavailable: Throwable) {
                attachments -= attachment
                publish()
                throw unavailable
            }
        }
        attachment
    }

    private fun detach(attachment: Attachment) = synchronized(lock) {
        if (attachments.remove(attachment)) publish()
        if (attachments.isEmpty()) {
            registration?.let {
                it.unregister()
                registration = null
            }
        }
    }

    /** Runs for every frame of every receive-table ID: no boxing, no reflection lookup, no map entry. */
    internal fun deliver(from: Int, method: String, args: Array<out Any?>?) {
        if (from != generation) return
        if (method == "onError") return fail()
        if (method != "onDataEventChanged" || args == null || args.size != 2) return
        val type = args[0] as? Int ?: return
        if (type != OtaReportListeners.DYNAMIC_REPORT) return
        val value = args[1] ?: return
        val frame = try {
            var cached = frameField
            if (cached == null || cached.owner !== value.javaClass) {
                cached = FrameField(value.javaClass, value.javaClass.getField("bufferDataValue"))
                frameField = cached
            }
            cached.field.get(value)
        } catch (unreadable: ReflectiveOperationException) {
            return fail()
        } catch (unreadable: RuntimeException) {
            return fail()
        }
        if (frame !is ByteArray || frame.size < CanKey.HEADER_BYTES) return
        val targets = routes.get(CanKey.packedOf(frame)) ?: return
        for (client in targets) {
            try {
                client.onFrame(frame)
            } catch (ignored: RuntimeException) {
                // One faulty client must not starve the others.
            }
        }
    }

    private fun fail() {
        failed = true
        for (client in clients) {
            try {
                client.onError()
            } catch (ignored: RuntimeException) {
                // Each client recovers on its own.
            }
        }
    }

    private fun publish() {
        val next = HashMap<Long, Array<Client>>()
        for (attachment in attachments) {
            for (key in attachment.keys) next[key] = (next[key] ?: emptyArray()) + attachment.client
        }
        routes = Routes.of(next)
        clients = attachments.map { it.client }.toTypedArray()
    }

    /** Packed key -> clients, as sorted primitive keys: a lookup per frame boxes nothing. */
    internal class Routes private constructor(private val keys: LongArray, private val targets: Array<Array<Client>>) {
        fun get(key: Long): Array<Client>? {
            val at = java.util.Arrays.binarySearch(keys, key)
            return if (at >= 0) targets[at] else null
        }

        companion object {
            val EMPTY = Routes(LongArray(0), emptyArray())

            fun of(map: Map<Long, Array<Client>>): Routes {
                val keys = map.keys.toLongArray().also { it.sort() }
                return Routes(keys, Array(keys.size) { map.getValue(keys[it]) })
            }
        }
    }

    companion object {
        /** This process's bus. The drive-mode and ADAS reports share its listener. */
        @JvmField
        val shared = OtaFrameBus(SdkListener)
    }
}

/** Registers the bus's proxy on the OTA device without replacing another client's native filter. */
internal object SdkListener : OtaFrameBus.Sdk {
    private const val OTA_DEVICE = "android.hardware.bydauto.ota.BYDAutoOtaDevice"

    override fun register(context: Context?, sink: (String, Array<out Any?>?) -> Unit): OtaFrameBus.Registration {
        val device = BydDeviceHelper.getDevice(OTA_DEVICE, context) ?: throw IOException("OTA device unavailable")
        return registerOn(device, sink)
    }

    fun registerOn(device: Any, sink: (String, Array<out Any?>?) -> Unit): OtaFrameBus.Registration {
        val type = Class.forName("android.hardware.IBYDAutoListener", false, device.javaClass.classLoader)
        // The SDK hashes its listeners on every event; box the identity hash once.
        var boxedHash: Any? = null
        val listener = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args?.getOrNull(0)
                "hashCode" -> boxedHash ?: System.identityHashCode(self).also { boxedHash = it }
                "toString" -> "OtaFrameBusListener"
                else -> {
                    sink(method.name, args)
                    null
                }
            }
        }
        val registered = try {
            OtaReportListeners.register(device, type, listener)
        } catch (failure: Throwable) {
            removeStored(device, type, listener)
            throw failure
        }
        if (!registered) {
            removeStored(device, type, listener)
            throw IOException("dynamic report listener unavailable")
        }
        return OtaFrameBus.Registration {
            if (OtaReportListeners.contains(device, listener)) {
                device.javaClass.getMethod("unregisterListener", type).invoke(device, listener)
                if (OtaReportListeners.contains(device, listener)) throw IOException("report listener retained")
            }
        }
    }

    // The SDK may store the proxy before failing; a leaked narrow listener would refuse every later attach.
    private fun removeStored(device: Any, type: Class<*>, listener: Any) {
        try {
            if (OtaReportListeners.contains(device, listener)) {
                device.javaClass.getMethod("unregisterListener", type).invoke(device, listener)
            }
        } catch (ignored: Exception) {
            // The registration failure is the one to report.
        }
    }
}
