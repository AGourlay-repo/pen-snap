package com.andrew.pensnap

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.andrew.pensnap.PdfProtocol.document
import com.andrew.pensnap.PdfProtocol.fixed
import com.andrew.pensnap.PdfProtocol.frame
import com.andrew.pensnap.PdfProtocol.status
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal
import org.json.JSONObject

internal class PdfHost(private val context: Context) {
    private val inbox = PdfInbox.get(context)
    private val manager = context.getSystemService(NsdManager::class.java)
    private val workers = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue())
    private val deadlines = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val connections = ConcurrentHashMap.newKeySet<SSLSocket>()
    private var registration: NsdManager.RegistrationListener? = null
    private var server: SSLServerSocket? = null
    private var stopped = false
    @Volatile private var fingerprint: ByteArray? = null

    fun pairingCode(): String? = fingerprint?.let { runCatching { inbox.newCode(it) }.getOrNull() }

    fun start() {
        Thread({
            runCatching {
                val identity = identity()
                val digest = PdfProtocol.digest(identity.certificate.encoded)
                val ssl = SSLContext.getInstance("TLS").apply { init(arrayOf(identity), null, null) }
                val listener = ssl.serverSocketFactory.createServerSocket(0) as SSLServerSocket
                listener.enabledProtocols = listener.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                listener.soTimeout = 0
                listener.use {
                    synchronized(this) {
                        if (stopped) return@Thread
                        server = listener
                        advertise(listener.localPort, digest)
                    }
                    while (!listener.isClosed) {
                        val client = listener.accept() as SSLSocket
                        connections.add(client)
                        try {
                            workers.execute {
                                val deadline = runCatching { deadlines.schedule({ close(client) }, 60, TimeUnit.SECONDS) }.getOrNull()
                                try { client.use { handle(it) } }
                                catch (_: Exception) { /* No request contents or credentials in logs. */ }
                                finally { deadline?.cancel(false); connections.remove(client) }
                            }
                        } catch (_: RejectedExecutionException) {
                            connections.remove(client)
                            close(client)
                        }
                    }
                }
            }
        }, "pinshot-pdf-listener").start()
    }

    @Synchronized fun stop() {
        stopped = true
        fingerprint = null
        registration?.let { runCatching { manager.unregisterService(it) } }
        registration = null
        runCatching { server?.close() }
        connections.forEach(::close)
        workers.shutdownNow()
        deadlines.shutdownNow()
    }

    private fun close(socket: Socket) { runCatching { socket.close() } }

    private fun advertise(port: Int, digest: ByteArray) {
        val name = "Pen Snap " + PdfProtocol.hex(digest.copyOf(10))
        val service = NsdServiceInfo().apply {
            serviceName = name
            serviceType = PdfProtocol.SERVICE
            setPort(port)
        }
        val callback = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                synchronized(this@PdfHost) { if (registration === this) fingerprint = null }
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            override fun onServiceRegistered(info: NsdServiceInfo) {
                synchronized(this@PdfHost) { if (!stopped && registration === this) fingerprint = digest }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                synchronized(this@PdfHost) { if (registration === this) fingerprint = null }
            }
        }
        registration = callback
        manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, callback)
    }

    private fun handle(socket: SSLSocket) {
        socket.soTimeout = 12_000
        socket.startHandshake()
        val input = DataInputStream(socket.inputStream.buffered())
        val output = DataOutputStream(socket.outputStream.buffered())
        val operation = PdfProtocol.readHeader(input)
        if (operation == 'P') {
            val token = inbox.redeem(input.fixed(10))
            output.status(if (token != null) PdfProtocol.OK else PdfProtocol.REJECTED)
            if (token != null) { output.write(token); output.flush() }
            return
        }
        if (operation !in "DFMA") return
        val authorization = input.fixed(32)
        if (!inbox.authenticates(authorization)) { output.status(PdfProtocol.REJECTED); return }
        output.status(PdfProtocol.OK)
        if (operation == 'D') {
            val meta = runCatching {
                PdfProtocol.Metadata.parse(JSONObject(String(input.frame(1_024), Charsets.UTF_8)))
            }.getOrNull()
            if (meta == null) { output.status(PdfProtocol.REJECTED); return }
            val state = inbox.begin(meta)
            output.status(state)
            if (state != PdfProtocol.OK) return
            val file = inbox.newUpload()
            try {
                val received = runCatching {
                    require(input.document(file, meta.bytes) == meta.sha256)
                    PdfInbox.validatePdf(file, meta)
                    inbox.receive(meta, file, authorization)
                }.getOrDefault(false)
                output.status(if (received) PdfProtocol.OK else PdfProtocol.REJECTED)
            } finally { file.delete() }
            return
        }
        val id = String(input.fixed(36), Charsets.US_ASCII)
        if (!PdfProtocol.validId(id)) { output.status(PdfProtocol.REJECTED); return }
        when (operation) {
            'F', 'M' -> {
                val (status, ink) = inbox.fetch(id, authorization, richSupported = operation == 'M')
                output.status(status)
                if (ink != null) output.frame(ink)
            }
            'A' -> output.status(inbox.acknowledge(id, authorization))
        }
    }

    private fun identity(): Identity {
        val alias = "pinshot-document-tls-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val params = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // Conscrypt passes a prehashed TLS transcript to NONEwithECDSA.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=Pen Snap PDF"))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(params)
                generateKeyPair()
            }
        }
        return Identity(alias, store.getKey(alias, null) as PrivateKey, store.getCertificate(alias) as X509Certificate)
    }

    private class Identity(private val alias: String, private val key: PrivateKey, val certificate: X509Certificate) : X509KeyManager {
        override fun getPrivateKey(name: String?) = key.takeIf { name == alias }
        override fun getCertificateChain(name: String?) = if (name == alias) arrayOf(certificate) else null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) =
            alias.takeIf { keyType == "EC" }
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
            if (keyType == "EC") arrayOf(alias) else null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
    }
}
