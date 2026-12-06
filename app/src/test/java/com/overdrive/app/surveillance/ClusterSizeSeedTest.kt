package com.overdrive.app.surveillance

import com.overdrive.app.surveillance.ClusterSizeSeed.CluSize
import com.overdrive.app.surveillance.ClusterSizeSeed.Resolved
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterSizeSeedTest {
    @Test
    fun aModelTheMappingRecognisesKeepsItsSizeWhateverTheClusterReports() {
        for (v in listOf("88", "1025", "123", "0", "", null)) {
            assertEquals("$v", 29, ClusterSizeSeed.resolve(v, "BYD ATTO 3").profile)
            assertEquals("$v", 30, ClusterSizeSeed.resolve(v, "Seal U DM-i").profile)
        }
        // A different report is logged as a disagreement; a matching one is not.
        val atto = ClusterSizeSeed.resolve("1025", "BYD ATTO 3")
        assertEquals(ClusterSizeSeed.Seed(29, "model", "ro.clu.size=1025 suggests 31"), atto)
        assertNull(ClusterSizeSeed.resolve("88", "Yuan Plus").disagreement)
        assertNull(ClusterSizeSeed.resolve("123", "Han EV").disagreement)
    }

    @Test
    fun theClustersOwnSizeFillsInOnlyWhereTheMappingHasNoMatch() {
        assertEquals(29, ClusterSizeSeed.resolve("88", "BYD Seal").profile)
        for (v in listOf("102", "103", "1025", " 1025\n")) assertEquals(v, 31, ClusterSizeSeed.resolve(v, "Dolphin").profile)
        assertEquals(30, ClusterSizeSeed.resolve("123", "Seal").profile)
        assertEquals("ro.clu.size=88 (model unmatched)", ClusterSizeSeed.resolve("88", "Seal").source)
        assertEquals("model default 31", ClusterSizeSeed.resolve("88", "Seal").disagreement)
        assertNull(ClusterSizeSeed.resolve("1025", "Seal").disagreement)
    }

    @Test
    fun withoutAUsableSizeTheMappingDefaultStays() {
        for (v in listOf(null, "", "abc", "99", "1023", "-1", "00")) {
            assertEquals("$v", 31, ClusterSizeSeed.resolve(v, "Seal").profile)
            assertEquals("$v", 31, ClusterSizeSeed.resolve(v, null).profile)
        }
        assertEquals(CluSize.NoCluster, ClusterSizeSeed.parseCluSize("0"))
        assertTrue(ClusterSizeSeed.resolve("0", "Seal").source.contains("no cluster"))
        assertEquals("model default", ClusterSizeSeed.resolve("", "Seal").source)
        assertEquals("model default (ro.clu.size unrecognised)", ClusterSizeSeed.resolve("7", "Seal").source)
    }

    @Test
    fun theModelMappingIsUnchanged() {
        val cases = mapOf("BYD ATTO 3" to 29, "Yuan Plus" to 29, "Han EV" to 30, "Tang" to 30, "Song Plus" to 30,
            "Seal-U" to 30, "seal u" to 30, "Qin DM-i" to 30, "dmi" to 30, "Seal" to 31, "Dolphin" to 31, "" to 31)
        for ((model, size) in cases) assertEquals(model, size, ClusterSizeSeed.fromModel(model))
    }

    private fun cfg(v: Any?) = JSONObject().apply { if (v != null) put("clusterSizeProfile", v) }

    @Test
    fun aSavedSizeThatParsesWinsBlindspotFirst() {
        assertEquals(Resolved(31, saved = false), ClusterSizeSeed.resolveSaved(null, null, 31))
        assertEquals(Resolved(29, saved = false), ClusterSizeSeed.resolveSaved(cfg(null), cfg(null), 29))
        assertEquals(Resolved(29, saved = true), ClusterSizeSeed.resolveSaved(cfg(29), null, 31))
        assertEquals(Resolved(30, saved = true), ClusterSizeSeed.resolveSaved(cfg(29), cfg(30), 31))
        // optInt reads a numeric string; 0 skips the size step and is a real choice.
        assertEquals(Resolved(30, saved = true), ClusterSizeSeed.resolveSaved(null, cfg("30"), 31))
        assertEquals(Resolved(0, saved = true), ClusterSizeSeed.resolveSaved(cfg(0), null, 31))
    }

    @Test
    fun aSavedValueThatDoesNotParseOrIsOutOfRangeIsNotTheOwnersChoice() {
        // Not a number: the next source decides, and only a parsed value counts as saved.
        assertEquals(Resolved(29, saved = true), ClusterSizeSeed.resolveSaved(cfg(29), cfg("abc"), 31))
        assertEquals(Resolved(31, saved = false), ClusterSizeSeed.resolveSaved(cfg(true), cfg("abc"), 31))
        // Out of range: the seed, with the rejected value for the log (as before, blindspot's value is the one read).
        assertEquals(Resolved(31, saved = false, rejected = 99), ClusterSizeSeed.resolveSaved(cfg(29), cfg(99), 31))
        assertEquals(Resolved(29, saved = false, rejected = 1), ClusterSizeSeed.resolveSaved(cfg(1), null, 29))
    }
}
