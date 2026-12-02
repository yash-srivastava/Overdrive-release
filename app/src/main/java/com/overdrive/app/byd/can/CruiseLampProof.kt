package com.overdrive.app.byd.can

import java.io.File
import java.io.IOException

/**
 * Whether this car's cruise lamps are known to work, kept in the scratch root so that every later ignition starts with
 * the lamp check armed (AdasCanState.noteAccLamp). A lamp proves itself by reading lit on two cruise checks in a row
 * while the ADAS report says cruise is active: a single stray reading must not arm the check on a car whose lamps never
 * light, because the proof outlives the drive. The file holds the lamp reader's version and the firmware build it was
 * proven on ([stamp]); another reader or build starts unproven, since either can change what the lamps report. The
 * proof is withdrawn ([disarm]) when the lamps stop working on the same build. The DiLink 3 of field log 2026-12-02
 * never lit a lamp, so it stays unproven and its CAN cruise stays trusted.
 */
class CruiseLampProof internal constructor(private val file: File?, private val build: () -> String?) {
    private val lock = Any()
    @Volatile private var known: Boolean? = null

    /** True while a lamp has proven itself on this reader and build, in this daemon life or an earlier one. */
    fun proven(): Boolean = known ?: synchronized(lock) { known ?: load().also { known = it } }

    /**
     * Records the proof; true when it is new. The file is written once, through a rename, so a crash never leaves half
     * a record; when it cannot be written the proof lasts for this daemon life.
     */
    internal fun confirm(): Boolean = synchronized(lock) {
        if (proven()) return false
        known = true
        val target = file ?: return true
        val record = build()?.let { stamp(it) } ?: return true
        try {
            val tmp = File(target.path + ".tmp")
            tmp.writeText(record + "\n")
            if (!tmp.renameTo(target)) tmp.delete()
        } catch (unwritable: IOException) {
            // Proven for this daemon life only.
        } catch (unwritable: SecurityException) {
        }
        true
    }

    /**
     * Withdraws the proof; true when there was one. The file goes too, or, where it cannot be deleted, no longer holds
     * a stamp, so no later daemon life starts proven.
     */
    internal fun disarm(): Boolean = synchronized(lock) {
        if (!proven()) return false
        known = false
        val target = file ?: return true
        try {
            if (!target.delete() && target.exists()) target.writeText("withdrawn\n")
        } catch (unwritable: IOException) {
        } catch (unwritable: SecurityException) {
        }
        true
    }

    private fun load(): Boolean {
        val target = file ?: return false
        val expected = build()?.let { stamp(it) } ?: return false
        return try {
            target.isFile && target.readText().trim() == expected
        } catch (unreadable: IOException) {
            false
        } catch (unreadable: SecurityException) {
            false
        }
    }

    companion object {
        const val FILE_NAME = "overdrive_cruise_lamps.proven"

        /**
         * The version of the cruise lamp reader (BydDataCollector.readCruiseLampsNow). Raise it whenever that reader
         * changes what it reports, and every car proves its lamps again.
         */
        const val READER_VERSION = 1

        /** The record of a proof on firmware [build], read with lamp reader [reader]. */
        @JvmStatic
        @JvmOverloads
        fun stamp(build: String, reader: Int = READER_VERSION): String = "reader $reader, build ${build.trim()}"

        /** A proof that lasts only as long as this object, for monitors without a scratch root. */
        @JvmStatic
        fun inMemory() = CruiseLampProof(null) { null }
    }
}
