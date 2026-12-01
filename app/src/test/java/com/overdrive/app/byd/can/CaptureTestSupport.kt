package com.overdrive.app.byd.can

import java.io.File

/** One record read back from a capture file, as tools/adas-can/adas_can_capture.py reads it. */
internal class CapturedRecord(
    val session: Int,
    val segment: Int,
    val ticks: Long,
    val id: Int,
    val sel: Int,
    val sel2: Int,
    val payload: ByteArray,
    val length: Int,
    val flags: Int,
    val speed: Int,
    val steering: Int,
    val yaw: Int,
    val gear: Int,
    val egoAge: Int,
    val decode: Int,
    val drops: Int,
) {
    val key: String get() = CanKey(id, sel).toString()
}

/** The header fields of one segment. */
internal class CapturedHeader(val bytes: ByteArray) {
    val magic = String(bytes, 0, 4, Charsets.US_ASCII)
    val version = CaptureFormat.short(bytes, 4)
    val headerBytes = CaptureFormat.short(bytes, 6)
    val recordBytes = CaptureFormat.short(bytes, 8)
    val segment = CaptureFormat.short(bytes, 10)
    val session = CaptureFormat.int(bytes, 12)
    val wallMs = long(16)
    val startNs = long(24)
    val tickNs = CaptureFormat.int(bytes, 32)
    val flags = CaptureFormat.int(bytes, 36)
    val minutes = CaptureFormat.int(bytes, 40)
    val capKib = CaptureFormat.int(bytes, 44)

    private fun long(at: Int) = (CaptureFormat.int(bytes, at).toLong() and 0xffffffffL) or (CaptureFormat.int(bytes, at + 4).toLong() shl 32)
}

internal object CaptureTestSupport {
    fun header(file: File) = CapturedHeader(file.readBytes().copyOf(CaptureFormat.HEADER_BYTES))

    /** Every whole record in [dir], in session and segment order; a torn tail is skipped. */
    fun read(dir: File): List<CapturedRecord> = CaptureFiles(dir, Long.MAX_VALUE).list().flatMap { file ->
        val b = file.readBytes()
        val h = CapturedHeader(b.copyOf(CaptureFormat.HEADER_BYTES))
        check(h.magic == "ODCN") { "${file.name} is not a capture" }
        (0 until (b.size - h.headerBytes) / h.recordBytes).map { i ->
            val o = h.headerBytes + i * h.recordBytes
            CapturedRecord(
                session = h.session,
                segment = h.segment,
                ticks = CaptureFormat.int(b, o).toLong() and 0xffffffffL,
                id = CanKey.idOf(b.copyOfRange(o + 4, o + 10)),
                sel = b[o + 8].toInt() and 0xff,
                sel2 = b[o + 9].toInt() and 0xff,
                payload = b.copyOfRange(o + 10, o + 18),
                length = b[o + 18].toInt() and 0xff,
                flags = b[o + 19].toInt() and 0xff,
                speed = CaptureFormat.short(b, o + 20),
                steering = CaptureFormat.short(b, o + 22).toShort().toInt(),
                yaw = CaptureFormat.short(b, o + 24).toShort().toInt(),
                gear = b[o + 26].toInt() and 0xff,
                egoAge = b[o + 27].toInt() and 0xff,
                decode = b[o + 28].toInt() and 0xff,
                drops = CaptureFormat.short(b, o + 30),
            )
        }
    }

    /** A whole report: big-endian ID, the selectors, then [payload]. */
    fun frame(id: Int, sel: Int, payload: ByteArray, sel2: Int = 0): ByteArray =
        byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte(), sel.toByte(), sel2.toByte()) + payload

    /** Eight payload bytes with LSB-first fields, as AdasCanDecoder reads them: (start, length, value). */
    fun payload(vararg fields: Triple<Int, Int, Int>): ByteArray {
        val bytes = ByteArray(AdasCanDecoder.PAYLOAD_BYTES)
        for ((start, length, value) in fields) {
            for (i in 0 until length) {
                val bit = start + i
                if ((value shr i) and 1 == 1) bytes[bit / 8] = (bytes[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            }
        }
        return bytes
    }

    /** A front-layout object: x 8+8, y 40+11, type 20+4, primary 19. */
    fun front(mux: Int, xRaw: Int, yRaw: Int, type: Int, primary: Int = 0) =
        payload(Triple(0, 8, mux), Triple(8, 8, xRaw), Triple(40, 11, yRaw), Triple(20, 4, type), Triple(19, 1, primary))

    /** A rear-layout slot: y 16+11, type 48+4, primary 47. */
    fun rear(mux: Int, xRaw: Int, yRaw: Int, type: Int) =
        payload(Triple(0, 8, mux), Triple(8, 8, xRaw), Triple(16, 11, yRaw), Triple(48, 4, type))
}

/** Fixed ego readings that count how often they are read. */
internal class FakeEgo(
    var speed: Double = 72.5,
    var gear: Int = 4,
    var steering: Double = -12.3,
    var yaw: Double = Double.NaN,
) : CaptureEgo {
    var reads = 0

    override fun speedKmh(): Double {
        reads++
        return speed
    }

    override fun gear() = gear

    override fun steeringDeg() = steering

    override fun yawRateDps() = yaw
}
