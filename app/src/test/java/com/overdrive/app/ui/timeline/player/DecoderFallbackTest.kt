package com.overdrive.app.ui.timeline.player

import com.overdrive.app.ui.timeline.player.VideoPipeline.Companion.DecoderChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** #1780: when recording holds the hardware decoder, the timeline falls back to the next decoder, software last. */
class DecoderFallbackTest {

    @Test fun platformChoiceFirstThenHardwareThenSoftware() {
        val all = listOf(
            DecoderChoice("c2.android.hevc.decoder", true),
            DecoderChoice("OMX.qcom.video.decoder.hevc", false),
            DecoderChoice("OMX.qcom.video.decoder.hevc.secure", false),
        )
        assertEquals(
            listOf("OMX.qcom.video.decoder.hevc", "OMX.qcom.video.decoder.hevc.secure", "c2.android.hevc.decoder"),
            VideoPipeline.orderDecoders("OMX.qcom.video.decoder.hevc", all),
        )
        // No platform choice: hardware still goes before software, each name once.
        assertEquals(
            listOf("OMX.qcom.video.decoder.hevc", "OMX.qcom.video.decoder.hevc.secure", "c2.android.hevc.decoder"),
            VideoPipeline.orderDecoders(null, all + all),
        )
        assertTrue(VideoPipeline.orderDecoders(null, emptyList()).isEmpty())
    }

    @Test fun softwareNamesAreRecognisedBeforeApi29() {
        assertTrue(VideoPipeline.isSoftwareName("OMX.google.hevc.decoder"))
        assertTrue(VideoPipeline.isSoftwareName("c2.android.avc.decoder"))
        assertFalse(VideoPipeline.isSoftwareName("OMX.qcom.video.decoder.avc"))
    }

    @Test fun createCodecTriesEveryCandidate() {
        val rel = "app/src/main/java/com/overdrive/app/ui/timeline/player/VideoPipeline.kt"
        val src = listOf(File(rel), File("../$rel")).first { it.isFile }.readText()
        val body = src.substringAfter("private fun createCodec(").substringBefore("private fun flushTo(")
        assertTrue(body.contains("val names = decoderCandidates(format, cfg.mime)"))
        assertTrue(body.contains("for (candidate in names.ifEmpty { listOf<String?>(null) })"))
        assertTrue(body.contains("attempt.release()"))
        assertTrue(body.contains("if (c == null) throw failure"))
    }
}
