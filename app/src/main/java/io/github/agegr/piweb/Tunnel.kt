package io.github.agegr.piweb

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.easytier.jni.EasyTierJNI
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

const val TAG = "PiWeb"

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Pictures.init(this)
        Computers.init(this)
        Updates.init(this)
        Tunnel.init(this)
    }
}

/**
 * A computer, as the code on its setup page says: phoneCode() in pi-web's
 * packaging/phone-access/network.mjs. `text` is that without the login code,
 * and with what the computer has said since (`updated`).
 * `gate` is the computer's port for this app, and `pin` its key (Gate.kt).
 */
class Pairing private constructor(val text: String, val id: String, val name: String, val port: Int, val pin: String, login: String?, private val gate: Int, private val network: String, private val flags: String) {
    /** The code's one-time login, gone once the computer has taken or refused it. */
    @Volatile var login = login
    val origin get() = "http://127.0.0.1:$port"

    /**
     * EasyTier's configuration, with the computer's gate at this phone's
     * 127.0.0.1:`forward`. The address in the network is one of 65,000, picked
     * here, which is faster than having EasyTier find a free one. `plain` is
     * without the computer's flags.
     */
    fun config(instance: String, forward: Int, address: String = newAddress(), plain: Boolean = false, quic: Boolean = true) =
        "instance_name = \"$instance\"\nipv4 = \"$address/16\"\n$network\n\n[[port_forward]]\nproto = \"tcp\"\nbind_addr = \"127.0.0.1:$forward\"\ndst_addr = \"$COMPUTER:$gate\"\n" +
            "\n[flags]\nno_tun = true\n${(if (plain) FLAGS else flags).let { if (quic) it else withoutQuic(it) }}\n"

    /** Whether a connection made for the other still leads to this computer. */
    fun sameWay(other: Pairing) = id == other.id && port == other.port && pin == other.pin && gate == other.gate && identity == other.identity
    private val identity = network.substringAfter("[network_identity]")

    /**
     * With what the computer says now, for the next connection: phoneSettings() in the same file.
     * Null when that is nothing new, or nothing this app can use.
     */
    fun updated(settings: String): Pairing? = try {
        val (new, old) = JSONObject(settings) to JSONObject(text)
        for (key in listOf("name", "nodes", "flags")) if (new.has(key)) old.put(key, new.get(key))
        parse(old.toString())?.takeIf { it.name != name || it.network != network || it.flags != flags }
    } catch (_: JSONException) { null }

    companion object {
        /** The code's version that this app reads: it goes up with a code that apps before could not use. */
        const val VERSION = 2

        /** Of any version's code; null for what is none of Pi Web's. */
        fun version(text: String): Int? = try { JSONObject(text).getInt("piweb") } catch (_: JSONException) { null }

        fun parse(text: String): Pairing? = try {
            val code = JSONObject(text)
            fun JSONObject.match(key: String, pattern: String) = getString(key).also { require(Regex(pattern).matches(it)) { key } }
            fun JSONObject.port(key: String) = getInt(key).also { require(it in 1024..65535) { key } }
            require(code.getInt("piweb") == VERSION)
            val login = if (code.has("login")) code.match("login", "[\\w-]{22}") else null
            code.remove("login")
            val nodes = code.getJSONArray("nodes").let { list -> List(list.length(), list::getString) }
            require(nodes.isNotEmpty() && nodes.all { Regex("([a-z]+://)?[a-z0-9.:\\[\\]-]+").matches(it) }) { "nodes" }
            val flags = code.optJSONObject("flags")?.let(::flags) ?: FLAGS
            Pairing(code.toString(), code.match("id", "[0-9a-f]{12}"), code.match("name", ".{1,80}"), code.port("port"), code.match("pin", "[\\w-]{22}"), login,
                code.port("gate"), config(code.match("network", "[\\w-]{1,64}"), code.match("key", "[\\w-]{16,64}"), nodes), flags)
        } catch (_: JSONException) { null } catch (_: IllegalArgumentException) { null }

        private const val QUIC = "enable_quic_proxy"
        /**
         * Until the computer says others. Over QUIC, since EasyTier's own TCP has
         * 16 KB on the way at most: about 1 Mbit/s for a connection at 110 ms. The
         * computer's side takes it as it is.
         */
        private const val FLAGS = "$QUIC = true"
        private fun withoutQuic(flags: String) = (flags.lines().filterNot { it.startsWith("$QUIC ") } + "$QUIC = false").joinToString("\n")
        /** No network interface and nothing unencrypted, whatever the computer says. */
        private val OWN_FLAGS = setOf("no_tun", "enable_encryption")

        /** The computer's flags, as lines of EasyTier's configuration. */
        private fun flags(given: JSONObject) = given.keys().asSequence().filter { it !in OWN_FLAGS }.sorted().joinToString("\n") { name ->
            require(Regex("[a-z][a-z0-9_]{0,63}").matches(name)) { "flags" }
            "$name = " + when (val value = given.get(name)) {
                is Boolean, is Int, is Long -> "$value"
                is String -> "\"$value\"".also { require(Regex("[\\w .:/*-]{0,200}").matches(value)) { name } }
                else -> throw IllegalArgumentException(name)
            }
        }

        fun newAddress() = "10.177.${Random.nextInt(170)}.${Random.nextInt(1, 255)}"

        /**
         * No network interface, and nothing open to others. A node without a scheme takes
         * both TCP and UDP: EasyTier keeps the two and uses the one that answers sooner.
         */
        private fun config(network: String, key: String, nodes: List<String>) = """
            hostname = "phone"
            dhcp = false
            listeners = []
            tcp_whitelist = ["0"]
            udp_whitelist = ["0"]
            peer = [${nodes.flatMap { if ("://" in it) listOf(it) else listOf("tcp://$it", "udp://$it") }.joinToString { "{ uri = \"$it\" }" }}]

            [network_identity]
            network_name = "$network"
            network_secret = "$key"
        """.trimIndent()

        /** COMPUTER_ADDRESS in the same file. */
        private const val COMPUTER = "10.177.170.1"
        /** The same, as EasyTier reports it. */
        const val COMPUTER_NUMBER = 0x0AB1AA01L
    }
}

