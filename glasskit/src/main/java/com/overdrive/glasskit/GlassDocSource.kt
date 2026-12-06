package com.overdrive.glasskit

import com.overdrive.app.overlay.glass.CustomDoc
import com.overdrive.app.overlay.glass.GlassWidgets
import org.json.JSONObject

/**
 * Where Widget Builder widgets ("custom:<id>") and the ready-made ones the app ships ("bundled:<stem>")
 * get their [CustomDoc]. Main thread only.
 *
 * The app's widgets overlay fills [GlassWidgets.registry] from core's widget store and the bundled
 * templates; a launcher fills its own [GlassDocRegistry], for example with [GlassDocRegistry.parseCustomRoute].
 */
interface GlassDocSource {
    /** The doc registered for [id], or null when there is none (the widget then shows empty glass). */
    fun doc(id: String): CustomDoc?

    /** Every id with a doc, for a tray or a picker. */
    fun ids(): Set<String>

    /** Hears which ids' docs were added, replaced or dropped. A source that never changes needn't support it. */
    fun addListener(listener: Listener) {}

    fun removeListener(listener: Listener) {}

    fun interface Listener {
        /** [ids] changed; a widget showing one of them should be made again. */
        fun onDocsChanged(ids: Set<String>)
    }

    companion object {
        /** No custom widgets at all. */
        val NONE: GlassDocSource = object : GlassDocSource {
            override fun doc(id: String): CustomDoc? = null
            override fun ids(): Set<String> = emptySet()
        }
    }
}

/**
 * A [GlassDocSource] that holds what it is given. [set] replaces the whole set, keeping the map it is
 * handed (no copy), and tells listeners which ids changed. Main thread only.
 */
class GlassDocRegistry : GlassDocSource {
    private var docs: Map<String, CustomDoc> = emptyMap()
    private val listeners = ArrayList<GlassDocSource.Listener>(2)

    override fun doc(id: String): CustomDoc? = docs[id]

    /** A live view of the registered ids. */
    override fun ids(): Set<String> = docs.keys

    fun isEmpty() = docs.isEmpty()

    fun set(next: Map<String, CustomDoc>) {
        val prev = docs
        docs = next
        if (listeners.isEmpty()) return
        val changed = HashSet<String>()
        for ((id, d) in next) if (prev[id] !== d) changed += id
        for (id in prev.keys) if (id !in next) changed += id
        if (changed.isEmpty()) return
        var i = listeners.size - 1
        while (i >= 0) { listeners[i].onDocsChanged(changed); i-- }
    }

    override fun addListener(listener: GlassDocSource.Listener) { if (listener !in listeners) listeners.add(listener) }

    override fun removeListener(listener: GlassDocSource.Listener) { listeners.remove(listener) }

    companion object {
        /**
         * The docs in a `GET /api/widgets/custom` reply (`{"widgets": [{"id", "doc": {…}, "shown", …}]}`), keyed
         * by their car-side id ("custom:<id>"), in the reply's order. An entry whose doc doesn't validate is
         * skipped, as the overlay skips it. [shownOnly] keeps the entries the user put on screen.
         */
        fun parseCustomRoute(json: String, shownOnly: Boolean = false): LinkedHashMap<String, CustomDoc> {
            val out = LinkedHashMap<String, CustomDoc>()
            val list = try { JSONObject(json).optJSONArray("widgets") } catch (_: Exception) { null } ?: return out
            for (i in 0 until list.length()) {
                val e = list.optJSONObject(i) ?: continue
                if (shownOnly && !e.optBoolean("shown", false)) continue
                val id = GlassWidgets.CUSTOM + e.optString("id")
                val doc = e.optJSONObject("doc") ?: continue
                parse(doc.toString(), id)?.let { out[id] = it }
            }
            return out
        }

        /** One doc from its JSON (an entry's `doc`, or a bundled template file); null when it doesn't validate. */
        fun parse(docJson: String, id: String): CustomDoc? =
            if (docJson.length > MAX_DOC_CHARS) null else try { CustomDoc.parse(docJson, id) } catch (_: Throwable) { null }

        // as the overlay reads them: a doc past this is refused before it is parsed
        private const val MAX_DOC_CHARS = 32 * 1024
    }
}
