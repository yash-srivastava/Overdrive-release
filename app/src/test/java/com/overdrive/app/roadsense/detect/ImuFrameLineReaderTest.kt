package com.overdrive.app.roadsense.detect

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * decodeLine reads an encoded line to the samples decode(JSONObject(line)) gives, and refuses (null, so the
 * IPC server parses the line as JSON) whatever is not in encode()'s shape.
 *
 * The JVM's org.json reads "-0" as -0.0 where the platform's reads it as the integer 0; decodeLine follows
 * the platform (an integer token is a long), so zeros are compared by value and checked for +0 separately.
 */
class ImuFrameLineReaderTest {

    private fun reference(line: String): ImuFrameCodec.Decoded? =
        try { ImuFrameCodec.decode(JSONObject(line)) } catch (_: Exception) { null }

    private fun assertSameFloat(where: String, expected: Float, actual: Float) {
        if (expected == 0f) {
            assertTrue(where, actual == 0f)
        } else {
            assertEquals(where, expected.toRawBits(), actual.toRawBits())
        }
    }

    private fun assertSame(line: String, expected: ImuFrameCodec.Decoded, actual: ImuFrameCodec.Decoded) {
        assertEquals(line, expected.accel.size, actual.accel.size)
        assertEquals(line, expected.gyro.size, actual.gyro.size)
        assertEquals(line, expected.periodMs?.toRawBits(), actual.periodMs?.toRawBits())
        for ((e, a) in expected.accel.zip(actual.accel)) {
            assertEquals(line, e.tMs, a.tMs)
            assertSameFloat(line, e.ax, a.ax); assertSameFloat(line, e.ay, a.ay); assertSameFloat(line, e.az, a.az)
        }
        for ((e, a) in expected.gyro.zip(actual.gyro)) {
            assertEquals(line, e.tMs, a.tMs)
            assertSameFloat(line, e.gx, a.gx); assertSameFloat(line, e.gy, a.gy); assertSameFloat(line, e.gz, a.gz)
        }
    }

    /** decodeLine either refuses the line or reads it as org.json does. */
    private fun checkLine(line: String): ImuFrameCodec.Decoded? {
        val fast = ImuFrameCodec.decodeLine(line) ?: return null
        val expected = reference(line)
        assertNotNull("accepted a line org.json refuses: $line", expected)
        assertSame(line, expected!!, fast)
        return fast
    }

    private val random = Random(1206)

    private fun component(): Float = when (random.nextInt(8)) {
        0 -> 0f
        1 -> -0f
        2 -> (random.nextDouble() * 0.01 - 0.005).toFloat()
        3 -> (9.8 + random.nextDouble() - 0.5).toFloat()
        4 -> Float.fromBits(0x15ae43fd) // written as the widened double's text
        5 -> {
            var v: Float
            do { v = Float.fromBits(random.nextInt()) } while (!v.isFinite())
            v
        }
        else -> (random.nextDouble() * 40 - 20).toFloat()
    }

    private fun batch(accel: Int, gyro: Int, period: Float?): String {
        val t0 = 1_796_483_794_979L + random.nextInt(1_000_000)
        val a = List(accel) { ImuAccelSample(t0 + it * 10, component(), component(), component()) }
        val g = List(gyro) { ImuGyroSample(t0 + it * 10 + 3, component(), component(), component()) }
        return ImuFrameCodec.encode(a, g, period).trimEnd('\n')
    }

    @Test fun encodedBatchesReadBackAsOrgJsonReadsThem() {
        val periods = listOf(null, 10f, 2.04f, 1.9f, 500.1f, 10.05f, Float.NaN)
        repeat(3000) { k ->
            val line = batch(random.nextInt(0, 20), random.nextInt(0, 20), periods[k % periods.size])
            assertNotNull(line, checkLine(line))
        }
        assertNotNull(checkLine(batch(ImuFrameCodec.MAX_SAMPLES_PER_FRAME, ImuFrameCodec.MAX_SAMPLES_PER_FRAME, 10f)))
        val zeros = ImuFrameCodec.encode(listOf(ImuAccelSample(0L, -0f, 0f, -0f)), listOf(ImuGyroSample(-5L, 0f, -0f, 1f)))
        assertNotNull(checkLine(zeros.trimEnd('\n')))
    }

