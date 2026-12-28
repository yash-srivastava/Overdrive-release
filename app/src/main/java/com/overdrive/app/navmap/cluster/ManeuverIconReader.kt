package com.overdrive.app.navmap.cluster

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import java.util.concurrent.ConcurrentHashMap

/**
 * Names the turn picture in a navigation notification by drawing it and comparing it with the
 * same app's own drawables. We copy no artwork: the templates are rendered from that app at run time.
 */
class ManeuverIconReader(private val context: Context) {
    private val templates = ConcurrentHashMap<String, Map<String, IntArray>>()
    private val templatesFor = ConcurrentHashMap<String, String>()
    private val loading: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var lastSignature: IntArray? = null
    private var lastName: String? = null
    private var lastMatched: Boolean = false

    /** The drawable name matching [large], or null when nothing is close enough or the drawables aren't read yet. */
    fun match(pkg: String, large: Icon?): String? {
        if (large == null) return null
        return try {
            val icon = signature(large) ?: return null
            val previous = lastSignature
            if (lastMatched && previous != null && previous.contentEquals(icon)) return lastName
            val name = ClusterManeuverIcons.best(icon, templates(pkg) ?: return null)
            lastSignature = icon
            lastName = name
            lastMatched = true
            name
        } catch (_: Throwable) {
            null
        }
    }

    private fun signature(icon: Icon): IntArray? {
        val drawable = icon.loadDrawable(context) ?: return null
        // Bounded: a huge source would only slow the comparison down.
        val size = minOf(256, maxOf(drawable.intrinsicWidth, drawable.intrinsicHeight, 72))
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        bitmap.recycle()
        return ClusterManeuverIcons.signature(pixels, size, size)
    }

    /** Null while they are read the first time, in the background: finding and drawing them all is too slow for here. */
    private fun templates(pkg: String): Map<String, IntArray>? {
        val key = "$pkg/${versionCode(pkg)}"
        if (templatesFor[pkg] == key) return templates[pkg]
        if (loading.add(key)) Thread({
            try {
                templates[pkg] = loadTemplates(pkg)
                templatesFor[pkg] = key
            } finally {
                loading.remove(key)
            }
        }, "MapsTurnPictures").start()
        return null
    }

    private fun versionCode(pkg: String): String = try {
        context.packageManager.getPackageInfo(pkg, 0).versionCode.toString()
    } catch (_: PackageManager.NameNotFoundException) {
        ""
    }

    /** Drawn tinted white on a 72x72 square, the size the notification's own arrow uses. */
    private fun loadTemplates(pkg: String): Map<String, IntArray> {
        val found = HashMap<String, IntArray>()
        val resources = try {
            context.createPackageContext(pkg, 0).resources
        } catch (_: Throwable) {
            return found
        }
        for (name in ClusterManeuverIcons.NAMES) {
            try {
                var id = resources.getIdentifier(name, "drawable", pkg)
                if (id == 0) id = resources.getIdentifier(name, "drawable", FALLBACK_PACKAGE)
                if (id == 0) continue
                val bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                resources.getDrawable(id, null)?.apply {
                    setBounds(0, 0, 72, 72)
                    setTint(Color.WHITE)
                    draw(canvas)
                }
                val pixels = IntArray(72 * 72)
                bitmap.getPixels(pixels, 0, 72, 0, 0, 72, 72)
                bitmap.recycle()
                ClusterManeuverIcons.signature(pixels, 72, 72)?.let { found[name] = it }
            } catch (_: Throwable) {
                // A broken drawable just leaves that picture out.
            }
        }
        return found
    }

    private companion object {
        const val FALLBACK_PACKAGE = "com.google.android.apps.maps"
    }
}
