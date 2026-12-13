package com.overdrive.app.launcher

import android.content.Context
import com.overdrive.app.R
import com.overdrive.app.logging.LogManager

/**
 * Launches sing-box proxy via ADB shell.
 * 
 * Installs sing-box from jniLibs (libsingbox.so) to /data/local/tmp/sing-box
 * and manages the proxy process. This is the ADB fallback start path: it runs the
 * main proxy's own config (GlobalProxyDaemon.buildConfig) and, like SingboxController,
 * starts nothing in a build without a VLESS server (#1700).
 */
class SingboxLauncher(
    private val context: Context,
    private val adbShellExecutor: AdbShellExecutor,
    private val logManager: LogManager
) {
    // Error texts follow the in-app language, not the system locale.
    private val strings: Context get() = com.overdrive.app.util.AppLocaleContext.of(context)

    companion object {
        private const val TAG = "SingboxLauncher"
        
        // Paths
        private val SINGBOX_TMP_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("sing-box")
        private val SINGBOX_CONFIG_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("singbox_config.json")
        private val SINGBOX_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("singbox.log")
        
        // Default proxy port
        private const val PROXY_PORT = 8119
    }
    
    interface SingboxCallback {
        fun onLog(message: String)
        fun onStarted()
        fun onError(error: String)
    }
    
    /**
     * Launch sing-box proxy via ADB shell.
     */
    fun launchSingbox(callback: SingboxCallback) {
        // #1700: only the official build carries a VLESS server; never route traffic otherwise.
        if (!com.overdrive.app.daemon.proxy.ProxyConfiguration.isConfigured()) {
            logManager.info(TAG, "sing-box not started: this build has no proxy server")
            callback.onError(strings.getString(R.string.singbox_not_configured))
            return
        }
        logManager.info(TAG, "Launching sing-box...")
        callback.onLog("Setting up sing-box...")
        
        // Check if binary is installed
        adbShellExecutor.execute(
            command = "test -x $SINGBOX_TMP_PATH && echo yes || echo no",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim() == "yes") {
                        killExistingAndLaunch(callback)
                    } else {
                        installSingbox(callback)
                    }
                }
                
                override fun onError(error: String) {
                    installSingbox(callback)
                }
            }
        )
    }
    
    private fun installSingbox(callback: SingboxCallback) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val srcPath = "$nativeLibDir/libsingbox.so"
        
        callback.onLog("Installing sing-box...")
        
        // Check if source exists
        adbShellExecutor.execute(
            command = "test -f $srcPath && echo yes || echo no",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim() != "yes") {
                        logManager.error(TAG, "libsingbox.so not found")
                        callback.onError(strings.getString(R.string.daemon_err_lib_missing, "libsingbox.so", "jniLibs/arm64-v8a/"))
                        return
                    }
                    
                    // Copy and make executable
                    adbShellExecutor.execute(
                        command = "cp $srcPath $SINGBOX_TMP_PATH && chmod +x $SINGBOX_TMP_PATH",
                        callback = object : AdbShellExecutor.ShellCallback {
                            override fun onSuccess(copyOutput: String) {
                                callback.onLog("sing-box installed")
                                killExistingAndLaunch(callback)
                            }
                            
                            override fun onError(error: String) {
                                logManager.error(TAG, "Failed to install sing-box: $error")
                                callback.onError(strings.getString(R.string.daemon_err_install_failed, "sing-box", error))
                            }
                        }
                    )
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to check sing-box source: $error")
                    callback.onError(strings.getString(R.string.daemon_err_singbox_source_check_failed, error))
                }
            }
        )
    }
    
    private fun killExistingAndLaunch(callback: SingboxCallback) {
        callback.onLog("Stopping existing sing-box...")

        // ps+awk+kill instead of pkill -f. The latter self-matches because
        // execute() wraps body in `sh -c "<cmd>"` and the wrapper's argv
        // contains the literal "sing-box" — toybox pkill SIGKILLs the
        // calling shell before any subsequent commands run.
        adbShellExecutor.execute(
            command = "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F sing-box | grep -v grep " +
                "| awk '{print \$1}' | while read pid; do " +
                "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
                "true",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    Thread.sleep(500)
                    cleanupAndLaunch(callback)
                }

                override fun onError(error: String) {
                    cleanupAndLaunch(callback)
                }
            }
        )
    }
    
    private fun cleanupAndLaunch(callback: SingboxCallback) {
        // Remove old config and logs
        adbShellExecutor.execute(
            command = "rm -f $SINGBOX_CONFIG_PATH $SINGBOX_LOG 2>/dev/null || true",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    createConfigAndLaunch(callback)
                }
                
                override fun onError(error: String) {
                    createConfigAndLaunch(callback)
                }
            }
        )
    }
    
    private fun createConfigAndLaunch(callback: SingboxCallback) {
        callback.onLog("Creating sing-box config...")
        
        // The main proxy's own config, with the server from the official build's BuildConfig.
        val config = com.overdrive.app.daemon.GlobalProxyDaemon.buildConfig()

        // The command carries the credentials, so it must not reach the log.
        adbShellExecutor.executeSensitive(
            command = "echo '$config' > $SINGBOX_CONFIG_PATH",
            description = "write sing-box config",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    launchSingboxInternal(callback)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to write config: $error")
                    callback.onError(strings.getString(R.string.daemon_err_write_config_failed, error))
                }
            }
        )
    }
    
    private fun launchSingboxInternal(callback: SingboxCallback) {
        callback.onLog("Starting sing-box...")
        
        val cmd = "nohup $SINGBOX_TMP_PATH run -c $SINGBOX_CONFIG_PATH > $SINGBOX_LOG 2>&1 &"
        
        logManager.debug(TAG, "Executing: $cmd")
        
        adbShellExecutor.execute(
            command = cmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "sing-box launch command sent")
                    callback.onLog("Waiting for sing-box to start...")
                    waitForStartup(callback, 1)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch sing-box: $error")
                    callback.onError(strings.getString(R.string.cloudflared_error_spawn_failed, error))
                }
            }
        )
    }
    
    private fun waitForStartup(callback: SingboxCallback, attempt: Int) {
        if (attempt > 10) {
            adbShellExecutor.execute(
                command = "cat $SINGBOX_LOG 2>/dev/null | tail -20",
                callback = object : AdbShellExecutor.ShellCallback {
                    override fun onSuccess(output: String) {
                        logManager.error(TAG, "sing-box startup timed out. Log: $output")
                        callback.onError(strings.getString(R.string.daemon_err_startup_timeout_log, output))
                    }
                    
                    override fun onError(error: String) {
                        callback.onError(strings.getString(R.string.daemon_err_startup_timeout))
                    }
                }
            )
            return
        }
        
        Thread.sleep(500)
        
        // Check if process is running
        adbShellExecutor.execute(
            command = "pidof sing-box >/dev/null 2>&1 && echo RUNNING || echo NOT_RUNNING",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.contains("RUNNING") && !output.contains("NOT_RUNNING")) {
                        logManager.info(TAG, "sing-box started successfully")
                        callback.onLog("sing-box running on port $PROXY_PORT")
                        callback.onStarted()
                    } else {
                        callback.onLog("Waiting... ($attempt/10)")
                        waitForStartup(callback, attempt + 1)
                    }
                }
                
                override fun onError(error: String) {
                    callback.onLog("Waiting... ($attempt/10)")
                    waitForStartup(callback, attempt + 1)
                }
            }
        )
    }
    
    /**
     * Stop sing-box proxy.
     */
    fun stopSingbox(callback: SingboxCallback) {
        logManager.info(TAG, "Stopping sing-box...")
        callback.onLog("Stopping sing-box...")

        // ps+awk+kill — see killExistingAndLaunch above for self-match
        // explanation.
        adbShellExecutor.execute(
            command = "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F sing-box | grep -v grep " +
                "| awk '{print \$1}' | while read pid; do " +
                "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
                "true",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "sing-box stopped")
                    callback.onLog("sing-box stopped")
                    callback.onStarted() // Signal completion
                }
                
                override fun onError(error: String) {
                    callback.onLog("sing-box stopped")
                    callback.onStarted()
                }
            }
        )
    }
    
    /**
     * Check if sing-box is running.
     */
    fun isRunning(callback: (Boolean) -> Unit) {
        adbShellExecutor.execute(
            command = "pgrep -f sing-box",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    callback(output.trim().isNotEmpty())
                }
                
                override fun onError(error: String) {
                    callback(false)
                }
            }
        )
    }
}
