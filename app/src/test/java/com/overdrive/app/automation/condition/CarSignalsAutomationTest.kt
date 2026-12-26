package com.overdrive.app.automation.condition

import com.overdrive.app.automation.AutomationCondition
import com.overdrive.app.automation.type.EnumType
import com.overdrive.app.automation.type.IntType
import com.overdrive.app.automation.type.StringType
import com.overdrive.glasskit.car.CarSignals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The car value catalog is the single list of the readings automations know: every advertised vehicle condition, with
 * each of its area, side, seat or type variants, has exactly one catalog key (or a declared alias), and every catalog
 * address is one of them, with the condition's own words and kind. A new condition without a key fails here.
 */
class CarSignalsAutomationTest {
    private val conditions = Conditions()

    /** Advertised conditions that are no vehicle reading: the calendar, a rule's own variables and MQTT, SafeKeep, boot. */
    private val notReadings = setOf("time", "day", "dayOfMonth", "month", "boot", "variable", "mqttTrigger",
        "safeKeepState", "safeKeepBacklog", "safeKeepLastError", "safeKeepClipSaved",
        // Read live from Android and other apps, not from the car.
        "appWindow", "appRunning", "audioMode", "mediaSession", "clusterProjection", "routeGuidance",
        // OverDrive's own seat positions and their apply.
        "seatPositionGoogleAccount", "seatPositionApplied")

    @Suppress("UNCHECKED_CAST")
    private fun advertised(): List<EventCondition> {
        val f = Conditions::class.java.getDeclaredField("conditions")
        f.isAccessible = true
        val map = f.get(conditions) as Map<String, EventCondition>
        return map.values.filter { conditions.isAdvertised(it.label.id) && it.label.id !in notReadings }
    }

    /** Every address a condition reads: its type with each combination of its variables' options. */
    private fun variants(c: EventCondition): List<EventData> {
        var combos: List<Map<String, String>> = listOf(emptyMap())
        for (v in c.variables) {
            combos = combos.flatMap { m -> v.options.map { o -> m + (v.label.id to o.id) } }
        }
        return combos.map { if (it.isEmpty()) EventData(c.label.id) else EventData(c.label.id, it) }
    }

    private fun address(a: String): EventData =
        AutomationCondition.resolveSignalAddress(a) ?: error("address $a doesn't parse")

    private val catalog: Map<EventData, CarSignals.Signal> by lazy {
        CarSignals.ALL.filter { it.auto != null }.associateBy { address(it.auto!!) }
    }
    private val aliases: Set<EventData> by lazy { CarSignals.AUTO_ALIASES.keys.map { address(it) }.toSet() }

    @Test
    fun everyAdvertisedReadingHasAKey() {
        val missing = ArrayList<String>()
        for (c in advertised()) for (e in variants(c)) {
            if (e !in catalog && e !in aliases) missing.add(e.type + e.variables)
        }
        if (missing.isNotEmpty()) fail("automation readings without a car value key: $missing")
    }

    @Test
    fun everyCatalogAddressIsAnAdvertisedReading() {
        val all = advertised().flatMap { variants(it) }.toSet()
        for ((e, s) in catalog) assertTrue("${s.key} reads ${s.auto}, which no advertised condition is", e in all)
        for (a in aliases) assertTrue("alias $a", a in all)
    }

    @Test
    fun catalogKindsMatchTheConditions() {
        val byType = advertised().associateBy { it.label.id }
        for ((e, s) in catalog) {
            val c = byType[e.type]
            assertNotNull(s.key, c)
            val value = c!!.value
            when (s.type) {
                CarSignals.Type.NUMBER -> assertTrue("${s.key}: ${value.javaClass.simpleName}", value is IntType)
                CarSignals.Type.BOOL -> {
                    val words = (value as? EnumType)?.options?.map { it.id }?.toSet()
                    assertNotNull(s.key, words)
                    assertTrue("${s.key} yes word ${s.onWord}", s.onWord in words!!)
                    assertTrue("${s.key} no word ${s.offWord}", s.offWord in words)
                }
                CarSignals.Type.ENUM -> {
                    val words = (value as? EnumType)?.options?.map { it.id }?.toSet()
                    assertNotNull(s.key, words)
                    // seat-levels: a word only the launcher's own reading says (a seat's third level, "max", which the
                    // automations call high) is no condition word; every other one is
                    for (o in s.options) if (!o.homeOnly) assertTrue("${s.key} option ${o.value}", o.value in words!!)
                    for (o in s.options) if (o.homeOnly) assertTrue("${s.key} ${o.value}", s.source == CarSignals.Source.HOME)
                }
                CarSignals.Type.TEXT -> assertTrue(s.key, value is StringType)
            }
        }
    }
}
