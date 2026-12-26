package com.overdrive.app.launcher

/**
 * What a Custom Layouts map app's density leaves on the cluster display: [before], the override it had (null: none),
 * and [applied], ours; [changingTo] while the display goes from one to another, when either value is ours.
 */
internal data class HeldDensity(val before: Int?, val applied: Int, val changingTo: Int? = null)

/** One step of [ClusterAppDensity.holdForLayout], decided from what the display reads now. */
internal sealed interface LayoutDensityStep {
    /** Nothing to write; [record] is what stays held (null: nothing of ours is on the display). */
    data class Keep(val record: HeldDensity?) : LayoutDensityStep

    /**
     * Write [value] (0: reset) and read [expected] back; then [record] is held (null: the display has its own again).
     * [during] is saved first: it names whichever value the display shows if OverDrive stops in between.
     */
    data class Write(val value: Int, val expected: Int, val record: HeldDensity?, val during: HeldDensity) : LayoutDensityStep
}

/**
 * [requested] DPI for the map app, or 0 for what the display had without us. A value someone else set after ours is
 * theirs: it stays, and a new choice remembers it instead. Pure.
 */
internal fun layoutDensityStep(requested: Int, reading: DensityReading, held: HeldDensity?): LayoutDensityStep {
    val mine = held?.takeIf { densityJournalOwns(it.applied, it.changingTo, reading.effective) }
    val before = if (mine != null) mine.before else reading.override
    val own = before ?: reading.physical
    fun during(next: Int) = if (mine != null) HeldDensity(before, reading.effective, changingTo = next) else HeldDensity(before, next)
    if (requested == 0 || requested == own) {
        // Automatic, or exactly what the display had: nothing of ours stays on it.
        return if (mine == null || reading.effective == own) LayoutDensityStep.Keep(null)
            else LayoutDensityStep.Write(before ?: 0, own, null, during(own))
    }
    val record = HeldDensity(before, requested)
    return if (reading.effective == requested) LayoutDensityStep.Keep(record)
        else LayoutDensityStep.Write(requested, requested, record, during(requested))
}

/**
 * True when a record made for one display is for the one shown now. The cluster display can come back under another id
 * after the car was off; Android then gives it the saved density again, by its unique id. Pure.
 */
internal fun sameClusterDisplay(
    name: String, uniqueId: String, bootId: String, displayId: Int,
    nowName: String, nowUniqueId: String, nowBootId: String, nowDisplayId: Int,
): Boolean = name == nowName && if (uniqueId.isNotEmpty()) uniqueId == nowUniqueId
    else displayId == nowDisplayId && bootId.isNotEmpty() && bootId == nowBootId

private val layoutOwnerName = Regex("^layout:[1-9]\\d*$")

/** A record made by [ClusterAppDensity.holdForLayout], as opposed to a cast's. */
internal fun isLayoutDensityOwner(owner: String): Boolean = layoutOwnerName.matches(owner)
