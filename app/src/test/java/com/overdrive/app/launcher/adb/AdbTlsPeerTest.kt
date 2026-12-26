package com.overdrive.app.launcher.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import javax.crypto.Cipher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class AdbTlsPeerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun loopbackPeerNegotiatesTls13AndSeesSharedClientIdentity() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val seenCertificate = AtomicReference<X509Certificate>()
        val protocol = AtomicReference<String>()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        val peer = Thread {
            try {
                listener.accept().use { plain ->
                    val cnxn = AdbWireProtocol.readPacket(plain.getInputStream())
                    assertEquals(AdbWireProtocol.CNXN, cnxn.command)
                    AdbWireProtocol.writePacket(
                        plain.getOutputStream(),
                        AdbWireProtocol.Packet(
                            AdbWireProtocol.STLS, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0),
                        ),
                    )
                    val stls = AdbWireProtocol.readPacket(plain.getInputStream())
                    assertEquals(AdbWireProtocol.STLS, stls.command)
                    val tls = serverContext(identity, certificate).socketFactory.createSocket(
                        plain, "127.0.0.1", listener.localPort, false,
                    ) as SSLSocket
                    tls.use {
                        it.useClientMode = false
                        it.needClientAuth = true
                        it.enabledProtocols = arrayOf("TLSv1.3")
                        it.startHandshake()
                        protocol.set(it.session.protocol)
                        seenCertificate.set(it.session.peerCertificates.first() as X509Certificate)
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(
                                AdbWireProtocol.CNXN,
                                AdbWireProtocol.VERSION,
                                AdbWireProtocol.MAX_PAYLOAD,
                                "device::\u0000".toByteArray(),
                            ),
                        )
                        val open = AdbWireProtocol.readPacket(it.inputStream, AdbWireProtocol.VERSION)
                        assertEquals("tcpip:5555\u0000", String(open.payload))
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(AdbWireProtocol.OKAY, 7, open.arg0, ByteArray(0)),
                        )
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(AdbWireProtocol.CLSE, 7, open.arg0, ByteArray(0)),
                        )
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                listener.close()
                done.countDown()
            }
        }
        peer.start()
        val result = AdbTlsTransport(identity, certificate)
            .use { it.openClassicListener(InetAddress.getByName("127.0.0.1"), listener.localPort) }
        assertTrue(result is AdbTlsTransport.Result.Complete)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(failure.get())
        assertEquals("TLSv1.3", protocol.get())
        assertArrayEquals(identity.javaKeyPair.public.encoded, seenCertificate.get().publicKey.encoded)
        assertTrue(listener.isClosed)
    }

    @Test fun plaintextCnxnContinuesWithoutRequestingTlsOrSendingASecondCnxn() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                listener.accept().use { socket ->
                    val host = AdbWireProtocol.readPacket(socket.inputStream)
                    assertEquals(AdbWireProtocol.CNXN, host.command)
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(
                            AdbWireProtocol.CNXN,
                            AdbWireProtocol.VERSION,
                            AdbWireProtocol.MAX_PAYLOAD,
                            "device::\u0000".toByteArray(),
                        ),
                    )
                    val open = AdbWireProtocol.readPacket(socket.inputStream, AdbWireProtocol.VERSION)
                    assertEquals(AdbWireProtocol.OPEN, open.command)
                    assertEquals("tcpip:5555\u0000", String(open.payload))
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(AdbWireProtocol.OKAY, 9, open.arg0, ByteArray(0)),
                    )
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(AdbWireProtocol.CLSE, 9, open.arg0, ByteArray(0)),
                    )
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                listener.close()
                done.countDown()
            }
        }.start()

        val result = AdbTlsTransport(identity, certificate)
            .use { it.openClassicListener(InetAddress.getByName("127.0.0.1"), listener.localPort) }

        assertTrue(result is AdbTlsTransport.Result.Complete)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(failure.get())
    }

    /** adbd drops a connection that arrives while it still clears away the one before, before it has said anything. */
    @Test fun aDroppedConnectionIsTriedAgainUntilAdbdTakesIt() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        fun run(drops: Int): Pair<AdbTlsTransport.Result, Int> {
            val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
            var accepted = 0
            val peer = Thread {
                try {
                    while (true) listener.accept().use {
                        if (accepted++ < drops) {
                            if (accepted % 2 == 0) it.setSoLinger(true, 0) // a reset instead of a plain end
                            return@use
                        }
                        AdbWireProtocol.readPacket(it.getInputStream())
                        fun send(command: Int, arg0: Int, arg1: Int, text: String) =
                            AdbWireProtocol.writePacket(it.getOutputStream(), AdbWireProtocol.Packet(command, arg0, arg1, text.toByteArray()))
                        send(AdbWireProtocol.CNXN, AdbWireProtocol.VERSION, AdbWireProtocol.MAX_PAYLOAD, "device::\u0000")
                        val open = AdbWireProtocol.readPacket(it.getInputStream(), AdbWireProtocol.VERSION)
                        send(AdbWireProtocol.OKAY, 7, open.arg0, "")
                        send(AdbWireProtocol.CLSE, 7, open.arg0, "")
                        AdbWireProtocol.readPacket(it.getInputStream(), AdbWireProtocol.VERSION)
                    }
                } catch (_: Exception) {
                }
            }
            peer.start()
            val result = AdbTlsTransport(identity, certificate).use {
                it.runShell(InetAddress.getByName("127.0.0.1"), listener.localPort, "true") { false }
            }
            listener.close()
            peer.join(2_000)
            return result to accepted
        }
        for (drops in 0..3) {
            val (result, accepted) = run(drops)
            assertTrue("$drops dropped: $result", result is AdbTlsTransport.Result.Complete)
            assertEquals(drops + 1, accepted)
        }
        val (result, accepted) = run(99)
        assertTrue("$result", result is AdbTlsTransport.Result.TransportFailure && !result.openDispatched)
        assertEquals("it gives up in the end", 4, accepted)
    }

    @Test fun aPortNothingListensOnIsNotTriedAgain() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val closed = ServerSocket(0).use { it.localPort }
        val result = AdbTlsTransport(identity, certificate).use {
            it.runShell(InetAddress.getByName("127.0.0.1"), closed, "true") { false }
        }
        assertEquals(AdbTlsTransport.Result.TransportFailure("ConnectException"), result)
    }

    @Test fun plaintextAuthChallengeIsAnsweredBeforeClassicServiceOpen() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                listener.accept().use { socket ->
                    assertEquals(AdbWireProtocol.CNXN, AdbWireProtocol.readPacket(socket.inputStream).command)
                    val token = ByteArray(20) { it.toByte() }
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(
                            AdbWireProtocol.AUTH,
                            AdbWireProtocol.AUTH_TOKEN,
                            0,
                            token,
                        ),
                    )
                    val signature = AdbWireProtocol.readPacket(socket.inputStream, AdbWireProtocol.VERSION)
                    assertEquals(AdbWireProtocol.AUTH, signature.command)
                    assertEquals(AdbWireProtocol.AUTH_SIGNATURE, signature.arg0)
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(
                            AdbWireProtocol.CNXN,
                            AdbWireProtocol.VERSION,
                            AdbWireProtocol.MAX_PAYLOAD,
                            "device::\u0000".toByteArray(),
                        ),
                    )
                    val open = AdbWireProtocol.readPacket(socket.inputStream, AdbWireProtocol.VERSION)
                    assertEquals(AdbWireProtocol.OPEN, open.command)
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(AdbWireProtocol.OKAY, 11, open.arg0, ByteArray(0)),
                    )
                    AdbWireProtocol.writePacket(
                        socket.outputStream,
                        AdbWireProtocol.Packet(AdbWireProtocol.CLSE, 11, open.arg0, ByteArray(0)),
                    )
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                listener.close()
                done.countDown()
            }
        }.start()

        val result = AdbTlsTransport(identity, certificate)
            .use { it.openClassicListener(InetAddress.getByName("127.0.0.1"), listener.localPort) }

        assertTrue(result is AdbTlsTransport.Result.Complete)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(failure.get())
    }

    @Test fun tlsAuthBranchesSendSignatureThenTheClassicPublicKey() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val verified = AtomicReference(false)
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        Thread {
            try {
                listener.accept().use { plain ->
                    AdbWireProtocol.readPacket(plain.inputStream)
                    AdbWireProtocol.writePacket(
                        plain.outputStream,
                        AdbWireProtocol.Packet(AdbWireProtocol.STLS, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0)),
                    )
                    AdbWireProtocol.readPacket(plain.inputStream)
                    val tls = serverContext(identity, certificate).socketFactory.createSocket(
                        plain, "127.0.0.1", listener.localPort, false,
                    ) as SSLSocket
                    tls.use {
                        it.useClientMode = false
                        it.needClientAuth = true
                        it.enabledProtocols = arrayOf("TLSv1.3")
                        it.startHandshake()
                        val token = ByteArray(20) { index -> index.toByte() }
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(
                                AdbWireProtocol.AUTH, AdbWireProtocol.AUTH_TOKEN, 0, token,
                            ),
                        )
                        val signature = AdbWireProtocol.readPacket(it.inputStream, AdbWireProtocol.VERSION)
                        assertEquals(AdbWireProtocol.AUTH_SIGNATURE, signature.arg0)
                        val decoded = Cipher.getInstance("RSA/ECB/NoPadding").run {
                            init(Cipher.DECRYPT_MODE, identity.javaKeyPair.public)
                            doFinal(signature.payload)
                        }
                        val expectedTail = byteArrayOf(
                            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
                        ) + token
                        assertEquals(0, decoded[0].toInt())
                        assertEquals(1, decoded[1].toInt())
                        val separator = (2 until decoded.size).firstOrNull { decoded[it] == 0.toByte() } ?: -1
                        assertTrue(separator >= 10)
                        assertTrue(decoded.sliceArray(2 until separator).all { byte -> byte == 0xff.toByte() })
                        assertArrayEquals(expectedTail, decoded.copyOfRange(separator + 1, decoded.size))
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(
                                AdbWireProtocol.AUTH, AdbWireProtocol.AUTH_TOKEN, 0, token,
                            ),
                        )
                        val publicKey = AdbWireProtocol.readPacket(it.inputStream, AdbWireProtocol.VERSION)
                        assertEquals(AdbWireProtocol.AUTH_PUBLIC_KEY, publicKey.arg0)
                        assertArrayEquals(identity.adbPublicKey, publicKey.payload)
                        AdbWireProtocol.writePacket(
                            it.outputStream,
                            AdbWireProtocol.Packet(
                                AdbWireProtocol.AUTH, AdbWireProtocol.AUTH_TOKEN, 0, token,
                            ),
                        )
                        verified.set(true)
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                listener.close()
                done.countDown()
            }
        }.start()
        val result = AdbTlsTransport(identity, certificate)
            .use { it.openClassicListener(InetAddress.getByName("127.0.0.1"), listener.localPort) }
        assertTrue(result is AdbTlsTransport.Result.AuthorizationRejected)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(failure.get())
        assertTrue(verified.get())
    }

    /** adbd ends the connection for a key it doesn't know. Its list says whether that is the reason. */
    @Test fun aKeyAdbdHasForgottenIsToldApartFromAnotherFailure() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val own = MessageDigest.getInstance("SHA-256").digest(identity.javaKeyPair.public.encoded)
            .joinToString("") { "%02X".format(it) }
        for ((listed, forgotten) in listOf(somebodyElses to true, adbKeyName(own) to false)) {
            val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val peer = Thread {
                try {
                    listener.accept().use { plain ->
                        AdbWireProtocol.readPacket(plain.getInputStream())
                        AdbWireProtocol.writePacket(
                            plain.getOutputStream(),
                            AdbWireProtocol.Packet(AdbWireProtocol.STLS, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0)),
                        )
                        AdbWireProtocol.readPacket(plain.getInputStream())
                        val tls = serverContext(identity, certificate, listed, refuseClient = true)
                            .socketFactory.createSocket(plain, "127.0.0.1", listener.localPort, false) as SSLSocket
                        tls.useClientMode = false
                        tls.needClientAuth = true
                        tls.startHandshake()
                    }
                } catch (_: Exception) {
                } finally {
                    listener.close()
                }
            }
            peer.start()
            val result = AdbTlsTransport(identity, certificate)
                .use { it.openClassicListener(InetAddress.getByName("127.0.0.1"), listener.localPort) }
            peer.join(5_000)
            // Whether the end of the connection reads as a TLS alert or as a reset depends on who is quicker.
            assertEquals("$result", forgotten, result === AdbTlsTransport.Result.AuthorizationRejected)
            assertFalse(result.openDispatched)
        }
    }

    /** Another app can listen on this device too. A command with secrets goes only to a peer that knows this app's key. */
    @Test fun aSecretIsSentOnlyToAPeerThatListsThisAppsKey() {
        val directory = temporary.newFolder()
        AdbIdentityProvider.clearCacheForTests()
        val identity = AdbIdentityProvider(directory).load().identity
        val certificate = AdbCertificateStore(directory).loadOrCreate(identity).certificate
        val own = MessageDigest.getInstance("SHA-256").digest(identity.javaKeyPair.public.encoded)
            .joinToString("") { "%02X".format(it) }
        for ((listed, plain, proven, sent) in listOf(
            Case(adbKeyName(own), plain = false, proven = true, sent = true),
            Case(somebodyElses, plain = false, proven = true, sent = false),
            Case(somebodyElses, plain = false, proven = false, sent = true),
            Case(somebodyElses, plain = true, proven = true, sent = false),
        )) {
            val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val received = AtomicReference<String>()
            val peer = Thread {
                try {
                    listener.accept().use { socket ->
                        AdbWireProtocol.readPacket(socket.getInputStream())
                        val stream = if (plain) socket else {
                            AdbWireProtocol.writePacket(
                                socket.getOutputStream(),
                                AdbWireProtocol.Packet(AdbWireProtocol.STLS, AdbWireProtocol.STLS_VERSION, 0, ByteArray(0)),
                            )
                            AdbWireProtocol.readPacket(socket.getInputStream())
                            (serverContext(identity, certificate, listed).socketFactory
                                .createSocket(socket, "127.0.0.1", listener.localPort, false) as SSLSocket).also {
                                it.useClientMode = false
                                it.needClientAuth = true
                                it.startHandshake()
                            }
                        }
                        AdbWireProtocol.writePacket(
                            stream.getOutputStream(),
                            AdbWireProtocol.Packet(
                                AdbWireProtocol.CNXN, AdbWireProtocol.VERSION, AdbWireProtocol.MAX_PAYLOAD, "device::\u0000".toByteArray(),
                            ),
                        )
                        val open = AdbWireProtocol.readPacket(stream.getInputStream(), AdbWireProtocol.VERSION)
                        received.set(String(open.payload))
                        for (command in listOf(AdbWireProtocol.OKAY, AdbWireProtocol.CLSE)) {
                            AdbWireProtocol.writePacket(
                                stream.getOutputStream(), AdbWireProtocol.Packet(command, 7, open.arg0, ByteArray(0)),
                            )
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    listener.close()
                }
            }
            peer.start()
            val result = AdbTlsTransport(identity, certificate).use {
                it.runShell(InetAddress.getByName("127.0.0.1"), listener.localPort, "echo token", proven) { false }
            }
            peer.join(5_000)
            val case = "listed=${listed.subjectX500Principal} plain=$plain proven=$proven"
            assertEquals(case, if (sent) "shell:echo token\u0000" else null, received.get())
            if (!sent) assertEquals(case, AdbTlsTransport.Result.TransportFailure(AdbTlsTransport.PEER_NOT_PROVEN), result)
        }
    }

    private data class Case(val listed: X509Certificate, val plain: Boolean, val proven: Boolean, val sent: Boolean)

    private fun serverContext(
        identity: AdbIdentityProvider.Identity,
        certificate: X509Certificate,
        listed: X509Certificate = somebodyElses,
        refuseClient: Boolean = false,
    ): SSLContext {
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null)
        store.setKeyEntry("server", identity.javaKeyPair.private, PASSWORD, arrayOf(certificate))
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, PASSWORD)
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(listed)
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                require(!chain.isNullOrEmpty())
                if (refuseClient) throw CertificateException("unknown key")
            }
        }
        return SSLContext.getInstance("TLSv1.3").apply {
            init(keys.keyManagers, arrayOf<TrustManager>(trust), null)
        }
    }

    companion object {
        private val PASSWORD = "test".toCharArray()

        /** adbd's request names the ADB keys it knows by fingerprint, where other servers name certificate issuers. */
        private fun adbKeyName(fingerprint: String): X509Certificate {
            val name = X500Name("O=AdbKey-0,CN=$fingerprint")
            val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            return JcaX509CertificateConverter().getCertificate(
                JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date(0), Date(4_102_444_800_000L), name, keys.public)
                    .build(JcaContentSignerBuilder("SHA256withRSA").build(keys.private)),
            )
        }

        private val somebodyElses: X509Certificate by lazy {
            adbKeyName("0A1B".repeat(16))
        }
    }
}
