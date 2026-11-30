package com.overdrive.app.byd.can

import java.util.Locale

/** One receive-table entry: a CAN report ID and its first selector, the mux of multiplexed frames. */
data class CanKey(val id: Int, val sel: Int) {
    init {
        require(id in 0 until MAX_ID && sel in 0..255) { "invalid CAN key $id/$sel" }
    }

    internal val packed: Long get() = pack(id, sel)

    override fun toString(): String = String.format(Locale.ROOT, "%03x/%d", id, sel)

    companion object {
        /** Report header: big-endian ID, then the two selectors. The payload follows. */
        const val HEADER_BYTES = 6
        private const val MAX_ID = 1 shl 29

        internal fun pack(id: Int, sel: Int): Long = (id.toLong() and 0xffffffffL shl 8) or (sel.toLong() and 0xff)

        /** The routing key of a report with a complete header. */
        internal fun packedOf(frame: ByteArray): Long = pack(idOf(frame), frame[4].toInt() and 0xff)

        internal fun idOf(frame: ByteArray): Int = ((frame[0].toInt() and 0xff) shl 24) or
            ((frame[1].toInt() and 0xff) shl 16) or ((frame[2].toInt() and 0xff) shl 8) or (frame[3].toInt() and 0xff)
    }
}
