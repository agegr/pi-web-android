package io.github.agegr.piweb

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.easytier.jni.EasyTierJNI
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

const val TAG = "PiWeb"

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Pictures.init(this)
        Computers.init(this)
        Tunnel.init(this)
    }
}

/**
 * A computer, as the code on its setup page says: phoneCode() in pi-web's
 * packaging/phone-access/network.mjs. `text` is that without the login code.
 * `gate` is the computer's port for this app, and `pin` its key (Gate.kt).
 */
class Pairing private constructor(val text: String, val id: String, val name: String, val port: Int, val pin: String, login: String?, private val gate: Int, private val network: String) {
    /** The code's one-time login, gone once the computer has taken or refused it. */
    @Volatile var login = login
    val origin get() = "http://127.0.0.1:$port"

    /** EasyTier's configuration, with the computer's gate at this phone's 127.0.0.1:`forward`. */
    fun config(forward: Int) = "$network\n\n[[port_forward]]\nproto = \"tcp\"\nbind_addr = \"127.0.0.1:$forward\"\ndst_addr = \"$COMPUTER:$gate\"\n"

    companion object {
        fun parse(text: String): Pairing? = try {
            val code = JSONObject(text)
            fun JSONObject.match(key: String, pattern: String) = getString(key).also { require(Regex(pattern).matches(it)) { key } }
            fun JSONObject.port(key: String) = getInt(key).also { require(it in 1024..65535) { key } }
            require(code.getInt("piweb") == 2)
            val login = if (code.has("login")) code.match("login", "[\\w-]{22}") else null
            code.remove("login")
            val nodes = code.getJSONArray("nodes").let { list -> List(list.length(), list::getString) }
            require(nodes.isNotEmpty() && nodes.all { Regex("[a-z]+://[a-z0-9.:\\[\\]-]+").matches(it) }) { "nodes" }
            Pairing(code.toString(), code.match("id", "[0-9a-f]{12}"), code.match("name", ".{1,80}"), code.port("port"), code.match("pin", "[\\w-]{22}"), login,
                code.port("gate"), config(code.match("network", "[\\w-]{1,64}"), code.match("key", "[\\w-]{16,64}"), nodes))
        } catch (_: JSONException) { null } catch (_: IllegalArgumentException) { null }

        /** No network interface, and nothing open to others. */
        private fun config(network: String, key: String, nodes: List<String>) = """
            instance_name = "pi-web"
            hostname = "phone"
            dhcp = true
            listeners = []
            tcp_whitelist = ["0"]
            udp_whitelist = ["0"]
            peer = [${nodes.joinToString { "{ uri = \"$it\" }" }}]

            [network_identity]
            network_name = "$network"
            network_secret = "$key"

            [flags]
            no_tun = true
        """.trimIndent()

        /** COMPUTER_ADDRESS in the same file. */
        private const val COMPUTER = "10.177.170.1"
    }
}

/**
 * EasyTier inside this process: no VPN, so other VPN apps stay connected. It
 * runs while the process does; Android may freeze that in the background, so
 * coming back checks the connection and starts a new one when it is dead.
 */
object Tunnel {
    enum class Problem { NO_NODE, NO_COMPUTER, STRANGER }

    private lateinit var app: Application
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var network: Network? = null
    @Volatile private var stale = false
    /** The network changed: whoever shows the page connects again at once. */
    var onNetworkChange: (() -> Unit)? = null
    private var running: String? = null
    private var gate: Gate? = null
    private val request = AtomicInteger()

    /** Profiles belong to the main thread. */
    private val main = Handler(Looper.getMainLooper())

