package com.overdrive.app.navmap.cluster

import android.app.Notification
import android.graphics.drawable.Icon
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.overdrive.app.navmap.RouteSignal
import java.util.HashMap

/**
 * Optional Maps/Waze input, for the guidance on the driver display and for automations that ask whether a route runs
 * ([RouteSignal]); Android's Notification access permission is required.
 * Unknown or non-guidance notifications leave no invented arrows on the driver display.
 */
class ClusterNavigationNotificationService : NotificationListenerService() {
    private val activeKeys = HashMap<String, String>()
    private val reader by lazy { ManeuverIconReader(this) }
    private var cachedUnits: Map<String, Double> = emptyMap()
    private var unitsLocales: List<java.util.Locale> = emptyList()

    override fun onListenerConnected() {
        super.onListenerConnected()
        try { activeNotifications?.forEach(::onNotificationPosted) } catch (_: Exception) {}
    }

    override fun onNotificationPosted(notification: StatusBarNotification?) {
        val item = notification ?: return
        val source = guidanceSource(item.packageName) ?: return
        val value = item.notification ?: return
        // Nav notifications are ongoing. A saved-place suggestion from Maps is not guidance.
        if (value.flags and Notification.FLAG_ONGOING_EVENT == 0 && value.category != "navigation") {
            clearIfOwned(source, item.key, RouteSignal.SETTLE_MS)
            return
        }
        val extras = value.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?.takeIf { it.isNotBlank() } ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val iconName = try {
            val icon = value.smallIcon
            if (icon?.type == Icon.TYPE_RESOURCE)
                createPackageContext(item.packageName, 0).resources.getResourceEntryName(icon.resId)
            else ""
        } catch (_: Exception) { "" }
        // Maps draw the turn arrow as a picture; its drawable name is often missing or localized.
        val picture = if (source == "maps") {
            // Stored either as an Icon or as a plain Bitmap.
            val raw = extras.getParcelable<android.os.Parcelable>(Notification.EXTRA_LARGE_ICON)
            val large = (raw as? Icon)
                ?: (raw as? android.graphics.Bitmap)?.let { Icon.createWithBitmap(it) }
                ?: value.getLargeIcon()
            try { reader.match(item.packageName, large) } catch (_: Throwable) { null }
        } else null
        val frame = ClusterNavigationParser.parse(source, title, text, subText, iconName,
            picture.orEmpty(), distanceUnits()) ?: run {
            clearIfOwned(source, item.key, RouteSignal.NO_TURN_MS)
            return
        }
        activeKeys[source] = item.key
        RouteSignal.running(source)
        ClusterGuidanceClient.publish(frame)
    }

    override fun onNotificationRemoved(notification: StatusBarNotification?) {
        val item = notification ?: return
        val source = guidanceSource(item.packageName) ?: return
        clearIfOwned(source, item.key, RouteSignal.SETTLE_MS)
    }

    override fun onListenerDisconnected() {
        clearOwned()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        clearOwned()
        super.onDestroy()
    }

    /**
     * Distance units for every language the car or this app may run in: the app's own locale and
     * the system locale list. The first spelling of a word keeps its length.
     */
    private fun distanceUnits(): Map<String, Double> {
        val locales = unitsLocales()
        if (locales == unitsLocales) return cachedUnits
        val found = LinkedHashMap<String, Double>()
        for (locale in locales) for ((word, meters) in unitsFor(locale)) found.putIfAbsent(word, meters)
        cachedUnits = found
        unitsLocales = locales
        return cachedUnits
    }

    private fun unitsLocales(): List<java.util.Locale> {
        val locales = ArrayList<java.util.Locale>()
        locales.add(java.util.Locale.getDefault())
        try {
            val system = android.content.res.Resources.getSystem().configuration.locales
            for (i in 0 until system.size()) if (system[i] !in locales) locales.add(system[i])
        } catch (_: Throwable) {}
        return locales
    }

    /** The locale's distance words from the ICU short formats, keyed by the bare unit word. */
    private fun unitsFor(locale: java.util.Locale): Map<String, Double> = try {
        val format = android.icu.text.MeasureFormat.getInstance(
            android.icu.util.ULocale.forLocale(locale), android.icu.text.MeasureFormat.FormatWidth.SHORT)
        val found = LinkedHashMap<String, Double>()
        for ((unit, meters) in listOf(
            android.icu.util.MeasureUnit.METER to 1.0,
            android.icu.util.MeasureUnit.KILOMETER to 1000.0,
            android.icu.util.MeasureUnit.FOOT to 0.3048,
            android.icu.util.MeasureUnit.YARD to 0.9144,
            android.icu.util.MeasureUnit.MILE to 1609.344)) {
            for (value in doubleArrayOf(1.0, 2.0)) {
                val word = ClusterNavigationParser.unitWord(format.format(
                    android.icu.util.Measure(value, unit)))
                if (word.isNotEmpty()) found.putIfAbsent(word, meters)
            }
        }
        found
    } catch (_: Throwable) { emptyMap() }

    private fun clearOwned() {
        activeKeys.toList().forEach { (source, key) -> clearIfOwned(source, key, RouteSignal.NO_TURN_MS) }
    }

    private fun clearIfOwned(source: String, key: String, routeEndsAfterMs: Long) {
        if (activeKeys[source] != key) return
        activeKeys.remove(source)
        ClusterGuidanceClient.clear(source)
        RouteSignal.ended(source, routeEndsAfterMs)
    }

    companion object {
        // A maps app under Google's namespace or another publisher's app.<id> namespace.
        private val MAPS = Regex("^(com\\.google|app\\.[a-z0-9]+)\\.android\\.apps\\.maps(\\.automotive)?$")

        fun guidanceSource(pkg: String): String? = when {
            pkg == "com.waze" -> "waze"
            MAPS.matches(pkg) -> "maps"
            else -> null
        }
    }
}