    @Test fun linesOutsideTheEncoderShapeAreLeftToTheJsonParser() {
        val good = "{\"command\":\"IMU_BATCH\",\"a\":[[1000,0.5,-1.25,9.8]],\"g\":[[1003,0.01,0,-0]]}"
        assertNotNull(checkLine(good))
        assertNotNull(checkLine("{\"command\":\"IMU_BATCH\",\"a\":[],\"g\":[],\"p\":10.0}"))
        val refused = listOf(
            good.replace("\"a\":", "\"a\": "),
            "$good ",
            "${good}x",
            good.replace("}", ",\"p\":10.0,\"q\":1}"),
            good.replace("[1000,", "[01000,"),
            good.replace("[1000,", "[1000.0,"),
            good.replace(",0.5,", ",.5,"),
            good.replace(",0.5,", ",5.,"),
            good.replace(",0.5,", ",+0.5,"),
            good.replace(",0.5,", ",0x10,"),
            good.replace(",0.5,", ",012,"),
            good.replace(",0.5,", ",NaN,"),
            good.replace(",0.5,", ",1e99999,"),
            good.replace(",0.5,", ",1-2,"),
            good.replace(",0.5,", ",--1,"),
            good.replace(",0.5,", ",\"0.5\","),
            good.replace(",0.5,", ",null,"),
            good.replace(",9.8]", ",9.8,1]"),
            good.replace(",-1.25,9.8]", ",-1.25]"),
            good.replace("]],\"g\"", "],],\"g\""),
            good.replace("\"g\":", "\"G\":"),
            good.replace("IMU_BATCH", "IMU_STATUS"),
            "{\"command\":\"IMU_BATCH\",\"g\":[],\"a\":[]}",
            "{\"command\":\"IMU_BATCH\",\"a\":[[1,2,3,4]]",
            "{\"command\":\"IMU_BATCH\",\"a\":[[12345678901234567890,1,2,3]],\"g\":[]}",
            "{\"command\":\"IMU_BATCH\",\"a\":[],\"g\":[],\"p\":\"10\"}",
            "{\"command\":\"IMU_BATCH\",\"a\":[],\"g\":[],\"p\":}",
            "{\"command\":\"IMU_BATCH\",\"signature\":\"x\",\"request\":{}}",
            "{\"command\":\"IMU_BATCH\",\"a\":[" + List(65) { "[1,1,1,1]" }.joinToString(",") + "],\"g\":[]}",
        )
        for (line in refused) assertNull(line, ImuFrameCodec.decodeLine(line))
    }

    @Test fun zerosKeepThePlatformReadersSign() {
        val line = "{\"command\":\"IMU_BATCH\",\"a\":[[0,-0,0,-0.0]],\"g\":[[-0,0.0,-0,1]]}"
        val fast = checkLine(line)!!
        // An integer token is a long, so "-0" is +0; a decimal "-0.0" is Double.valueOf's -0.0.
        assertEquals(listOf(0, 0, (-0f).toRawBits()), fast.accel.single().let { listOf(it.ax, it.ay, it.az).map(Float::toRawBits) })
        assertEquals(listOf(0, 0), fast.gyro.single().let { listOf(it.gx, it.gy).map(Float::toRawBits) })
        assertEquals(0L, fast.accel.single().tMs)
        assertEquals(0L, fast.gyro.single().tMs)
    }

    @Test fun plainNumberFormsMatchOrgJson() {
        val tokens = listOf("0", "-0", "7", "-7", "123456789012345678", "-123456789012345678", "0.0", "-0.0",
            "1.0E10", "1.0E-5", "1E5", "1e-5", "0E5", "3.4028235E38", "-3.4028235E38", "1.4E-45", "1.17549435E-38",
            "9.80665", "0.001953125", "123456789012345.6", "1.2345678901234567", "7.038531137215585E-26",
            "1.0E22", "1.0E23", "1.0E-22", "1.0E-23", "100000000000000000000000.0", "0.000000000000000000000001",
            "1.0E-9999", "1.0E9999")
        for (t in tokens) {
            val line = "{\"command\":\"IMU_BATCH\",\"a\":[[5,$t,$t,1]],\"g\":[],\"p\":$t}"
            val fast = ImuFrameCodec.decodeLine(line)
            if (fast != null) checkLine(line)
            if (t != "1.0E-9999" && t != "1.0E9999") assertNotNull(t, fast)
        }
    }

    @Test fun mutatedLinesAreReadAsOrgJsonReadsThemOrRefused() {
        val alphabet = "0123456789-.eE,[]{}\" a"
        repeat(20000) {
            val chars = StringBuilder(batch(random.nextInt(1, 4), random.nextInt(0, 3), if (random.nextBoolean()) 10f else null))
            repeat(random.nextInt(1, 3)) {
                val at = random.nextInt(ImuFrameCodec.LINE_PREFIX.length, chars.length)
                when (random.nextInt(3)) {
                    0 -> chars.setCharAt(at, alphabet[random.nextInt(alphabet.length)])
                    1 -> chars.insert(at, alphabet[random.nextInt(alphabet.length)])
                    else -> chars.deleteCharAt(at)
                }
            }
            checkLine(chars.toString())
        }
    }
}
