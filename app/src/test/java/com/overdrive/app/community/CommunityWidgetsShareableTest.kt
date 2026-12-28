package com.overdrive.app.community

import com.overdrive.app.logging.DaemonLogger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.BeforeClass
import org.junit.Test

/** Other features that share a widget (home designs) get it exactly as Community Widgets would publish it. */
class CommunityWidgetsShareableTest {

    companion object {
        @BeforeClass
        @JvmStatic
        fun muteAndroidLog() {
            DaemonLogger.configure(DaemonLogger.Config().apply {
                enableConsoleLog = false
                enableFileLog = false
                enableStdoutLog = true
            })
        }
    }

    private fun ring(): JSONObject = JSONObject().put("type", "ring").put("cx", 136).put("cy", 92).put("r", 60)
        .put("value", "=soc").put("tap", JSONObject().put("open", "app:com.example"))

    private fun widget(vararg layers: JSONObject): JSONObject =
        JSONObject().put("format", 1).put("name", "Pack").put("size", "small").put("layers", JSONArray(layers.toList()))

    @Test
    fun aWidgetIsSharedAsItsCanonicalDocWithoutTap() {
        val doc = widget(ring()).put("tap", "x").put("extra", true)
        val shared = CommunityWidgetsApiHandler.shareableDoc(doc)
        assertNotNull(shared)
        val o = JSONObject(shared!!)
        assertEquals(setOf("format", "name", "size", "layers"), o.keys().asSequence().toSet())
        val layer = o.getJSONArray("layers").getJSONObject(0)
        assertFalse(layer.has("tap"))
        assertEquals("=soc", layer.getString("value"))
        assertEquals(136.0, layer.getDouble("cx"), 0.0)
    }

    @Test
    fun aWidgetWithALinkIsRefused() {
        assertNull(CommunityWidgetsApiHandler.shareableDoc(widget(ring()).put("name", "see www.example.com")))
        assertNull(CommunityWidgetsApiHandler.shareableDoc(
            widget(JSONObject().put("type", "text").put("x", 10).put("y", 10).put("text", "https://example.com"))))
    }

    @Test
    fun anInvalidOrOversizeWidgetIsRefused() {
        assertNull(CommunityWidgetsApiHandler.shareableDoc(widget(ring()).put("size", "huge")))
        assertNull(CommunityWidgetsApiHandler.shareableDoc(widget()))
        assertNull(CommunityWidgetsApiHandler.shareableDoc(widget(ring()).put("padding", "x".repeat(17 * 1024))))
    }
}
