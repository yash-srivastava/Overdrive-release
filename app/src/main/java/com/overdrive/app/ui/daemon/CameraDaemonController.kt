package com.overdrive.app.ui.daemon

import android.content.Context
import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.ui.model.DaemonStatus
import com.overdrive.app.ui.model.DaemonType
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.Socket

/**
 * Controller for the Camera Daemon (byd_cam_daemon).
 * 
 * Related processes that will be killed on stop:
 * - byd_cam_daemon (main daemon)
 * - ffmpeg (encoding/streaming)
 * - mediamtx (RTSP server)
 */
class CameraDaemonController(
    private val context: Context,
    private val adbLauncher: AdbDaemonLauncher
) : DaemonController {
    
    companion object {
        private const val TAG = "CameraDaemonCtrl"
        private const val DAEMON_TCP_PORT = 19876
        
        // All processes related to camera daemon that should be killed on stop
        private val RELATED_PROCESSES = listOf(
            "byd_cam_daemon",
            "ffmpeg",
            "mediamtx"
        )
        private val DILINK5_PROCESSES = listOf(
            "fast_cam_capture",
            "qcarcam_test"
        )
    }
    
    override val type = DaemonType.CAMERA_DAEMON
    
    override fun start(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STARTING, "Starting camera daemon...")
        
        val outputDir = context.getExternalFilesDir(null)?.absolutePath ?: com.overdrive.app.util.ScratchRoot.path("overdrive")
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        
        adbLauncher.launchDaemon(
            outputDir = outputDir,
            nativeLibDir = nativeLibDir,
            callback = callback.startCallback(message = { "Camera daemon running" })
        )
    }
    
    override fun stop(callback: DaemonCallback) {
        callback.onStatusChanged(DaemonStatus.STOPPING, "Stopping camera daemon...")

        // Try graceful shutdown via TCP command first so the daemon can flush
        // recordings + release codecs cleanly. Then hard-kill everything.
        Thread {
            val diLink5Selected = isDiLink5ModeSelected()
            val gracefulExitWait = diLink5GracefulExitWaitScript(
                sendShutdownCommand(), diLink5Selected)
            if (gracefulExitWait.isEmpty()) Thread.sleep(500)

            val killScript = buildStopScript(diLink5Selected, gracefulExitWait, disableRestart = true)
            adbLauncher.executeShellScript(
                killScript,
                callback.stopCallback("Camera daemon stopped", reportFailureAsStopped = true)
            )
        }.start()
    }
    
    /** Explicit stop plants the sentinel; teardown only runs the shared kill cascade. */
    private fun buildStopScript(
        diLink5Selected: Boolean,
        gracefulExitWait: String,
        disableRestart: Boolean,
    ): String = buildString {
        if (disableRestart) {
            append("echo \"disabled by ui at \$(date)\" > /data/local/tmp/camera_daemon.disabled\n")
            append("chmod 666 /data/local/tmp/camera_daemon.disabled 2>/dev/null\n")
        }
        // Disable the watchdog before the graceful wait and forced kill.
        append("rm -f /data/local/tmp/start_cam_daemon.sh /data/local/tmp/cam_watchdog.pid 2>/dev/null\n")
        append(gracefulExitWait)
        append(com.overdrive.app.launcher.DaemonLauncher.psAwkKillLine("cam_daemon"))
        if (diLink5Selected) {
            append(com.overdrive.app.camera.dilink5.DiLink5CaptureStop.gracefulStopScript())
        }
        relatedProcesses(diLink5Selected).forEach { proc ->
            append(com.overdrive.app.launcher.DaemonLauncher.psAwkKillLine(proc))
            append("killall -9 $proc 2>/dev/null\n")
        }
        // Sleep so SIGKILL'd daemon releases its lockfile, then rm it.
        // rm-after-pkill prevents the lockfile resurrection race
        // (daemon writes PID back into lock between rm and kill).
        append("sleep 1\n")
        append("rm -f /data/local/tmp/camera_daemon.lock 2>/dev/null\n")
        append("rm -rf /data/local/tmp/cam_watchdog.lock 2>/dev/null\n")
        append("echo done\n")
    }

    private fun sendShutdownCommand(): Boolean {
        return try {
            android.util.Log.i("CameraDaemonCtrl", "Attempting TCP shutdown on port $DAEMON_TCP_PORT")
            Socket("127.0.0.1", DAEMON_TCP_PORT).use { socket ->
                socket.soTimeout = 5000
                val writer = OutputStreamWriter(socket.getOutputStream())
                writer.write("{\"cmd\":\"shutdown\"}\n")
                writer.flush()
                
                val reader = socket.getInputStream().bufferedReader()
                val response = reader.readLine()
                android.util.Log.i("CameraDaemonCtrl", "Shutdown response: $response")
                
                response?.contains("\"status\":\"ok\"") == true
            }
        } catch (e: Exception) {
            android.util.Log.e("CameraDaemonCtrl", "TCP shutdown failed: ${e.message}")
            false
        }
    }

    private fun isDiLink5ModeSelected(): Boolean {
        com.overdrive.app.camera.dilink5.DiLink5Platform.refreshActiveMode()
        return com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
    }

    private fun relatedProcesses(diLink5Selected: Boolean): List<String> =
        if (diLink5Selected) RELATED_PROCESSES + DILINK5_PROCESSES
        else RELATED_PROCESSES

    private fun diLink5GracefulExitWaitScript(
        shutdownAccepted: Boolean,
        diLink5Selected: Boolean,
    ): String {
        if (!shutdownAccepted || !diLink5Selected) return ""
        return "WAIT=0\n" +
            "while [ \$WAIT -lt 22 ]; do\n" +
            "  ps -A -o PID,ARGS 2>/dev/null | grep -F 'byd_cam_daemon' " +
            "| grep -v grep >/dev/null || break\n" +
            "  sleep 1\n" +
            "  WAIT=\$((WAIT + 1))\n" +
            "done\n"
    }
    
    override fun isRunning(callback: (Boolean) -> Unit) {
        adbLauncher.isDaemonRunning(callback)
    }
    
    override fun cleanup() {
        val diLink5Selected = isDiLink5ModeSelected()
        val gracefulExitWait = diLink5GracefulExitWaitScript(
            sendShutdownCommand(), diLink5Selected)
        val killScript = buildStopScript(diLink5Selected, gracefulExitWait, disableRestart = false)
        adbLauncher.executeShellScript(
            killScript,
            CleanupLaunchCallback
        )
    }
    
    /**
     * Set the stream mode on the camera daemon.
     * @param mode "private" or "public"
     * @param callback Optional callback for result
     */
    fun setStreamMode(mode: String, callback: ((Boolean) -> Unit)? = null) {
        Thread {
            val success = sendTcpCommand("""{"cmd":"setStreamMode","mode":"$mode"}""")
            android.util.Log.i(TAG, "setStreamMode($mode) -> $success")
            callback?.invoke(success)
        }.start()
    }
    
    /**
     * Get the current stream mode from the camera daemon.
     */
    fun getStreamMode(callback: (String?) -> Unit) {
        Thread {
            val response = sendTcpCommandWithResponse("""{"cmd":"getStreamMode"}""")
            val mode = try {
                JSONObject(response ?: "{}").optString("mode", null)
            } catch (e: Exception) {
                null
            }
            callback(mode)
        }.start()
    }
    
    private fun sendTcpCommand(command: String): Boolean {
        return try {
            Socket("127.0.0.1", DAEMON_TCP_PORT).use { socket ->
                socket.soTimeout = 5000
                val writer = OutputStreamWriter(socket.getOutputStream())
                writer.write("$command\n")
                writer.flush()
                
                val reader = socket.getInputStream().bufferedReader()
                val response = reader.readLine()
                android.util.Log.d(TAG, "TCP response: $response")
                
                response?.contains("\"status\":\"ok\"") == true
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "TCP command failed: ${e.message}")
            false
        }
    }
    
    private fun sendTcpCommandWithResponse(command: String): String? {
        return try {
            Socket("127.0.0.1", DAEMON_TCP_PORT).use { socket ->
                socket.soTimeout = 5000
                val writer = OutputStreamWriter(socket.getOutputStream())
                writer.write("$command\n")
                writer.flush()
                
                val reader = socket.getInputStream().bufferedReader()
                reader.readLine()
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "TCP command failed: ${e.message}")
            null
        }
    }
}
