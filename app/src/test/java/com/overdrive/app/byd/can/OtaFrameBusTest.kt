package com.overdrive.app.byd.can

import android.content.Context
import android.hardware.IBYDAutoListener
import com.overdrive.app.byd.OtaReportListeners
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class OtaFrameBusTest {
    @Test
    fun clientsShareOneListenerAndReceiveOnlyTheirOwnIdAndSelector() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val mode = Recorder()
        val adas = Recorder()
        bus.attach(null, listOf(CanKey(0x342, 0)), mode)
        bus.attach(null, listOf(CanKey(0x418, 0), CanKey(0x295, 1)), adas)
        assertEquals(1, sdk.registrations)

        sdk.frame(frame(0x342, 0, 0, 0x30))
        sdk.frame(frame(0x418, 0, 0, 0x05))
        sdk.frame(frame(0x295, 1, 0, 1))
        sdk.frame(frame(0x295, 2, 0, 2))
        sdk.frame(frame(0x180, 0, 0, 7))
        sdk.frame(byteArrayOf(0, 0, 3, 0x42, 0))

        assertEquals(listOf(0x342), mode.ids())
        assertEquals(listOf(0x418, 0x295), adas.ids())
        assertArrayEquals(frame(0x342, 0, 0, 0x30), mode.frames[0])
    }

    @Test
    fun theLastDetachRemovesTheListenerAndOnlyThatOne() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val first = bus.attach(null, listOf(CanKey(0x342, 0)), Recorder())
        val second = bus.attach(null, listOf(CanKey(0x418, 0)), Recorder())
        first.close()
        assertEquals(0, sdk.unregistrations)
        second.close()
        assertEquals(1, sdk.unregistrations)
        second.close()
        assertEquals(1, sdk.unregistrations)

        bus.attach(null, listOf(CanKey(0x418, 0)), Recorder())
        assertEquals(2, sdk.registrations)
    }

    @Test
    fun errorsReachEveryClientAndTheNextAttachReplacesTheListener() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val mode = Recorder()
        val adas = Recorder()
        val modeAttachment = bus.attach(null, listOf(CanKey(0x342, 0)), mode)
        bus.attach(null, listOf(CanKey(0x418, 0)), adas)
        val broken = sdk.sinks.last()

        broken("onError", arrayOf(1, "dead"))
        assertEquals(1, mode.errors)
        assertEquals(1, adas.errors)

        modeAttachment.close()
        bus.attach(null, listOf(CanKey(0x342, 0)), mode)
        assertEquals(2, sdk.registrations)
        assertEquals(1, sdk.unregistrations)

        broken("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x418, 0, 0, 1))))
        assertTrue(adas.frames.isEmpty())
        sdk.frame(frame(0x418, 0, 0, 1))
        sdk.frame(frame(0x342, 0, 0, 0x20))
        assertEquals(listOf(0x418), adas.ids())
        assertEquals(listOf(0x342), mode.ids())
    }

    @Test
    fun anUnreadableReportFailsTheListenerLikeAnSdkError() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val client = Recorder()
        bus.attach(null, listOf(CanKey(0x342, 0)), client)
        sdk.sinks.last()("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, "no buffer"))
        assertEquals(1, client.errors)

        sdk.sinks.last()("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(null)))
        sdk.sinks.last()("onDataEventChanged", arrayOf(0x12, Value(frame(0x342, 0, 0, 1))))
        sdk.sinks.last()("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT))
        assertEquals(1, client.errors)
        assertTrue(client.frames.isEmpty())
    }

    @Test
    fun aRetainedListenerIsReusedAndItsRemovalRetried() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val attachment = bus.attach(null, listOf(CanKey(0x418, 0)), Recorder())
        sdk.retain = true
        try {
            attachment.close()
            fail("retained listener must surface")
        } catch (expected: IOException) {
        }
        val again = bus.attach(null, listOf(CanKey(0x418, 0)), Recorder())
        assertEquals(1, sdk.registrations)
        sdk.retain = false
        attachment.close()
        assertEquals(0, sdk.unregistrations)
        again.close()
        assertEquals(1, sdk.unregistrations)
    }

    @Test
    fun aFailedRegistrationLeavesNothingToRemove() {
        val sdk = FakeSdk()
        sdk.refuse = true
        val bus = OtaFrameBus(sdk)
        try {
            bus.attach(null, listOf(CanKey(0x418, 0)), Recorder())
            fail("refused registration must surface")
        } catch (expected: IOException) {
        }
        sdk.refuse = false
        bus.attach(null, listOf(CanKey(0x418, 0)), Recorder()).close()
        assertEquals(1, sdk.registrations)
        assertEquals(1, sdk.unregistrations)
    }

    @Test
    fun anErrorOrFrameDuringRegistrationReachesTheAttachingClient() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val client = Recorder()
        sdk.duringRegistration = { sink ->
            sink("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x342, 0, 0, 0x20))))
            sink("onError", arrayOf(1, "dead"))
        }
        bus.attach(null, listOf(CanKey(0x342, 0)), client)
        assertEquals(listOf(0x342), client.ids())
        assertEquals(1, client.errors)
    }

    @Test
    fun aFailedRegistrationRollsTheClientBack() {
        val sdk = FakeSdk()
        val bus = OtaFrameBus(sdk)
        val client = Recorder()
        sdk.duringRegistration = { sink ->
            sink("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x342, 0, 0, 0x20))))
            throw IOException("binder died")
        }
        try {
            bus.attach(null, listOf(CanKey(0x342, 0)), client)
            fail("the registration failure must surface")
        } catch (expected: IOException) {
        }
        assertEquals(1, client.frames.size)
        sdk.lastSink!!("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x342, 0, 0, 0x30))))
        sdk.lastSink!!("onError", arrayOf(1, "dead"))
        assertEquals(1, client.frames.size)
        assertEquals(0, client.errors)

        sdk.duringRegistration = null
        val again = Recorder()
        bus.attach(null, listOf(CanKey(0x342, 0)), again).close()
        assertEquals(1, sdk.registrations)
        assertEquals(1, sdk.unregistrations)
    }

    @Test
    fun aProxyTheSdkStoredBeforeFailingIsRemovedSoLaterAttachesWork() {
        val device = FakeDevice()
        device.failAfterStoring = true
        try {
            SdkListener.registerOn(device) { _, _ -> }
            fail("the SDK failure must surface")
        } catch (expected: java.lang.reflect.InvocationTargetException) {
        }
        assertTrue(device.mIBYDAutoListenerMap.listeners.isEmpty())
        device.failAfterStoring = false
        val registration = SdkListener.registerOn(device) { _, _ -> }
        assertEquals(1, device.mIBYDAutoListenerMap.listeners.size)
        registration.unregister()
        assertTrue(device.mIBYDAutoListenerMap.listeners.isEmpty())
    }

    @Test
    fun theDeviceListenerKeepsAnotherNarrowFilterAndUnregistersCleanly() {
        val device = FakeDevice()
        val received = ArrayList<String>()
        device.mIBYDAutoListenerMap.narrowOnly = true
        try {
            SdkListener.registerOn(device) { method, _ -> received += method }
            fail("a foreign narrow filter must not be replaced")
        } catch (expected: IOException) {
        }
        assertEquals(0, device.registrations)

        device.mIBYDAutoListenerMap.narrowOnly = false
        val registration = SdkListener.registerOn(device) { method, _ -> received += method }
        val listener = device.mIBYDAutoListenerMap.listeners.single()
        assertTrue(OtaReportListeners.contains(device, listener))
        val handler = Proxy.getInvocationHandler(listener)
        handler.invoke(listener, Callbacks::class.java.getMethod("onDataEventChanged", Int::class.java, Any::class.java),
            arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x342, 0, 0, 1))))
        assertEquals(listOf("onDataEventChanged"), received)
        assertEquals("OtaFrameBusListener", listener.toString())
        assertTrue(listener == listener)

        registration.unregister()
        assertFalse(OtaReportListeners.contains(device, listener))
    }

    @Test
    fun theSharedBusDispatchesFramesFromTheRealSdkListener() {
        val device = FakeDevice()
        val bus = OtaFrameBus { _: Context?, sink -> SdkListener.registerOn(device, sink) }
        val client = Recorder()
        val attachment = bus.attach(null, listOf(CanKey(0x342, 0)), client)
        val listener = device.mIBYDAutoListenerMap.listeners.single()
        Proxy.getInvocationHandler(listener).invoke(listener,
            Callbacks::class.java.getMethod("onDataEventChanged", Int::class.java, Any::class.java),
            arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame(0x342, 0, 0, 0x10))))
        assertEquals(listOf(0x342), client.ids())
        attachment.close()
        assertTrue(device.mIBYDAutoListenerMap.listeners.isEmpty())
    }

    private class Recorder : OtaFrameBus.Client {
        val frames = ArrayList<ByteArray>()
        var errors = 0
        override fun onFrame(frame: ByteArray) { frames += frame }
        override fun onError() { errors++ }
        fun ids() = frames.map { CanKey.idOf(it) }
    }

    class Value(@JvmField val bufferDataValue: ByteArray?)

    interface Callbacks {
        fun onDataEventChanged(id: Int, value: Any?)
    }

    private class FakeSdk : OtaFrameBus.Sdk {
        val sinks = ArrayList<(String, Array<out Any?>?) -> Unit>()
        var registrations = 0
        var unregistrations = 0
        var retain = false
        var refuse = false
        var duringRegistration: (((String, Array<out Any?>?) -> Unit) -> Unit)? = null
        var lastSink: ((String, Array<out Any?>?) -> Unit)? = null

        override fun register(context: Context?, sink: (String, Array<out Any?>?) -> Unit): OtaFrameBus.Registration {
            if (refuse) throw IOException("dynamic report listener unavailable")
            lastSink = sink
            duringRegistration?.invoke(sink)
            registrations++
            sinks += sink
            return OtaFrameBus.Registration {
                if (retain) throw IOException("report listener retained")
                unregistrations++
            }
        }

        fun frame(bytes: ByteArray) = sinks.last()("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(bytes)))
    }

    class FakeDevice {
        @JvmField val mIBYDAutoListenerMap = FakeListenerMap()
        var registrations = 0
        var failAfterStoring = false

        fun registerListener(listener: IBYDAutoListener, ids: IntArray) {
            assertArrayEquals(intArrayOf(OtaReportListeners.DYNAMIC_REPORT), ids)
            registrations++
            mIBYDAutoListenerMap.listeners += listener
            if (failAfterStoring) throw IllegalStateException("binder died after storing the listener")
        }

        fun unregisterListener(listener: IBYDAutoListener) {
            mIBYDAutoListenerMap.listeners -= listener
        }
    }

    class FakeListenerMap {
        var narrowOnly = false
        val listeners = LinkedHashSet<Any>()
        fun isListenerEmpty() = !narrowOnly && listeners.isEmpty()
        fun isListenerAllIdsEmpty() = true
        fun getIdListeners(id: Int): Collection<Any> = listeners
    }

    companion object {
        fun frame(id: Int, sel1: Int, sel2: Int, vararg payload: Int): ByteArray {
            val out = ByteArray(CanKey.HEADER_BYTES + 8)
            out[0] = (id ushr 24).toByte()
            out[1] = (id ushr 16).toByte()
            out[2] = (id ushr 8).toByte()
            out[3] = id.toByte()
            out[4] = sel1.toByte()
            out[5] = sel2.toByte()
            payload.forEachIndexed { i, b -> out[CanKey.HEADER_BYTES + i] = b.toByte() }
            return out
        }
    }
}
