package com.overdrive.app.monitor

import com.overdrive.app.byd.bodywork.BodyworkConstants
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.launcher.dilink5.cluster.Sealion7HdmiProjection

/**
 * Decides when to withhold wireless phone projection. One instance covers one boot of one car.
 * All timestamps are source elapsed-realtime milliseconds. There is no receiver or radio I/O.
 */
internal class Sealion7WirelessProjectionPolicy private constructor() {
    companion object {
        fun forVehicle(mode: String?, modelId: Any?, modelSource: Any?): Sealion7WirelessProjectionPolicy? =
            if (DiLink5Platform.isSelected(mode, null) && Sealion7HdmiProjection.isUserSelected(modelId, modelSource))
                Sealion7WirelessProjectionPolicy() else null
    }

    private var offAt = 0L
    private var localStartAt = 0L
    private var remoteStartAt = 0L
    // Lower bound for the latest cabin opening. Polled positions only bracket the edge.
    private var cabinOpeningAfter = 0L
    private val lastDoorSample = LongArray(BodyworkConstants.AREA_REAR_RIGHT + 1)
    private val doorState = IntArray(lastDoorSample.size) { -1 }

    /** Feed a history-admitted ignition sample. A remote start can raise both READY indicators. */
    @Synchronized
    fun observeIgnition(sample: DiLink5IgnitionEvidence.Sample) {
        val tupleAt = sample.newestEventNanos / 1_000_000L
        when (sample.accOn) {
            false -> {
                // An OFF tuple preceding the remote wake still matters for the OFF-only option.
                val crossesRemoteWake = tupleAt >= remoteStartAt && sample.accOnAfter(remoteStartAt) != false
                if (!crossesRemoteWake && sample.accOnAfter(localStartAt) == false) offAt = maxOf(offAt, tupleAt)
            }
            true -> if (sample.accOnAfter(offAt) == true) {
                val brakeAt = sample.brakeEvidenceAfter(offAt)
                if (brakeAt > 0) onConfirmedLocalStart(maxOf(brakeAt, tupleAt))
            }
            null -> Unit
        }
    }

    /** Includes a verified local automatic start on entry, if the car is configured for it. */
    @Synchronized
    fun onConfirmedLocalStart(startedAt: Long) {
        localStartAt = maxOf(localStartAt, startedAt)
    }

    /** Requires a confirmed remote episode start. The same episode retains its original timestamp. */
    @Synchronized
    fun onConfirmedRemoteStart(startedAt: Long) {
        remoteStartAt = maxOf(remoteStartAt, startedAt)
    }

    /** A timestamped OPEN transition from the typed bodywork callback, excluding initial snapshots. */
    @Synchronized
    fun onDoorEdge(area: Int, state: Int, occurredAt: Long) {
        if (area in BodyworkConstants.AREA_FRONT_DRIVER..BodyworkConstants.AREA_REAR_RIGHT &&
            state == BodyworkConstants.STATE_OPEN
        ) cabinOpeningAfter = maxOf(cabinOpeningAfter, occurredAt)
    }

    /** A poll can prove opening after the remote wake only if CLOSED was observed since that wake. */
    @Synchronized
    fun observeDoor(area: Int, state: Int, observedAt: Long) {
        if (area !in BodyworkConstants.AREA_FRONT_DRIVER..BodyworkConstants.AREA_REAR_RIGHT) return
        if (state != BodyworkConstants.STATE_CLOSED && state != BodyworkConstants.STATE_OPEN) return
        if (observedAt <= lastDoorSample[area]) return
        if (doorState[area] == BodyworkConstants.STATE_CLOSED && state == BodyworkConstants.STATE_OPEN) {
            cabinOpeningAfter = maxOf(cabinOpeningAfter, lastDoorSample[area])
        }
        doorState[area] = state
        lastDoorSample[area] = observedAt
    }

    enum class Receiver {
        /** Wireless auto-connect or a wireless session was enabled, with no pending user override. */
        ELIGIBLE,
        /** A recoverable, still-current hold owned by this policy for this particular receiver. */
        HELD_BY_POLICY,
        /** Receiver is unsupported, disabled, manually overridden, or its ownership is unknown. */
        LEAVE_ALONE
    }

    enum class Action { NONE, WITHHOLD_WIRELESS, RELEASE_OWN_HOLD }

    /** Evaluate each receiver independently. A cold policy cannot release an outstanding hold on a guess. */
    @Synchronized
    fun action(receiver: Receiver, whileOff: Boolean = false, duringRemoteHeating: Boolean = false): Action {
        val withhold = when {
            !whileOff && !duringRemoteHeating -> false
            duringRemoteHeating && remoteStartAt > offAt -> cabinOpeningAfter <= remoteStartAt
            offAt > localStartAt -> whileOff
            localStartAt > offAt -> false
            else -> return Action.NONE
        }
        return when {
            withhold && receiver == Receiver.ELIGIBLE -> Action.WITHHOLD_WIRELESS
            !withhold && receiver == Receiver.HELD_BY_POLICY -> Action.RELEASE_OWN_HOLD
            else -> Action.NONE
        }
    }
}
