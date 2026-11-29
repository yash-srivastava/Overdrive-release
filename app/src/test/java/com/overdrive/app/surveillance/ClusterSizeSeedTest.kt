package com.overdrive.app.surveillance

import com.overdrive.app.surveillance.ClusterSizeSeed.CluSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ClusterSizeSeedTest {
    @Test
    fun theClustersOwnSizeComesFirst() {
        assertEquals(ClusterSizeSeed.Seed(29, "ro.clu.size=88"), ClusterSizeSeed.resolve("88", "BYD Seal"))
        for (v in listOf("102", "103", "1025")) assertEquals(v, 31, ClusterSizeSeed.resolve(v, "Atto 3").profile)
        assertEquals(30, ClusterSizeSeed.resolve("123", "Seal").profile)
        assertEquals(29, ClusterSizeSeed.resolve(" 88\n", "Han").profile)
    }

    @Test
    fun withoutAUsableSizeTheModelMappingDecidesAsBefore() {
        for (v in listOf(null, "", "abc", "99", "1023", "-1")) {
            assertEquals("$v", 29, ClusterSizeSeed.resolve(v, "Atto 3").profile)
            assertEquals("$v", 30, ClusterSizeSeed.resolve(v, "Seal U DM-i").profile)
            assertEquals("$v", 31, ClusterSizeSeed.resolve(v, "Seal").profile)
            assertEquals("$v", 31, ClusterSizeSeed.resolve(v, null).profile)
        }
        assertEquals("model", ClusterSizeSeed.resolve("", "Seal").source)
        assertEquals("model (ro.clu.size unrecognised)", ClusterSizeSeed.resolve("7", "Seal").source)
    }

    @Test
    fun aCarReportingNoClusterKeepsTheModelMapping() {
        assertEquals(CluSize.NoCluster, ClusterSizeSeed.parseCluSize("0"))
        val seed = ClusterSizeSeed.resolve("0", "Yuan Plus")
        assertEquals(29, seed.profile)
        assertTrue(seed.source, seed.source.contains("no cluster"))
        assertNull(ClusterSizeSeed.parseCluSize("00"))
    }

    @Test
    fun theModelMappingIsUnchanged() {
        val cases = mapOf("BYD ATTO 3" to 29, "Yuan Plus" to 29, "Han EV" to 30, "Tang" to 30, "Song Plus" to 30,
            "Seal-U" to 30, "seal u" to 30, "Qin DM-i" to 30, "dmi" to 30, "Seal" to 31, "Dolphin" to 31, "" to 31)
        for ((model, size) in cases) assertEquals(model, size, ClusterSizeSeed.fromModel(model))
    }

    @Test
    fun theSavedSettingStillWinsOverTheSeed() {
        // The seed is only the optInt default; a saved blindspot or surveillance value is read first.
        val src = listOf(File("src/main/java"), File("app/src/main/java"))
            .map { File(it, "com/overdrive/app/surveillance/ClusterProjectionController.java") }.first { it.isFile }.readText()
        val load = src.substring(src.indexOf("private void loadTuning()"), src.indexOf("private static int readLegacyRestoreProfileOpcode()"))
        assertTrue(load.contains("int seedDefault = fingerprintSizeProfile();"))
        assertTrue(load.contains("s.optInt(\"clusterSizeProfile\", seedDefault)"))
        assertTrue(load.contains("bs.optInt(\"clusterSizeProfile\", sizeFromSurv)"))
        val seed = src.substring(src.indexOf("private static int fingerprintSizeProfile()")).substringBefore("\n    }\n")
        assertTrue(seed.contains("ClusterSizeSeed.INSTANCE.resolve("))
        assertTrue(seed.contains("systemProperty(\"ro.clu.size\")") && seed.contains("systemProperty(\"ro.product.model\")"))
    }
}
