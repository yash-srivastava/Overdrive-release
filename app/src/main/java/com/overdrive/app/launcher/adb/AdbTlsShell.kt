package com.overdrive.app.launcher.adb

import android.content.Context
import android.os.SystemClock
import com.overdrive.app.logging.LogManager
import com.overdrive.app.power.AdbRecoveryLease
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shell over wireless debugging where it restores ADB ([WirelessAdbHeadUnit]), for firmware that keeps port 5555 refused
 * after the TLS restore. Each command gets its own local TLS connection, so a slow one never holds up others.
 */
class AdbTlsShell private constructor(private val context: Context) {
    data class Response(val output: String, val exitCode: Int)

    private val discovery = DiLink5AdbRecoveryDiscovery(context)
    private val searchLock = Any()
    @Volatile private var lastFound: DiLink5AdbRecoveryDiscovery.Endpoint? = null
    @Volatile private var searchAgainAtMs = 0L
    @Volatile private var lastLoggedPort = 0
    @Volatile private var credentials: Pair<AdbIdentityProvider.Identity, X509Certificate>? = null

    /**
     * Runs [command] within [deadlineMs]. A failure before the command was sent looks the endpoint
     * up again and retries once; after it was sent the result is unknown, so it throws instead.
     * A [sensitive] command carries secrets: any app could pass for adbd on a port that was only
     * found on this device, so there it goes only to a peer that proved to be adbd.
     */
    fun run(command: String, deadlineMs: Long, sensitive: Boolean): Response = try {
        runOnce(command, deadlineMs, sensitive).also { answering = true }
    } catch (failure: Exception) {
        answering = false
        throw failure
    }

    private fun runOnce(command: String, deadlineMs: Long, sensitive: Boolean): Response {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
        val (identity, certificate) = credentials()
        var failed: DiLink5AdbRecoveryDiscovery.Endpoint? = null
        while (true) {
            val endpoint = endpoint(failed, deadline)
            val remaining = remainingMs(deadline) ?: throw deadlineExceeded(deadlineMs)
            val result = AdbTlsTransport(
                identity,
                certificate,
                socketTimeoutMs = HANDSHAKE_TIMEOUT_MS.coerceAtMost(remaining),
                attemptTimeoutMs = remaining,
                streamTimeoutMs = remaining,
            ).use {
                it.runShell(
                    endpoint.address, endpoint.port, wrap(command),
                    provenPeer = sensitive && !endpoint.published,
                    endsStream = ::endsWithExitLine,
                )
            }
            if (result is AdbTlsTransport.Result.Complete) return parse(result.reply)
            if (result is AdbTlsTransport.Result.Timeout && (result.openDispatched || remainingMs(deadline) == null)) {
                throw deadlineExceeded(deadlineMs)
            }
            if (result.openDispatched) throw Exception("wireless debugging: ${describe(result)} after the command was sent")
            if (failed != null || result === AdbTlsTransport.Result.AuthorizationRejected) {
                throw Exception("wireless debugging: ${describe(result)}")
            }
            logger.info(TAG, "DI5: wireless debugging port ${endpoint.port} failed (${describe(result)}), " +
                "looking it up again")
            failed = endpoint
            // The port moves when adbd restarts; give it a moment to publish the new one.
            remainingMs(deadline)?.let { Thread.sleep(minOf(RETRY_PAUSE_MS, it / 4L)) }
        }
    }

    /** The port adbd publishes in its property, else the one found on this device. */
    private fun endpoint(
        failed: DiLink5AdbRecoveryDiscovery.Endpoint?,
        deadline: Long,
    ): DiLink5AdbRecoveryDiscovery.Endpoint {
        val published = discovery.discover(0L, AtomicBoolean(false), includeProperty = true)
        if (published is DiLink5AdbRecoveryDiscovery.Result.Found) {
            return published.endpoint.also { noteFound(it) }
        }
        if (published is DiLink5AdbRecoveryDiscovery.Result.NoValidatedWifi) {
            throw Exception("wireless debugging: no validated Wi-Fi")
        }
        return synchronized(searchLock) {
            lastFound?.takeIf { it != failed } ?: run {
                // Every command asks here, and a search that finds nothing keeps a core busy for a while.
                val now = SystemClock.elapsedRealtime()
                if (now < searchAgainAtMs) throw Exception("wireless debugging: port not found")
                val timeoutMs = ((remainingMs(deadline) ?: 0) / 2L).coerceIn(1L, SEARCH_MS)
                val found = discovery.discover(timeoutMs, AtomicBoolean(false), includeProperty = false)
                lastFound = (found as? DiLink5AdbRecoveryDiscovery.Result.Found)?.endpoint
                lastFound ?: run {
                    searchAgainAtMs = SystemClock.elapsedRealtime() + SEARCH_PAUSE_MS
                    throw Exception("wireless debugging: port not found")
                }
            }
        }.also { noteFound(it) }
    }

    /** Each new port once. */
    private fun noteFound(endpoint: DiLink5AdbRecoveryDiscovery.Endpoint) {
        if (lastLoggedPort == endpoint.port) return
        lastLoggedPort = endpoint.port
        logger.info(TAG, "DI5: wireless debugging on port ${endpoint.port}" + if (endpoint.published) " (adbd's property)" else "")
    }

