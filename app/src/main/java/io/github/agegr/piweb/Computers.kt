package io.github.agegr.piweb

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray

/** The computers this phone was set up for, the one used last first. */
object Computers {
    private lateinit var app: Application
    private val prefs get() = app.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    var all = emptyList<Pairing>()
        private set
    val current get() = all.firstOrNull()

    fun init(application: Application) {
        app = application
        all = JSONArray(prefs.getString("computers", "[]")).let { list -> List(list.length(), list::getString) }.mapNotNull(Pairing::parse)
    }

    fun use(computer: Pairing) = save(all.used(computer))

    fun remove(computer: Pairing) = save(all.filter { it.id != computer.id })

    private fun save(list: List<Pairing>) {
        all = list
        prefs.edit().putString("computers", JSONArray(list.map { it.text }).toString()).apply()
        // Behind the app's icon: the others, since the icon itself opens this one.
        app.getSystemService(ShortcutManager::class.java).run {
            dynamicShortcuts = list.drop(1).take(3).mapIndexed { rank, computer ->
                ShortcutInfo.Builder(app, computer.id).setShortLabel(computer.name).setRank(rank)
                    .setIcon(Icon.createWithResource(app, R.mipmap.ic_launcher))
                    .setIntent(Intent(MainActivity.OPEN, null, app, MainActivity::class.java).putExtra(MainActivity.COMPUTER, computer.id)).build()
            }
        }
    }

    // Every computer is 127.0.0.1 here, and cookies do not even tell ports
    // apart: each gets a WebView profile, with a session and storage of its own.
    // A WebView too old for that shares one, and asks for the password again.

    private val apart get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    private const val PROFILE = "computer-"

    fun setProfile(view: WebView, computer: Pairing) {
        if (apart) WebViewCompat.setProfile(view, PROFILE + computer.id)
    }

    fun cookies(computer: Pairing): CookieManager =
        if (apart) ProfileStore.getInstance().getOrCreateProfile(PROFILE + computer.id).cookieManager else CookieManager.getInstance()

    /** What removed computers left: a profile can only go before its first use in a process. */
    fun clean() {
        if (!apart) return
        val store = ProfileStore.getInstance()
        val kept = all.map { PROFILE + it.id } + Profile.DEFAULT_PROFILE_NAME
        for (name in store.allProfileNames - kept.toSet()) runCatching { store.deleteProfile(name) }
    }
}

/** With this one first. A code scanned again replaces what the phone had of that computer. */
fun List<Pairing>.used(computer: Pairing) = listOf(computer) + filter { it.id != computer.id }
