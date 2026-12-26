package com.overdrive.app.launcher.adb

import java.io.EOFException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Local-only TLS 1.3 ADB transport: requests the classic network listener, or runs one shell
 * command. [streamTimeoutMs] bounds each read once the service is open.
 */
class AdbTlsTransport(
    private val identity: AdbIdentityProvider.Identity,
    private val certificate: X509Certificate,
    private val connectTimeoutMs: Int = 3_000,
    private val socketTimeoutMs: Int = 5_000,
    private val attemptTimeoutMs: Int = 30_000,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val streamTimeoutMs: Int = socketTimeoutMs,
) : AutoCloseable {
    sealed class Result(open val openDispatched: Boolean) {
        data object RestartObserved : Result(true)
        data object RestartAmbiguous : Result(true)
        data class Complete(val reply: ByteArray) : Result(true)
        data object AuthorizationRejected : Result(false)
        data class TlsFailure(
            override val openDispatched: Boolean = false,
        ) : Result(openDispatched)
        data class Timeout(override val openDispatched: Boolean) : Result(openDispatched)
        data class Cancelled(override val openDispatched: Boolean) : Result(openDispatched)
        /** [dropped]: adbd hung up before it had said anything. */
        data class TransportFailure(
            val reason: String,
            override val openDispatched: Boolean = false,
            val dropped: Boolean = false,
        ) : Result(openDispatched)
    }

    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeSocket: Socket? = null

    /**
     * One service request: its destination, stream bounds and early end (see AdbWireProtocol.openService). With
     * [provenPeer] it goes only to a peer that listed this app's key, which adbd knows and another app's server doesn't.
     */
    private class Service(
        val destination: String,
        val provenPeer: Boolean = false,
        val maxPackets: Int = AdbWireProtocol.MAX_SERVICE_PACKETS,
        val maxStreamBytes: Int = AdbWireProtocol.MAX_STREAM_BYTES,
        val endsStream: (ByteArray) -> Boolean = { false },
    )

    fun openClassicListener(address: InetAddress, port: Int): Result =
        exchange(address, port, Service("tcpip:5555"))

    /** Runs `shell:<command>`; [Result.Complete] carries its output up to where [endsStream] stopped it. */
    fun runShell(
        address: InetAddress,
        port: Int,
        command: String,
        provenPeer: Boolean = false,
        endsStream: (ByteArray) -> Boolean,
    ): Result = exchange(
        address, port, Service("shell:$command", provenPeer, Int.MAX_VALUE, SHELL_OUTPUT_BYTES, endsStream),
    )

    /**
     * adbd names a connection after its descriptor, and drops a new one while it still clears away the last one of that name:
     * on a busy head unit one in five that follow each other directly. A moment later it takes it.
     */
    private fun exchange(address: InetAddress, port: Int, service: Service): Result {
        val deadlineNanos = monotonicNanos() + TimeUnit.MILLISECONDS.toNanos(attemptTimeoutMs.toLong())
        for (pauseMs in DROPPED_PAUSES_MS) {
            val result = exchangeOnce(address, port, service, deadlineNanos)
            if (result !is Result.TransportFailure || !result.dropped) return result
            try {
                Thread.sleep(pauseMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return result
            }
        }
        return exchangeOnce(address, port, service, deadlineNanos)
    }

    private fun exchangeOnce(address: InetAddress, port: Int, service: Service, deadlineNanos: Long): Result {
        if (port !in 1..65535 || !isLocalAddress(address)) {
            return Result.TransportFailure("non_local_endpoint")
        }
        if (cancelled.get()) return Result.Cancelled(false)
        var openDispatched = false
        var answered = false
        var plain: Socket? = null
        var tls: SSLSocket? = null
        val deadlineWatcher = Thread({
            val remaining = deadlineNanos - monotonicNanos()
            if (remaining > 0) {
                try {
                    TimeUnit.NANOSECONDS.sleep(remaining)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            try { activeSocket?.close() } catch (_: Exception) {}
        }, "AdbTlsDeadline").apply { isDaemon = true }
        deadlineWatcher.start()
        return try {
            plain = Socket()
            activeSocket = plain
            applyRemainingTimeout(plain, deadlineNanos)
            plain.connect(
                InetSocketAddress(address, port),
                minOf(connectTimeoutMs, remainingMillis(deadlineNanos)),
            )
            beforeIo(plain, deadlineNanos)
            AdbWireProtocol.writePacket(plain.getOutputStream(), connectRequest())
            beforeIo(plain, deadlineNanos)
            val response = AdbWireProtocol.readPacket(plain.getInputStream())
            answered = true
            if (response.command == AdbWireProtocol.CNXN ||
                response.command == AdbWireProtocol.AUTH
            ) {
                if (service.provenPeer) return Result.TransportFailure(PEER_NOT_PROVEN)
                return authenticate(plain, deadlineNanos, response, service) {
                    openDispatched = true
                }
            }
            if (response.command != AdbWireProtocol.STLS ||
                response.arg0 != AdbWireProtocol.STLS_VERSION
            ) {
                return Result.TransportFailure("unexpected_plain_handshake_packet")
            }
            beforeIo(plain, deadlineNanos)
            AdbWireProtocol.writePacket(
                plain.getOutputStream(),
                AdbWireProtocol.Packet(
                    AdbWireProtocol.STLS,
                    AdbWireProtocol.STLS_VERSION,
                    0,
                    ByteArray(0),
                ),
            )
            beforeIo(plain, deadlineNanos)
            tls = createContext().socketFactory.createSocket(
                plain,
                address.hostAddress,
                port,
                true,
            ) as SSLSocket
            activeSocket = tls
            tls.enabledProtocols = arrayOf("TLSv1.3")
            applyRemainingTimeout(tls, deadlineNanos)
            tls.startHandshake()
            if (service.provenPeer && !keyListed) return Result.TransportFailure(PEER_NOT_PROVEN)
            beforeIo(tls, deadlineNanos)
            authenticate(tls, deadlineNanos, null, service) { openDispatched = true }
        } catch (_: CancelledException) {
            Result.Cancelled(openDispatched)
        } catch (_: DeadlineException) {
            Result.Timeout(openDispatched)
        } catch (_: SocketTimeoutException) {
            Result.Timeout(openDispatched)
        } catch (_: javax.net.ssl.SSLException) {
            if (deadlineExpired(deadlineNanos)) Result.Timeout(openDispatched)
            else keyRefusal(openDispatched) ?: Result.TlsFailure(openDispatched)
        } catch (_: EOFException) {
            if (openDispatched) Result.RestartAmbiguous
            else keyRefusal(false) ?: Result.TransportFailure("eof_before_open", dropped = !answered)
        } catch (error: Exception) {
            if (deadlineExpired(deadlineNanos)) Result.Timeout(openDispatched)
            else keyRefusal(openDispatched) ?: Result.TransportFailure(
                error.javaClass.simpleName, openDispatched,
                dropped = !answered && error is SocketException && error !is ConnectException,
            )
        } finally {
            deadlineWatcher.interrupt()
            try { tls?.close() } catch (_: Exception) {}
            if (tls == null) try { plain?.close() } catch (_: Exception) {}
            activeSocket = null
        }
    }

    private fun authenticate(
        socket: Socket,
        deadlineNanos: Long,
        firstPacket: AdbWireProtocol.Packet?,
        service: Service,
        onOpenDispatching: () -> Unit,
    ): Result {
        val input = socket.inputStream
        val output = socket.outputStream
        var authStage = 0
        var pendingPacket = firstPacket
        repeat(6) {
            beforeIo(socket, deadlineNanos)
            val packet = pendingPacket ?: AdbWireProtocol.readPacket(input, AdbWireProtocol.VERSION)
            pendingPacket = null
            when (packet.command) {
                AdbWireProtocol.CNXN -> {
                    val stream = AdbWireProtocol.openService(
                        input,
                        output,
                        service.destination,
                        minOf(packet.arg0, AdbWireProtocol.VERSION),
                        maxPackets = service.maxPackets,
                        maxStreamBytes = service.maxStreamBytes,
                        beforeIo = { beforeIo(socket, deadlineNanos, streamTimeoutMs) },
                        onOpenDispatching = onOpenDispatching,
                        endsStream = service.endsStream,
                    )
                    return when (stream) {
                        is AdbWireProtocol.StreamResult.Complete -> Result.Complete(stream.payload)
                        is AdbWireProtocol.StreamResult.Incomplete -> when (stream.reason) {
                            "eof" -> Result.RestartAmbiguous
                            "timeout" -> Result.Timeout(true)
                            else -> Result.TransportFailure("incomplete_${stream.reason}", true)
                        }
                    }
                }
                AdbWireProtocol.AUTH -> {
                    if (packet.arg0 != AdbWireProtocol.AUTH_TOKEN) {
                        return Result.TransportFailure("unexpected_auth_kind")
                    }
                    when (authStage) {
                        0 -> {
                            val signature = AdbAuthTokenSigner.sign(
                                packet.payload,
                                identity.javaKeyPair.private,
                            )
                            beforeIo(socket, deadlineNanos)
                            AdbWireProtocol.writePacket(
                                output,
                                AdbWireProtocol.Packet(
                                    AdbWireProtocol.AUTH,
                                    AdbWireProtocol.AUTH_SIGNATURE,
                                    0,
                                    signature,
                                ),
                            )
                            authStage = 1
                        }
                        1 -> {
                            beforeIo(socket, deadlineNanos)
                            AdbWireProtocol.writePacket(
                                output,
                                AdbWireProtocol.Packet(
                                    AdbWireProtocol.AUTH,
                                    AdbWireProtocol.AUTH_PUBLIC_KEY,
                                    0,
                                    identity.adbPublicKey,
                                ),
                            )
                            authStage = 2
                        }
                        else -> return Result.AuthorizationRejected
                    }
                }
                else -> return Result.TransportFailure("unexpected_handshake_packet")
            }
        }
        return Result.TransportFailure("handshake_packet_limit")
    }

    private fun beforeIo(socket: Socket, deadlineNanos: Long, timeoutMs: Int = socketTimeoutMs) {
        checkCancelled()
        applyRemainingTimeout(socket, deadlineNanos, timeoutMs)
    }

    private fun applyRemainingTimeout(socket: Socket, deadlineNanos: Long, timeoutMs: Int = socketTimeoutMs) {
        socket.soTimeout = minOf(timeoutMs, remainingMillis(deadlineNanos)).coerceAtLeast(1)
    }

    private fun remainingMillis(deadlineNanos: Long): Int {
        val remaining = deadlineNanos - monotonicNanos()
        if (remaining <= 0) throw DeadlineException()
        return TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun deadlineExpired(deadlineNanos: Long): Boolean = monotonicNanos() >= deadlineNanos

    /**
     * Always this app's certificate. Where a server would name the issuers it accepts, adbd names the ADB keys it knows, so
     * the platform's own choice finds no match, sends nothing, and adbd ends the handshake.
     */
    private inner class AdbKeyManager : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String {
            keyListed = issuers.orEmpty().any { it.name.contains(keyFingerprint, ignoreCase = true) }
            keyNotListed = !issuers.isNullOrEmpty() && !keyListed
            return ALIAS
        }
        override fun chooseEngineClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?): PrivateKey = identity.javaKeyPair.private
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    }

    /** adbd named the keys it knows, and this app's is one of them. */
    @Volatile private var keyListed = false
    /** It named them and this app's is not one of them any more (Android forgets a key unused for a week). */
    @Volatile private var keyNotListed = false
    private val keyFingerprint: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded).joinToString("") { "%02X".format(it) }
    }

    /** Why adbd ended the connection before the command, when the key is why. */
    private fun keyRefusal(openDispatched: Boolean): Result? =
        Result.AuthorizationRejected.takeIf { keyNotListed && !openDispatched }

    private fun createContext(): SSLContext {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                // adbd signs its own at every start, dated by a clock that may be set back later: its dates say nothing.
                require(!chain.isNullOrEmpty()) { "TLS peer supplied no certificate" }
            }
        }
        return SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf<KeyManager>(AdbKeyManager()), arrayOf<TrustManager>(trust), null)
        }
    }

    private fun checkCancelled() {
        if (cancelled.get()) throw CancelledException()
    }

    override fun close() {
        cancelled.set(true)
        try { activeSocket?.close() } catch (_: Exception) {}
    }

    companion object {
        private const val ALIAS = "adb"
        internal const val PEER_NOT_PROVEN = "peer not proven to be adbd"
        /** Bounds one shell command's output; far above any command OverDrive runs. */
        private const val SHELL_OUTPUT_BYTES = 16 * 1_048_576
        private val DROPPED_PAUSES_MS = longArrayOf(50, 150, 400)

        internal fun connectRequest() = AdbWireProtocol.Packet(
            AdbWireProtocol.CNXN, AdbWireProtocol.VERSION, AdbWireProtocol.MAX_PAYLOAD, "host::features=\u0000".toByteArray(),
        )

        fun isLocalAddress(address: InetAddress): Boolean =
            address.isLoopbackAddress || try {
                NetworkInterface.getByInetAddress(address) != null
            } catch (_: Exception) {
                false
            }
    }

    private class CancelledException : Exception()
    private class DeadlineException : Exception()
}