/** What a connection is waiting for: a node, word of the computer, its answer. */
enum class Step {
    NODE, COMPUTER, ANSWER;

    companion object {
        /** From what EasyTier says of one network. */
        fun of(info: JSONObject?): Step {
            // Its connections, the ones to nodes included.
            return if (route(info) != null) ANSWER else if (info != null && info.toString().contains("\"conn_id\"")) COMPUTER else NODE
        }
    }
}

/**
 * How the computer is reached: directly, or through a server that relays. How long that takes is
 * `Line.ms()`: EasyTier's `path_latency` was 500 ms for a computer on the same desk.
 */
enum class Way {
    DIRECT, RELAYED;

    companion object {
        fun of(info: JSONObject?) = route(info)?.let { if (it.optInt("cost") == 1) DIRECT else RELAYED }
    }
}

/** The computer's, among what EasyTier knows of one network. */
private fun route(info: JSONObject?): JSONObject? {
    val routes = info?.optJSONArray("routes") ?: return null
    return (0 until routes.length()).map(routes::getJSONObject).find { it.optJSONObject("ipv4_addr")?.optJSONObject("address")?.optLong("addr") == Pairing.COMPUTER_NUMBER }
}

/** One EasyTier of its own, to one computer. Without `quic` it is slow on a distant line (`FLAGS`). */
private class Link(val pairing: Pairing, val quic: Boolean = true) {
    private val name = "pi-web-${count.incrementAndGet()}"
    /** This phone's in the network. */
    val address = Pairing.newAddress()
    val line: Line

    init {
        val forward = freePort()
        line = Line(forward, pairing.pin)
        try {
            EasyTierJNI.runNetworkInstance(pairing.config(name, forward, address, quic = quic))
        } catch (error: RuntimeException) {
            // A computer newer than this app may name a flag that its EasyTier has not.
            Log.w(TAG, "without the computer's flags", error)
            EasyTierJNI.runNetworkInstance(pairing.config(name, forward, address, plain = true, quic = quic))
        }
    }

    /** EasyTier takes 3 s for this, which nobody waits for. */
    fun end() = pool.execute {
        try { EasyTierJNI.deleteNetworkInstance(name) } catch (error: RuntimeException) { Log.w(TAG, "$name did not end", error) }
    }

    /** The computer's EasyTier: another after a restart, as with each change of its settings. */
    fun peer() = route(info())?.optLong("peer_id")
    /** The one that was asked for them. */
    @Volatile var asked: Long? = null

    /** How far it has come. */
    fun step() = Step.of(info())

    private var last: Way? = null

    fun way() = Way.of(info()).also {
        if (it != last) line.forgetTimes()
        last = it
    }

    private fun info() = try {
        JSONObject(EasyTierJNI.collectNetworkInfos(16) ?: "{}").getJSONObject("map").optJSONObject(name)
    } catch (_: Exception) { null }

    private companion object { val count = AtomicInteger() }
}

/**
 * EasyTier inside this process: no VPN, so other VPN apps stay connected. The
 * computers used last stay connected, so going back to one takes no time. It
 * runs while the process does; Android may freeze that in the background, so
 * coming back checks the connection and starts a new one next to it.
 */
object Tunnel {
    enum class Problem { NO_NODE, NO_COMPUTER, STRANGER }

