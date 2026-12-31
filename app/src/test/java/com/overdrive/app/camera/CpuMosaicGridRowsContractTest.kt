package com.overdrive.app.camera

import com.overdrive.app.util.OptSwitch
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class CpuMosaicGridRowsContractTest {

    @Test
    fun nativeCodeReadsTheListedGridRowsSwitch() {
        // Native code reads the property by its literal name, so a rename on either side would not fail the build.
        val name = "\"" + OptSwitch.PREFIX + OptSwitch.GRID_ROWS + "\""
        assertTrue(name, readSource().contains(name))
    }

    private fun readSource(): String {
        val current = Paths.get("").toAbsolutePath()
        val candidates = listOf(
            current.resolve("src/main/cpp/camera/CpuMosaicCompositor.cpp"),
            current.resolve("app/src/main/cpp/camera/CpuMosaicCompositor.cpp"),
        )
        val path: Path = candidates.firstOrNull(Files::exists)
            ?: error("Could not locate CpuMosaicCompositor.cpp")
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }
}
