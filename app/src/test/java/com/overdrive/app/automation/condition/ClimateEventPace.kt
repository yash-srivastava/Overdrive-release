package com.overdrive.app.automation.condition

/** Tests outside the package: the climate poller's schedule and pace. */
object ClimateEventPace {
    fun scheduled(): Boolean = ClimateEvent.isScheduledForTest()
    fun period(): Long = ClimateEvent.periodForTest()
}
