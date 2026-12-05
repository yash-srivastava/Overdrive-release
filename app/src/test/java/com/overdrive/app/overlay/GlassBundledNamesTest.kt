package com.overdrive.app.overlay

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every ready-made widget the app ships has a tray name in the app's language, not only its doc's English one. */
class GlassBundledNamesTest {
    @Test
    fun everyShippedTemplateHasATrayNameString() {
        val index = JSONArray(readRepositoryFile("app/src/main/assets/web/shared/widget-builder/templates/index.json"))
        val widgets = readRepositoryFile("glasskit/src/main/java/com/overdrive/app/overlay/glass/GlassWidgets.kt")
        val strings = readRepositoryFile("glasskit/src/main/res/values/strings_glass_widgets.xml")
        assertTrue(index.length() > 0)
        for (i in 0 until index.length()) {
            val stem = index.getJSONObject(i).getString("file").removeSuffix(".json")
            val mapping = Regex("\"" + Regex.escape(stem) + "\" -> R\\.string\\.(glass_tpl_\\w+)").find(widgets)
            assertTrue("No tray name for the ready-made widget $stem in GlassWidgets.bundledName", mapping != null)
            val name = mapping!!.groupValues[1]
            assertTrue("Missing English string $name", strings.contains("<string name=\"$name\">"))
        }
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