    /** How many computers stay connected. */
    private const val KEPT = 3
    /** What an earlier connection gets to answer before a new one starts too. */
    private const val HEAD_START = 400L
    /**
     * When a second new one starts, without QUIC. The computer's EasyTier (2.7.2) takes new QUIC
     * connections one after the other: one whose phone went in the middle of the handshake, as
     * when the network changes, holds up all others for 30 to 60 s.
     */
    private const val SECOND = 2_000L
    /** How long the first one may take to get through after all. */
    private const val LATE = 120_000L
    /** What the page has under way over the slow one gets to end before that goes. */
    private const val LEAVE = 30_000L
    private const val PATIENCE = 30_000L

    private lateinit var app: Application
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var network: Network? = null
    @Volatile private var stale = false
    /** The network changed: whoever shows the page connects again at once. */
    var onNetworkChange: (() -> Unit)? = null
    /** The worker's own; the one used last is the last. */
    private val links = mutableListOf<Link>()
    /** The one the page uses. */
    @Volatile private var active: Link? = null
    /** By port: computers can have the same. */
    private val gates = mutableMapOf<Int, Gate>()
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
     * `reached` gets each step of a new connection, an earlier one should it fall back.
     */
    fun connect(pairing: Pairing, fresh: Boolean = false, reached: (Step) -> Unit = {}, done: (Problem?) -> Unit) {
        val mine = request.incrementAndGet()
        fun current() = mine == request.get()
        worker.execute {
            if (!current()) return@execute
            val start = SystemClock.elapsedRealtime()
            fun ms() = SystemClock.elapsedRealtime() - start
            if (stale) {
                stale = false
                end { true }
            }
            // One that works stays, also when the computer has named other nodes since.
            end { it.pairing.id == pairing.id && (fresh || !it.pairing.sameWay(pairing)) }
            // The last is the one in use; before it, one may still be on its way (`speedUp`).
            val old = links.findLast { it.pairing.id == pairing.id }

            // All of them try; the first that answers stays.
            val tries = mutableListOf<Link>()
            val answered = LinkedBlockingQueue<Link>()
            val over = AtomicBoolean()
            fun enter(link: Link) {
                tries += link
                pool.execute {
                    // A try made before the way there exists hangs, so the next does not wait for it.
                    while (!over.get() && current() && !link.line.stranger) {
                        pool.execute { if (link.line.answers(pairing.port, 5_000)) answered.put(link) }
                        Thread.sleep(if (ms() < 10_000) 400 else 1_000)
                    }
                }
            }
            old?.let(::enter)
            var next = if (old == null) 0 else HEAD_START
            var step = Step.NODE
            var look = 0L
            var winner: Link? = null
            var problem: Problem? = null
            while (winner == null && problem == null && current()) {
                val new = tries.filter { it !== old }
                if (new.isNotEmpty() && new.all { it.line.stranger }) problem = Problem.STRANGER
                else if (ms() >= PATIENCE) problem = if (tries.all { it.step() == Step.NODE }) Problem.NO_NODE else Problem.NO_COMPUTER
                else if (new.size < 2 && ms() >= next) {
                    next = ms() + SECOND
                    try {
                        enter(Link(pairing, quic = new.isEmpty()).also(links::add))
                    } catch (error: Exception) {
                        if (error !is RuntimeException && error !is IOException) throw error
                        Log.e(TAG, "the tunnel did not start", error)
                        problem = Problem.NO_NODE
                    }
                } else {
                    // Not the old one: it goes by what it knew before.
                    if (new.isNotEmpty() && ms() >= look) {
                        look = ms() + 200
                        val now = new.maxOf(Link::step)
                        if (now != step) {
                            step = now
                            Log.i(TAG, "$step after ${ms()} ms")
                            if (current()) reached(step)
                        }
                    }
                    winner = answered.poll(50, TimeUnit.MILLISECONDS)
                }
            }
            over.set(true)
            // Cancelled, the newest fast one goes on connecting, for when the user comes back.
            val stays = winner ?: if (problem == null) tries.findLast(Link::quic) else null
            if (winner != null) try {
                show(winner)
            } catch (error: IOException) {
                Log.e(TAG, "port ${pairing.port} is taken", error)
                problem = Problem.NO_NODE
            }
            // A slow one is for now: a fast one goes on trying, or starts, unless one does already.
            val slow = winner?.takeIf { problem == null && !it.quic }
            var fast = if (slow == null) null else tries.findLast(Link::quic)
            end { it in tries && it !== stays && it !== fast }
            if (slow != null && links.none { it.pairing.id == pairing.id && it.quic }) {
                fast = runCatching { Link(pairing).also(links::add) }.onFailure { Log.w(TAG, "no second tunnel", it) }.getOrNull()
                links.sortBy { it === slow }
            }
            while (links.size > KEPT) end { it === links[0] }
            if (problem != null) {
                Log.w(TAG, "$problem after ${ms()} ms")
                // At once would look as if nothing was tried.
                while (ms() < 3_000 && current()) Thread.sleep(50)
            } else if (winner != null) {
                Log.i(TAG, "connected in ${ms()} ms, ${if (winner === old) "still" else if (winner.quic) "new" else "new, without QUIC"}; ${links.size} kept")
                pairing.login?.let { signIn(pairing, it, winner.line) }
            }
            if (current()) done(problem)
            if (winner != null) pool.execute { ask(winner, pairing, mine) }
            if (slow != null && fast != null) pool.execute { speedUp(slow, fast) }
        }
    }

