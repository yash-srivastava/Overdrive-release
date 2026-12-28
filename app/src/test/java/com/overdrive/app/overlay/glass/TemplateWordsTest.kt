package com.overdrive.app.overlay.glass

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ready-made widgets draw the Widget Builder's template words in the app language; any doubt keeps the English doc. */
class TemplateWordsTest {
    private val templates = "app/src/main/assets/web/shared/widget-builder/templates"

    private fun doc(vararg texts: String): String {
        val layers = JSONArray()
        texts.forEachIndexed { i, t -> layers.put(JSONObject().put("type", "text").put("name", "Range").put("x", 10).put("y", 20 + 30 * i).put("size", 14).put("text", t).put("unit", "kW")) }
        return JSONObject().put("format", 1).put("name", "Range").put("size", "small").put("layers", layers).toString()
    }

    private fun texts(json: String): List<String> {
        val layers = JSONObject(json).getJSONArray("layers")
        return (0 until layers.length()).map { layers.getJSONObject(it) }.filter { it.optString("type") == "text" }.map { it.getString("text") }
    }

    @Test
    fun englishKeepsEveryShippedTemplateByteForByte() {
        for (stem in stems()) {
            val en = readRepositoryFile("$templates/$stem.json")
            assertSame(en, TemplateWords.localize(en, "en") { throw AssertionError("English reads no catalog") })
            assertSame(en, TemplateWords.localize(en, null) { throw AssertionError("no language reads no catalog") })
            assertSame(en, TemplateWords.localize(en, "../fr") { throw AssertionError("a bad tag reads no catalog") })
            assertSame(en, TemplateWords.localize(en, emptyMap()))
        }
    }

    @Test
    fun shippedTemplatesTakeTheBuildersFrenchWords() {
        val catalog = readRepositoryFile("app/src/main/assets/web/i18n/fr.json")
        val words = TemplateWords.table(catalog)!!
        assertTrue(words.isNotEmpty())
        for (stem in stems()) {
            val en = readRepositoryFile("$templates/$stem.json")
            val fr = TemplateWords.localize(en, "fr") { catalog }
            // every result still validates, so the overlay and a launcher draw it
            CustomDoc.canonical(fr)
        }
        val ring = TemplateWords.localize(readRepositoryFile("$templates/charge-ring.json"), "fr") { catalog }
        val status = texts(ring)[4]
        assertTrue(status, status.contains("'" + words.getValue("charge_soon") + "'"))
        assertTrue(status, status.contains("' " + words.getValue("min_left") + "'"))
        // words the table has no key for stay as written; "Battery" takes the catalog word
        assertTrue(texts(ring)[1].contains("'DC'") && texts(ring)[1].contains("'" + words.getValue("battery") + "'"))
        val trip = TemplateWords.localize(readRepositoryFile("$templates/efficiency.json"), "fr") { catalog }
        assertEquals(words.getValue("this_trip"), texts(trip)[0])
    }

    @Test
    fun onlyTheDrawnWordsChange() {
        val out = TemplateWords.localize(doc("=is_charging ? 'Charging' : 'Range'", "Range", "{soc} Range"), mapOf("charging" to "En recharge", "range" to "Autonomie"))
        assertEquals(listOf("=is_charging ? 'En recharge' : 'Autonomie'", "Autonomie", "{soc} Range"), texts(out))
        val o = JSONObject(out)
        assertEquals("Range", o.getString("name"))
        val layer = o.getJSONArray("layers").getJSONObject(0)
        assertEquals("Range", layer.getString("name"))
        assertEquals("kW", layer.getString("unit"))
        // edge spaces, % and · stay around the word
        val edges = TemplateWords.localize(doc("=fmt(soc) + '% · Very low' + ' min left'"), mapOf("very_low" to "Très faible", "min_left" to "min rest."))
        assertEquals("=fmt(soc) + '% · Très faible' + ' min rest.'", texts(edges)[0])
    }

    @Test
    fun aWordThatWouldBreakTheDocKeepsTheEnglish() {
        val en = doc("=is_charging ? 'Charging' : 'Range'", "Range")
        // an apostrophe moves the word into double quotes; both kinds of quote keep the English word
        assertEquals("=is_charging ? \"Charg'e\" : 'Range'", texts(TemplateWords.localize(en, mapOf("charging" to "Charg'e")))[0])
        assertSame(en, TemplateWords.localize(en, mapOf("charging" to "a'b\"c")))
        // a brace would make a plain text a live hole
        val plain = doc("Range")
        assertSame(plain, TemplateWords.localize(plain, mapOf("range" to "{soc}")))
        // past the text limit the expression doesn't parse and the plain text doesn't validate: the English doc stays
        assertSame(en, TemplateWords.localize(en, mapOf("range" to "x".repeat(CustomDoc.MAX_TEXT + 1))))
        assertSame("{", TemplateWords.localize("{", mapOf("range" to "Autonomie")))
    }

    @Test
    fun aCatalogNotReadIsTriedAgain() {
        val en = doc("Range")
        assertSame(en, TemplateWords.localize(en, "zz") { null })
        assertSame(en, TemplateWords.localize(en, "zz") { throw IllegalStateException("unreadable") })
        assertSame(en, TemplateWords.localize(en, "zz") { "{\"widgetBuilder\":" })
        val catalog = JSONObject().put("widgetBuilder", JSONObject().put("tpl_word", JSONObject().put("range", "Reichweite").put("odd", 3))).toString()
        assertNotSame(en, TemplateWords.localize(en, "zz") { catalog })
        assertEquals(listOf("Reichweite"), texts(TemplateWords.localize(en, "zz") { throw AssertionError("read once") }))
        assertFalse(TemplateWords.table(catalog)!!.containsKey("odd"))
        assertNull(TemplateWords.table("not json"))
        assertTrue(TemplateWords.table("{}")!!.isEmpty())
    }

    private fun stems(): List<String> {
        val index = JSONArray(readRepositoryFile("$templates/index.json"))
        assertTrue(index.length() > 0)
        return (0 until index.length()).map { index.getJSONObject(it).getString("file").removeSuffix(".json") }
    }

    private fun readRepositoryFile(relative: String): String {
        var current: Path? = Paths.get("").toAbsolutePath()
        while (current != null) {
            val direct = current.resolve(relative)
            if (Files.exists(direct)) return String(Files.readAllBytes(direct), StandardCharsets.UTF_8)
            current = current.parent
        }
        throw AssertionError("Could not locate repository file: $relative")
    }
}
