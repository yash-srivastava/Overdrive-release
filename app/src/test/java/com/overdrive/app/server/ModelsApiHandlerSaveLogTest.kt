package com.overdrive.app.server

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** A saved vehicle pick is logged with what it changed: a pick that never reached the daemon leaves no such line. */
class ModelsApiHandlerSaveLogTest {
    private val before = JSONObject().put("modelId", "sealion7").put("modelSource", "unset").put("color", "#E8E8EC")
        .put("interior", "")

    @Test
    fun aColourPickSaysTheOldAndTheNewColour() {
        assertEquals("color #E8E8EC -> #1E3A5F",
            ModelsApiHandler.vehicleChange(before, JSONObject().put("color", "#1E3A5F")))
    }

    @Test
    fun unchangedValuesSaySo() {
        assertEquals("modelId sealion7 (unchanged), modelSource unset -> user, color #E8E8EC (unchanged)",
            ModelsApiHandler.vehicleChange(before, JSONObject().put("modelId", "sealion7").put("modelSource", "user")
                .put("color", "#E8E8EC")))
    }

    @Test
    fun theModelsOwnInteriorAndAKeyTheConfigNeverHad() {
        assertEquals("interior default -> #93633F, driveSide unset -> lhd",
            ModelsApiHandler.vehicleChange(before, JSONObject().put("interior", "#93633F").put("driveSide", "lhd")))
    }
}