/** Encodes an already-digested ADB AUTH token as a raw PKCS#1 v1.5 SHA-1 signature. */
internal object AdbAuthTokenSigner {
    private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
        0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
    )

    fun sign(token: ByteArray, privateKey: PrivateKey): ByteArray {
        require(token.size == SHA1_BYTES) { "ADB AUTH token must be a SHA-1 digest" }
        val keyBytes = (privateKey as? java.security.interfaces.RSAKey)
            ?.modulus?.bitLength()?.let { (it + 7) / 8 }
            ?: throw IllegalArgumentException("ADB identity is not RSA")
        val digestInfoSize = SHA1_DIGEST_INFO_PREFIX.size + token.size
        require(keyBytes >= digestInfoSize + 11) { "ADB RSA key is too short" }
        val encoded = ByteArray(keyBytes) { 0xff.toByte() }
        encoded[0] = 0
        encoded[1] = 1
        val separator = keyBytes - digestInfoSize - 1
        encoded[separator] = 0
        SHA1_DIGEST_INFO_PREFIX.copyInto(encoded, separator + 1)
        token.copyInto(encoded, separator + 1 + SHA1_DIGEST_INFO_PREFIX.size)
        return Cipher.getInstance("RSA/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, privateKey)
            doFinal(encoded)
        }
    }

    private const val SHA1_BYTES = 20
}
