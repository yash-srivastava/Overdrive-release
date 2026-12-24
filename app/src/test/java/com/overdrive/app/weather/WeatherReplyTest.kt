package com.overdrive.app.weather

import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class WeatherReplyTest {
    private fun response(code: Int, body: ResponseBody?) = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body)
        .build()

    private fun reason(response: Response, limit: Long): String {
        try {
            WeatherReply.read(response, limit)
            fail("Expected a rejected reply")
        } catch (e: Exception) {
            return WeatherReply.failureReason(e)
        } finally {
            response.body?.close()
        }
        throw AssertionError("Expected a rejected reply")
    }

    @Test
    fun responseFailuresKeepTheirReasonWithoutProviderText() {
        assertEquals("HTTP 429", reason(response(429, "provider details".toResponseBody()), 100))
        assertEquals("HTTP 503", reason(response(503, "".toResponseBody()), 100))
        assertEquals("missing response body", reason(response(200, null), 100))
        assertEquals("oversized response body", reason(response(200, "12345".toResponseBody()), 4))
        assertEquals("JSONException", reason(response(200, "not JSON".toResponseBody()), 100))
        assertEquals("IOException", WeatherReply.failureReason(java.io.IOException("private request URL")))
    }

    @Test
    fun unknownLengthBodiesAreAlsoBounded() {
        val body = object : ResponseBody() {
            private val bytes = Buffer().writeUtf8("12345")
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = bytes
        }
        assertEquals("oversized response body", reason(response(200, body), 4))
    }

    @Test
    fun aValidReplyAtTheLimitStillParses() {
        val json = "{\"value\":42}"
        response(200, json.toResponseBody()).use {
            assertEquals(42, WeatherReply.read(it, json.length.toLong()).getInt("value"))
        }
    }
}
