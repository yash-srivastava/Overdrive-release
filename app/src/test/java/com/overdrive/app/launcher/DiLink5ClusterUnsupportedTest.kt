package com.overdrive.app.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File

/** #1750: the Seal D50F's background-only cluster gets a clear "not supported" reason. */
class DiLink5ClusterUnsupportedTest {
    @Test
    fun d50fTrinketBackgroundOnlyIsUnsupported() {
        assertEquals("cluster_cast_unsupported_d50f",
            diLink5UnresolvedTargetFailureKey(DiLink5ProjectionTopology.TRINKET_DEBUG_ONLY, "D50F_LC for BYD AUTO"))
        assertEquals("cluster_cast_unsupported_d50f",
            diLink5UnresolvedTargetFailureKey(DiLink5ProjectionTopology.TRINKET_DEBUG_ONLY, "d50f_lc"))
    }

    @Test
    fun otherCarsAndTopologiesKeepTheGenericFailure() {
        assertNull(diLink5UnresolvedTargetFailureKey(DiLink5ProjectionTopology.TRINKET_DEBUG_ONLY, "DiLink5.0"))
        assertNull(diLink5UnresolvedTargetFailureKey(DiLink5ProjectionTopology.TRINKET_DEBUG_ONLY, null))
        for (t in DiLink5ProjectionTopology.values()) {
            if (t == DiLink5ProjectionTopology.TRINKET_DEBUG_ONLY) continue
            assertNull(t.name, diLink5UnresolvedTargetFailureKey(t, "D50F_LC"))
        }
    }

    @Test
    fun theReasonIsInTheEnglishCatalog() {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        var text: String? = null
        repeat(6) {
            val f = File(dir, "app/src/main/assets/server-i18n/en.json")
            if (text == null && f.isFile) text = f.readText()
            dir = dir?.parentFile
        }
        val projection = JSONObject(requireNotNull(text)).getJSONObject("projection")
        assertTrue(projection.getString("cluster_cast_unsupported_d50f").contains("Seal D50F"))
    }
}
