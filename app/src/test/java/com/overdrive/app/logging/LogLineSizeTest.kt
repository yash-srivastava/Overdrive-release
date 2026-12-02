package com.overdrive.app.logging

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintWriter

class LogLineSizeTest {

    @Test
    fun matchesUtf8WriterIncludingLineSeparator() {
        val lines = listOf("", "ASCII log", "caf\u00e9", "\u6c49\u5b57", "\uD83D\uDE97", "first\nsecond")
        for (line in lines) {
            val output = ByteArrayOutputStream()
            PrintWriter(output.writer(Charsets.UTF_8), true).use { it.println(line) }
            assertEquals(output.size().toLong(), utf8LogLineSize(line))
        }
    }

    @Test
    fun accumulatedSizesMatchAppendedBytes() {
        val output = ByteArrayOutputStream()
        val lines = listOf("existing log", "caf\u00e9", "\u6c49\u5b57", "\uD83D\uDE97")
        PrintWriter(output.writer(Charsets.UTF_8), true).use { writer ->
            writer.println(lines.first())
            var countedSize = output.size().toLong()
            for (line in lines.drop(1)) {
                writer.println(line)
                countedSize += utf8LogLineSize(line)
                assertEquals(output.size().toLong(), countedSize)
            }
        }
    }
}
