package io.github.agegr.piweb

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import com.easytier.jni.EasyTierJNI
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

const val TAG = "PiWeb"

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Tunnel.init(this)
    }
}

/** The code's one-time login: where the computer takes it, inside the network. */
class Login(val port: Int, val code: String)

/** What the computer's setup page puts in its code: an EasyTier configuration for this phone. */
class Pairing(val config: String, val port: Int, val login: Login? = null) {
    val origin get() = "http://127.0.0.1:$port"

    companion object {
        /** Only the shape Pi Web writes: no network interface, one forward from this phone's 127.0.0.1. */
        fun parse(text: String): Pairing? {
            val whole = text.trim().replace("\r\n", "\n")
            val line = Regex("""(?m)^# pi-web-login = (\d{4,5}) ([\w-]{22})$""").find(whole)
            val login = line?.let { Login(it.groupValues[1].toInt(), it.groupValues[2]) }
            val config = if (line == null) whole else whole.removeRange(line.range).trim()
            val forwards = Regex("""(?m)^bind_addr = "127\.0\.0\.1:(\d{4,5})"$""").findAll(config).toList()
            if (config.length > 4096 || forwards.size != 1 || Regex("bind_addr").findAll(config).count() != 1) return null
            if (!Regex("(?m)^no_tun = true$").containsMatchIn(config) || !Regex("(?m)^listeners = \\[]$").containsMatchIn(config)) return null
            if (!Regex("""(?m)^network_secret = "\S{16,}"$""").containsMatchIn(config)) return null
            val port = forwards[0].groupValues[1].toInt()
            return if (port in 1024..65535) Pairing(config, port, login) else null
        }
    }
}

/**
 * EasyTier inside this process: no VPN, so other VPN apps stay connected. It
 * runs while the process does; Android may freeze that in the background, so
 * coming back checks the connection and starts a new one when it is dead.
 */
object Tunnel {
    enum class Problem { NO_NODE, NO_COMPUTER }

    /** COMPUTER_ADDRESS in pi-web's packaging/phone-access/network.mjs. */
    private const val COMPUTER = "10.177.170.1"
    private lateinit var app: Application
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var network: Network? = null
    @Volatile private var stale = false
    /** The network changed: whoever shows the page connects again at once. */
    var onNetworkChange: (() -> Unit)? = null
    private var running: String? = null
    private val request = AtomicInteger()

    val prefs get() = app.getSharedPreferences("pairing", Context.MODE_PRIVATE)!!

    var pairing: Pairing?
        get() = prefs.getString("config", null)?.let(Pairing::parse)
        set(value) = prefs.edit().putString("config", value?.config).apply()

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
            if (!fresh && !stale && running == pairing.config && answers(pairing, 2_500)) {
                Log.i(TAG, "still connected, checked in ${ms()} ms")
                if (current()) done(null)
                return@execute
            }
            stale = false
            try {
                start(pairing)
            } catch (error: RuntimeException) {
                Log.e(TAG, "EasyTier did not start", error)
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

    private fun start(pairing: Pairing) {
        EasyTierJNI.stopAllInstances()
        running = null
        // Only now does the sign-in's port need a way in; the next start is without.
        val signIn = pairing.login?.let { loginForward(it) }
        EasyTierJNI.runNetworkInstance(pairing.config + (signIn?.second ?: ""))
        running = pairing.config
        loginPort = signIn?.first
    }

    private var loginPort: Int? = null

    private fun loginForward(login: Login): Pair<Int, String> {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        return port to "\n\n[[port_forward]]\nproto = \"tcp\"\nbind_addr = \"127.0.0.1:$port\"\ndst_addr = \"$COMPUTER:${login.port}\"\n"
    }

    /** Trades the code for a session. Without one the page asks for the password, so nothing here is fatal. */
    private fun signIn(pairing: Pairing, login: Login) {
        val port = loginPort ?: return
        loginPort = null
        try {
            (URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection).run {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "POST"
                doOutput = true
                outputStream.use { it.write(JSONObject().put("code", login.code).toString().toByteArray()) }
                Log.i(TAG, "sign-in answered $responseCode")
                if (responseCode != 200) return
                val cookies = JSONObject(inputStream.bufferedReader().readText()).getJSONArray("cookies")
                CookieManager.getInstance().run {
                    for (index in 0 until cookies.length()) setCookie(pairing.origin, cookies.getString(index))
                    flush()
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
