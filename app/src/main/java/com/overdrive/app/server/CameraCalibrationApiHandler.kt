package com.overdrive.app.server

import com.overdrive.app.setup.BydCarTypeCodes
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream

internal object CameraCalibrationApiHandler {
    private val calibration = CameraCalibration(File("/system/app/AutoVideo/AutoVideo.apk"))

    @JvmStatic
    fun handle(method: String, out: OutputStream): Boolean {
        if (method != "GET") {
            HttpResponse.sendError(out, 405, "Method Not Allowed")
            return true
        }
        HttpResponse.sendJson(out, response().toString())
        return true
    }

    private fun response(): JSONObject {
        val carType = try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            (get.invoke(null, BydCarTypeCodes.CAR_TYPE_PROPERTY) as? String)?.trim()?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
        val project = carType?.let { CameraCalibration.projectFor(it) }
        val result = JSONObject()
            .put("carType", carType ?: JSONObject.NULL)
            .put("project", project ?: JSONObject.NULL)
        fun failure(error: String) = result.put("success", false).put("error", error)
        if (carType == null) return failure("unavailable")
        if (project == null) return failure("unsupported_car")
        val config = try {
            calibration.read(project) ?: return failure("not_found")
        } catch (_: IOException) {
            return failure("unavailable")
        } catch (_: SecurityException) {
            return failure("unavailable")
        }
        return result.put("success", true).put("source", "model").put("config", config)
    }
}