    private fun credentials(): Pair<AdbIdentityProvider.Identity, X509Certificate> {
        val loaded = AdbIdentityProvider.forFilesDirectory(context.filesDir).load()
        if (!loaded.previouslyAuthenticated) throw Exception("wireless debugging: ADB key not authorized yet")
        credentials?.takeIf { it.first === loaded.identity }?.let { return it }
        val certificate = AdbCertificateStore(context.filesDir).loadOrCreate(loaded.identity).certificate
        return (loaded.identity to certificate).also { credentials = it }
    }

    companion object {
        private const val TAG = "AdbTlsShell"
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val SEARCH_MS = 5_000L
        private const val SEARCH_PAUSE_MS = 15_000L
        private const val RETRY_PAUSE_MS = 1_000L
        private const val NO_EXIT_STATUS = -1
        private const val PREFS = "adb_tls_shell"
        private const val KEY_REFUSED_BOOT = "classicRefusedBoot"
        private const val UNKNOWN_BOOT = "unknown-boot"
        /** Random per process, so no other output can pass for this exit line. */
        private val MARKER = "__OD_TLS_EXIT_" + java.lang.Long.toHexString(SecureRandom().nextLong()) + "_"
        private val EXIT_LINE = Regex("\n$MARKER(\\d{1,3})__\n")
        private val logger = LogManager.getInstance()
        @Volatile private var instance: AdbTlsShell? = null
        @Volatile private var refusedThisBoot: Boolean? = null
        @Volatile private var answering = false

        /** Commands use wireless debugging, and the last one got through. */
        fun isAnswering(): Boolean = refusedThisBoot == true && answering

        @JvmStatic
        fun get(context: Context): AdbTlsShell = instance ?: synchronized(this) {
            instance ?: AdbTlsShell(context.applicationContext ?: context).also { instance = it }
        }

        /** Port 5555 refused a TLS restore earlier this boot, so commands use wireless debugging. */
        @JvmStatic
        fun classicRefusedThisBoot(context: Context): Boolean {
            if (!WirelessAdbHeadUnit.isCurrent()) return false
            refusedThisBoot?.let { return it }
            val boot = AdbRecoveryLease.currentBootId()
            val stored = try { prefs(context).getString(KEY_REFUSED_BOOT, null) } catch (_: Exception) { null }
            return (boot != UNKNOWN_BOOT && stored == boot).also { refusedThisBoot = it }
        }

        /** Port 5555 still refuses after a dispatched restore. True when commands now use wireless debugging. */
        @JvmStatic
        fun noteClassicRefused(context: Context): Boolean {
            if (!WirelessAdbHeadUnit.isCurrent()) return false
            if (refusedThisBoot == true) return true
            refusedThisBoot = true
            val boot = AdbRecoveryLease.currentBootId()
            if (boot != UNKNOWN_BOOT) {
                try { prefs(context).edit().putString(KEY_REFUSED_BOOT, boot).apply() } catch (_: Exception) {}
            }
            logger.info(TAG, "DI5: port 5555 still closed after the TLS restore; " +
                "shell commands use wireless debugging for the rest of this boot")
            return true
        }

        /** A classic connection again: commands use it, and a later refusal is restored as before. */
        @JvmStatic
        fun noteClassicConnected(context: Context) {
            if (refusedThisBoot != true) return
            refusedThisBoot = false
            try { prefs(context).edit().remove(KEY_REFUSED_BOOT).apply() } catch (_: Exception) {}
            logger.info(TAG, "DI5: port 5555 connected; shell commands use it again")
        }

        /**
         * The command in a subshell, then its exit status on a line of its own. adbd runs it on a terminal, and hangs that
         * up once this side closes: a service just started in the background would go with it, nohup or not.
         */
        internal fun wrap(command: String): String =
            "trap '' HUP\n(\n$command\n)\nprintf '\\n$MARKER%d__\\n' \"\$?\""

        /** The exit line ends the stream even when a background child still holds it open. */
        internal fun endsWithExitLine(tail: ByteArray): Boolean {
            val text = String(tail, Charsets.ISO_8859_1)
            return EXIT_LINE.findAll(text).lastOrNull()?.range?.last == text.length - 1
        }

        /** Output without the exit line; [NO_EXIT_STATUS] when the shell ended without one (killed). */
        internal fun parse(raw: ByteArray): Response {
            val text = String(raw, Charsets.UTF_8)
            val exit = EXIT_LINE.findAll(text).lastOrNull() ?: return Response(text, NO_EXIT_STATUS)
            return Response(text.removeRange(exit.range), exit.groupValues[1].toInt())
        }

        private fun remainingMs(deadline: Long): Int? =
            TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                .takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

        private fun deadlineExceeded(deadlineMs: Long) =
            Exception("deadline ${deadlineMs}ms exceeded over wireless debugging")

        private fun describe(result: AdbTlsTransport.Result): String = when (result) {
            is AdbTlsTransport.Result.TransportFailure -> result.reason
            is AdbTlsTransport.Result.TlsFailure -> "TLS handshake failed"
            is AdbTlsTransport.Result.Timeout -> "timed out"
            is AdbTlsTransport.Result.Cancelled -> "cancelled"
            AdbTlsTransport.Result.AuthorizationRejected -> "ADB key not accepted"
            AdbTlsTransport.Result.RestartAmbiguous -> "connection closed"
            else -> result.javaClass.simpleName
        }

        private fun prefs(context: Context) = (context.applicationContext ?: context)
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}
