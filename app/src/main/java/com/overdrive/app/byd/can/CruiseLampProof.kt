package com.overdrive.app.byd.can

import java.io.File
import java.io.IOException

/**
 * Whether this car's cruise lamps are known to work, kept in the scratch root so that every later ignition starts with
 * the lamp check armed (AdasCanState.noteAccLamp). A lamp proves itself by reading lit on two cruise checks in a row
 * while the ADAS report says cruise is active: a single stray reading must not arm the check on a car whose lamps never
 * light, because the proof outlives the drive. The file holds the firmware build it was proven on ([build]); another
 * build starts unproven, since a firmware update can change what the instrument registers report. The DiLink 3 of
 * field log 2026-12-02 never lit a lamp, so it stays unproven and its CAN cruise stays trusted.
 */
class CruiseLampProof internal constructor(private val file: File?, private val build: () -> String?) {
    private val lock = Any()
    @Volatile private var known: Boolean? = null

    /** True once a lamp has proven itself on this firmware build, in this daemon life or an earlier one. */
    fun proven(): Boolean = known ?: synchronized(lock) { known ?: load().also { known = it } }

    /**
     * Records the proof; true when it is new. The file is written once, through a rename, so a crash never leaves half
     * a record; when it cannot be written the proof lasts for this daemon life.
     */
    internal fun confirm(): Boolean = synchronized(lock) {
        if (proven()) return false
        known = true
        val target = file ?: return true
        val stamp = build() ?: return true
        try {
            val tmp = File(target.path + ".tmp")
            tmp.writeText(stamp + "\n")
            if (!tmp.renameTo(target)) tmp.delete()
        } catch (unwritable: IOException) {
            // Proven for this daemon life only.
        } catch (unwritable: SecurityException) {
        }
        true
    }

    private fun load(): Boolean {
        val target = file ?: return false
        val stamp = build() ?: return false
        return try {
            target.isFile && target.readText().trim() == stamp.trim()
        } catch (unreadable: IOException) {
            false
        } catch (unreadable: SecurityException) {
            false
        }
    }

    companion object {
        const val FILE_NAME = "overdrive_cruise_lamps.proven"

        /** A proof that lasts only as long as this object, for monitors without a scratch root. */
        @JvmStatic
        fun inMemory() = CruiseLampProof(null) { null }
    }
}