    /** The page goes over from the slow one to the fast one once that gets through. */
    private fun speedUp(slow: Link, fast: Link) {
        val start = SystemClock.elapsedRealtime()
        fun ms() = SystemClock.elapsedRealtime() - start
        var through = false
        while (!through && active === slow && ms() < LATE) {
            through = fast.line.answers(fast.pairing.port, 5_000)
            if (!through) Thread.sleep(1_000)
        }
        worker.execute {
            if (!through || active !== slow || fast !in links) return@execute end { it === fast && it !== active }
            Log.i(TAG, "over QUIC after ${ms()} ms more")
            show(fast, gently = true)
            pool.execute {
                Thread.sleep(LEAVE)
                worker.execute { end { it === slow && it !== active } }
            }
        }
    }

    /**
     * Tells the computer which phone this is and keeps what it says of itself, if that is
     * new. A computer before that existed has no answer, and nothing here is fatal.
     */
    private fun ask(link: Link, pairing: Pairing, mine: Int) {
        val peer = link.peer()
        if (peer != null && peer == link.asked) return
        val settings = try {
            link.line.post("settings", JSONObject().put("address", link.address).put("name", phoneName())) { if (responseCode == 200) inputStream.bufferedReader().readText() else null }
        } catch (error: IOException) {
            Log.w(TAG, "settings", error)
            return
        }
        val updated = settings?.let(pairing::updated)
        if (updated == null) {
            link.asked = peer
            return
        }
        // Between two connections, never under one that is being made: that one asks again.
        main.post {
            if (mine != request.get() || Computers.all.none { it === pairing }) return@post
            Log.i(TAG, "new settings from the computer")
            updated.login = pairing.login
            Computers.update(updated)
            link.asked = peer
        }
    }

    /** As its owner knows it. Only the computer is told, not the nodes. */
    private fun phoneName() = (Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL).trim().take(40)

    /** The page's port leads to this one from now on. */
    private fun show(link: Link, gently: Boolean = false) {
        links.remove(link)
        links.add(link)
        val gate = gates.getOrPut(link.pairing.port) { Gate(link.pairing.port) }
        for (other in gates.values - gate) other.lead(null)
        gate.lead(link.line, gently)
        active = link
    }

    private fun end(which: (Link) -> Boolean) {
        val ended = links.filter(which)
        links -= ended.toSet()
        ended.forEach(Link::end)
        if (active in ended) {
            active = null
            gates.values.forEach { it.lead(null) }
        }
    }

    /** Whether Pi Web still answers; patient, since a busy or slow line is no lost one. */
    fun check(pairing: Pairing, done: (Boolean) -> Unit) {
        val mine = request.get()
        val link = active
        pool.execute {
            val alive = link != null && link.pairing.id == pairing.id && (link.line.answers(pairing.port, 5_000) || link.line.answers(pairing.port, 5_000))
            if (mine == request.get()) done(alive)
            // EasyTier finds a computer that restarted by itself, often before anyone looks.
            if (alive && link != null) ask(link, pairing, mine)
        }
    }

    /** Calls back off the main thread: at once with the way, null while there is none, then with its ms too. */
    fun way(pairing: Pairing, done: (Way?, Int?) -> Unit) = pool.execute {
        val link = active?.takeIf { it.pairing.id == pairing.id }
        val way = link?.way()
        done(way, null)
        if (way != null) link.line.ms(pairing.port)?.let { done(way, it) }
    }

    fun cancel() { request.incrementAndGet() }

    /** Nothing of a computer that was removed stays connected. */
    fun remove(computer: Pairing) { worker.execute { end { it.pairing.id == computer.id } } }

    /** In the background one is enough. */
    fun keepOnly(computer: Pairing) { worker.execute { end { it.pairing.id != computer.id } } }

    fun stop() {
        cancel()
        worker.execute { end { true } }
    }

    /** Trades the code for a session. Without one the page asks for the password, so nothing here is fatal. */
    private fun signIn(pairing: Pairing, login: String, line: Line) {
        try {
            line.post("", JSONObject().put("code", login)) {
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
}
