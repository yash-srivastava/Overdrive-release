package com.overdrive.app.overlay.glass

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The words a ready-made widget draws, in the app's language, from the Widget Builder's own table (web i18n
 * `widgetBuilder.tpl_word`, keyed by the English in snake_case: 'Charge soon' → charge_soon), so the builder,
 * the glass widgets and the launcher say the same. For the templates the app ships only, never a user's widget.
 * Anything that doesn't check out keeps the English doc.
 */
object TemplateWords {
    private val tables = ConcurrentHashMap<String, Map<String, String>>()
    private val LANG = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,4})?")
    // edge spaces, % and · stay around the word, as the builder's tplWord keeps them
    private val EDGES = Regex("^([\\s%·]*)(.*?)([\\s·]*)$")
    private val QUOTED = Regex("'([^']*)'")
    private val NOT_KEY = Regex("[^a-z0-9]+")

    /** [doc] (a bundled template's JSON) in [lang]; [read] gives that language's web i18n catalog, read once. */
    @JvmStatic
    fun localize(doc: String, lang: String?, read: (String) -> String?): String {
        if (lang == null || lang == "en" || !LANG.matches(lang)) return doc
        val words = tables[lang] ?: run {
            val catalog = try { read(lang) } catch (_: Throwable) { null } ?: return doc
            // a catalog that doesn't parse (half-written while re-extracted) is tried again next time
            (table(catalog) ?: return doc).also { tables[lang] = it }
        }
        return localize(doc, words)
    }

    /** The word table in a web i18n catalog's JSON; empty when it has none, null when it is not JSON. */
    @JvmStatic
    fun table(catalog: String): Map<String, String>? {
        val root = try { JSONObject(catalog) } catch (_: Throwable) { return null }
        val o = root.optJSONObject("widgetBuilder")?.optJSONObject("tpl_word") ?: return emptyMap()
        val out = HashMap<String, String>()
        for (k in o.keys()) (o.opt(k) as? String)?.takeIf { it.isNotEmpty() }?.let { out[k] = it }
        return out
    }

    /** [doc] with its text layers' words from [words]; [doc] itself when none changes or the result doesn't validate. */
    @JvmStatic
    fun localize(doc: String, words: Map<String, String>): String {
        if (words.isEmpty()) return doc
        return try {
            val o = JSONObject(doc)
            val layers = o.optJSONArray("layers") ?: return doc
            var changed = false
            for (i in 0 until layers.length()) {
                val l = layers.optJSONObject(i) ?: continue
                if (l.opt("type") != "text") continue
                val text = l.opt("text") as? String ?: continue
                val out = text(text, words)
                if (out != text) { l.put("text", out); changed = true }
            }
            if (!changed) return doc
            val s = o.toString()
            CustomDoc.canonical(s)
            s
        } catch (_: Throwable) {
            doc
        }
    }

    private fun word(s: String, words: Map<String, String>): String {
        val m = EDGES.matchEntire(s) ?: return s
        val key = NOT_KEY.replace(m.groupValues[2].lowercase(), "_").trim('_')
        if (key.isEmpty()) return s
        val w = words[key] ?: return s
        return m.groupValues[1] + w + m.groupValues[3]
    }

    // a plain text whole, or each quoted word of a "=…" one; a brace would turn the words into a live hole
    private fun text(text: String, words: Map<String, String>): String {
        if (!text.startsWith("=")) {
            if (text.contains('{')) return text
            val w = word(text, words)
            return if (w.contains('{')) text else w
        }
        val out = QUOTED.replace(text) { q ->
            val s = q.groupValues[1]
            val w = word(s, words)
            when {
                w == s -> q.value
                !w.contains('\'') -> "'$w'"
                !w.contains('"') -> "\"$w\""
                else -> q.value
            }
        }
        return try { CustomExpr.parse(out.substring(1)); out } catch (_: Throwable) { text }
    }
}
