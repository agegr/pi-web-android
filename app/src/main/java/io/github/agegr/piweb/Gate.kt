package io.github.agegr.piweb

import android.annotation.SuppressLint
import android.util.Log
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** What the code says of the computer's key: gatePin() in pi-web's packaging/phone-access/gate.mjs. */
fun pin(key: PublicKey): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encoded).copyOf(16))

/**
 * Pi Web at this phone's own 127.0.0.1:`port`. What arrives there goes on over
 * TLS through EasyTier's forward, and only to the computer that has the key of
 * the scanned code: any device with the network's key can take the computer's
 * address, and must not get the session or show a page of its own.
 */
class Gate(port: Int, private val forward: Int, private val pin: String) : Closeable {
    /** Another device answered in the computer's place. */
    @Volatile var stranger = false
        private set
    private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val server = ServerSocket()

    @SuppressLint("CustomX509TrustManager")
    private val tls = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                // The handshake proves that the other side has the key itself.
                if (pin(chain[0].publicKey) == pin) return
                stranger = true
                throw CertificateException("not the computer of the code")
            }
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }), null)
    }.socketFactory

    init {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(LOCAL, port), 50)
        } catch (error: IOException) {
            server.close()
            throw error
        }
        pool.execute {
            try {
                while (true) server.accept().let { page -> pool.execute { carry(page) } }
            } catch (_: IOException) { }  // Closed.
        }
    }

    private fun carry(page: Socket) {
        var computer: Socket? = null
        try {
            open += page
            page.tcpNoDelay = true
            // EasyTier takes the connection at once, also without a way to the computer.
            val line = Socket(LOCAL, forward).also { computer = it; open += it }
            line.tcpNoDelay = true
            line.soTimeout = HANDSHAKE_MS
            val secure = tls.createSocket(line, "pi-web", forward, true) as SSLSocket
            open -= line
            computer = secure
            open += secure
            secure.sslParameters = secure.sslParameters.apply { applicationProtocols = arrayOf("pi-web") }
            secure.startHandshake()
            secure.soTimeout = 0
            if (server.isClosed) return
            pool.execute {
                copy(page, secure)
                close(page, secure)
            }
            copy(secure, page)
        } catch (error: IOException) {
            if (!server.isClosed) Log.d(TAG, "gate: ${error.message}")
        } finally {
            close(page, computer)
        }
    }

    private fun copy(from: Socket, to: Socket) {
        try {
            val buffer = ByteArray(16 * 1024)
            val (input, output) = from.getInputStream() to to.getOutputStream()
            while (true) {
                val size = input.read(buffer)
                if (size < 0) return
                output.write(buffer, 0, size)
            }
        } catch (_: IOException) { }  // Either end left.
    }

    private fun close(vararg sockets: Socket?) = sockets.filterNotNull().forEach {
        open -= it
        try { it.close() } catch (_: IOException) { }
    }

    /** To the computer's own answers, not Pi Web's: the sign-in. */
    fun connection(): HttpsURLConnection = (URL("https://127.0.0.1:$forward/").openConnection() as HttpsURLConnection).apply {
        sslSocketFactory = tls
        // The key says who it is; the name in the certificate says nothing.
        setHostnameVerifier { _, _ -> true }
    }

    override fun close() {
        try { server.close() } catch (_: IOException) { }
        close(*open.toTypedArray())
    }

    companion object {
        private const val HANDSHAKE_MS = 10_000
        private val LOCAL: InetAddress = InetAddress.getByName("127.0.0.1")
        private val pool = Executors.newCachedThreadPool()

        fun freePort() = ServerSocket(0, 1, LOCAL).use { it.localPort }
    }
}
