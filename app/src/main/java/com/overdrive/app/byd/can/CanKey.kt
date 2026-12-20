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
        /** The CAN data bytes of a report. */
        const val DATA_BYTES = 8
        /**
         * #2337: DiLink 5 firmware 23.1.83 (Song Plus EV) puts a 4-byte big-endian millisecond clock in front of
         * every report's CAN data, so its payloads are 12 bytes and the data is the last 8. Classic 8-byte payloads
         * carry no prefix.
         */
        const val CLOCK_PREFIX_BYTES = 4

        /** Where a report's CAN data starts: after the header, and after the clock prefix of a 12-byte payload. */
        @JvmStatic
        fun dataOffset(frame: ByteArray): Int =
            if (frame.size == HEADER_BYTES + CLOCK_PREFIX_BYTES + DATA_BYTES) HEADER_BYTES + CLOCK_PREFIX_BYTES
            else HEADER_BYTES
        private const val MAX_ID = 1 shl 29

        internal fun pack(id: Int, sel: Int): Long = (id.toLong() and 0xffffffffL shl 8) or (sel.toLong() and 0xff)

        /** The routing key of a report with a complete header. */
        internal fun packedOf(frame: ByteArray): Long = pack(idOf(frame), frame[4].toInt() and 0xff)

        internal fun idOf(frame: ByteArray): Int = ((frame[0].toInt() and 0xff) shl 24) or
            ((frame[1].toInt() and 0xff) shl 16) or ((frame[2].toInt() and 0xff) shl 8) or (frame[3].toInt() and 0xff)
    }
}