    fun init(application: Application) {
        app = application
        // Wi-Fi to mobile data and back: the sockets of the old network are gone.
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(next: Network) {
                val changed = network != null && network != next
                network = next
                if (changed) {
                    stale = true
                    onNetworkChange?.invoke()
                }
            }
        })
    }

    /**
     * Calls back off the main thread, with null once Pi Web answers. A later
     * call or `cancel()` takes over from this one, which then says nothing.
     */
    fun connect(pairing: Pairing, fresh: Boolean = false, done: (Problem?) -> Unit) {
        val mine = request.incrementAndGet()
        fun current() = mine == request.get()
        worker.execute {
            if (!current()) return@execute
            val start = SystemClock.elapsedRealtime()
            fun ms() = SystemClock.elapsedRealtime() - start
            if (!fresh && !stale && running == pairing.text && answers(pairing, 2_500)) {
                Log.i(TAG, "still connected, checked in ${ms()} ms")
                if (current()) done(null)
                return@execute
            }
            stale = false
            try {
                start(pairing)
            } catch (error: Exception) {
                if (error !is RuntimeException && error !is IOException) throw error
                Log.e(TAG, "the tunnel did not start", error)
                Thread.sleep(3_000)
                if (current()) done(Problem.NO_NODE)
                return@execute
            }
            // A try made before the way there exists hangs, so the first ones are short.
            var patience = 700
            while (ms() < 30_000 && current()) {
                if (answers(pairing, patience)) {
                    Log.i(TAG, "connected in ${ms()} ms")
                    pairing.login?.let { signIn(pairing, it) }
                    if (current()) done(null)
                    return@execute
                }
                if (gate?.stranger == true) {
                    Log.w(TAG, "another device answered in ${ms()} ms")
                    Thread.sleep(3_000)
                    if (current()) done(Problem.STRANGER)
                    return@execute
                }
                patience = (patience * 5 / 4).coerceAtMost(5_000)
                Thread.sleep(100)
            }
            if (!current()) return@execute
            Log.w(TAG, "no answer in ${ms()} ms")
            done(if (peers() == 0) Problem.NO_NODE else Problem.NO_COMPUTER)
        }
    }

    /** Whether Pi Web still answers; patient, since a busy or slow line is no lost one. */
    fun check(pairing: Pairing, done: (Boolean) -> Unit) {
        val mine = request.get()
        worker.execute {
            val alive = mine == request.get() && (answers(pairing, 5_000) || answers(pairing, 5_000))
            if (mine == request.get()) done(alive)
        }
    }

    fun cancel() { request.incrementAndGet() }

    /** For a computer that was removed: nothing of it stays connected. */
    fun stop() {
        cancel()
        worker.execute { end() }
    }

    private fun end() {
        gate?.close()
        gate = null
        EasyTierJNI.stopAllInstances()
        running = null
    }

    private fun start(pairing: Pairing) {
        end()
        val forward = Gate.freePort()
        gate = Gate(pairing.port, forward, pairing.pin)
        EasyTierJNI.runNetworkInstance(pairing.config(forward))
        running = pairing.text
    }

    /** Trades the code for a session. Without one the page asks for the password, so nothing here is fatal. */
    private fun signIn(pairing: Pairing, login: String) {
        try {
            (gate ?: return).connection().run {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "POST"
                doOutput = true
                outputStream.use { it.write(JSONObject().put("code", login).toString().toByteArray()) }
                Log.i(TAG, "sign-in answered $responseCode")
                if (responseCode in listOf(200, 401)) pairing.login = null
                if (responseCode != 200) return
                val cookies = JSONObject(inputStream.bufferedReader().readText()).getJSONArray("cookies")
                main.post {
                    Computers.cookies(pairing).run {
                        for (index in 0 until cookies.length()) setCookie(pairing.origin, cookies.getString(index))
                        flush()
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "sign-in", error)
        }
    }

    private fun answers(pairing: Pairing, timeout: Int) = try {
        (URL("${pairing.origin}/login").openConnection() as HttpURLConnection).run {
            connectTimeout = timeout
            readTimeout = timeout
            instanceFollowRedirects = false
            try { responseCode in 200..399 } finally { disconnect() }
        }
    } catch (_: Exception) { false }

    /** How many others this phone has a connection to, the nodes included. */
    private fun peers() = try {
        JSONObject(EasyTierJNI.collectNetworkInfos(4) ?: "{}").toString().let { Regex("\"conn_id\"").findAll(it).count() }
    } catch (_: Exception) { 0 }
}
