package com.overdrive.app.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * Contract for the shipped detector asset. The model is loaded blindly by
 * name in production, so an accidental replacement, truncation or rollback
 * must fail a test, not silently change detections on the car.
 */
class YoloModelAssetContractTest {
    private fun repositoryPath(relative: String): Path {
        var current: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        while (current != null) {
            val candidate = current.resolve(relative)
            if (Files.exists(candidate)) return candidate
            val fromModule = current.resolve(relative.removePrefix("app/"))
            if (Files.exists(fromModule)) return fromModule
            current = current.parent
        }
        return Paths.get(relative)
    }

    private val asset = repositoryPath("app/src/main/assets/models/yolo26n.tflite")

    @Test
    fun shippedYolo26nExistsWithExpectedBytesAndSha256() {
        assertTrue("detector asset missing: $asset", Files.isRegularFile(asset))
        val bytes = Files.readAllBytes(asset)
        assertEquals(3_127_792, bytes.size)
        assertArrayEquals("TFL3".toByteArray(), bytes.copyOfRange(4, 8))
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        assertEquals(
            "ff097f9b2ebe729b0b3b5dd942ca1e467354e17eedf4a3f7a634a190bcfdfdaa",
            digest.joinToString("") { "%02x".format(it) })
    }
}
