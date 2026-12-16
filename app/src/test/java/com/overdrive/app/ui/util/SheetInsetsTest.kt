package com.overdrive.app.ui.util

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Test

class SheetInsetsTest {

    @Test
    @Suppress("DEPRECATION")
    fun androidTenLaysTheSheetOutOverTheOverscan() {
        assertEquals(WindowManager.LayoutParams.FLAG_LAYOUT_IN_OVERSCAN, SheetInsets.overscanLayoutFlags(29))
        assertEquals(WindowManager.LayoutParams.FLAG_LAYOUT_IN_OVERSCAN, SheetInsets.overscanLayoutFlags(28))
    }

    @Test
    fun androidElevenAndLaterAddNoFlag() {
        for (sdk in intArrayOf(30, 33, 35)) assertEquals(0, SheetInsets.overscanLayoutFlags(sdk))
    }
}
