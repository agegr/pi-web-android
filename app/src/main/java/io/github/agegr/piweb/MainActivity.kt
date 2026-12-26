package io.github.agegr.piweb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    /** The app's own screen, over the page; `redraw` builds it again in the other theme. */
    private var screen: View? = null
    private var redraw: (() -> Unit)? = null
    private var web: WebView? = null
    private var pageFailed = false
    private var files: ValueCallback<Array<Uri>>? = null

    private val scanner = registerForActivityResult(ScanContract()) { result -> result.contents?.let(::pair) }
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val clip = data?.clipData
        val uris = when {
            result.resultCode != Activity.RESULT_OK || data == null -> null
            clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> data.data?.let { arrayOf(it) }
        }
        files?.onReceiveValue(uris)
        files = null
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        root = FrameLayout(this)
        setContentView(root)
        // The page gets what the bars and the keyboard leave.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val page = web
                if (page != null && screen == null && page.canGoBack()) page.goBack() else moveTaskToBack(true)
            }
        })
        if (intent?.action == SETUP) scan()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == SETUP) scan()
    }

    override fun onStart() {
        super.onStart()
        val pairing = Tunnel.pairing
        if (pairing == null) showSetup() else connect(pairing)
        Tunnel.onNetworkChange = { runOnUiThread { Tunnel.pairing?.let { connect(it, again = screen != null) } } }
    }

    override fun onStop() {
        super.onStop()
        Tunnel.onNetworkChange = null
        root.removeCallbacks(watch)
        root.removeCallbacks(notice)
        Tunnel.cancel()
        // Android may end the process from here on; it writes cookies late by itself.
        CookieManager.getInstance().flush()
    }

    /** `again`: after a try that failed, so that a computer back on is found. */
    private fun connect(pairing: Pairing, fresh: Boolean = false, again: Boolean = false) {
        val since = SystemClock.elapsedRealtime()
        root.removeCallbacks(watch)
        // A page that is there stays in view, under a notice should it take longer.
        val overPage = web != null && !pageFailed && !fresh && screen == null
        if (overPage) root.postDelayed(notice, if (again) 0 else 1_500) else if (!again) showConnecting()
        Tunnel.connect(pairing, fresh) { problem -> whileStarted {
            if (problem == null) {
                Log.i(TAG, "usable after ${SystemClock.elapsedRealtime() - since} ms")
                // What the page asked for in the meantime hangs in the tunnel for
                // up to a minute. Ended, the page asks again at once.
                if (overPage && notice.shown) web?.evaluateJavascript("window.stop()", null)
                notice.hide()
                showPage(pairing)
                root.postDelayed(watch, WATCH_MS)
            } else {
                if (!overPage) showProblem(if (problem == Tunnel.Problem.NO_NODE) R.string.no_node else R.string.no_computer)
                connect(pairing, again = true)
            }
        } }
    }

    private fun whileStarted(action: () -> Unit) = runOnUiThread {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) action()
    }

    /** While the page is in view: notices a computer that went away. */
    private val watch = object : Runnable {
        override fun run() {
            val pairing = Tunnel.pairing ?: return
            Tunnel.check(pairing) { alive -> whileStarted {
                if (alive) root.postDelayed(this, WATCH_MS) else connect(pairing, again = true)
            } }
        }
    }

    /** The strip above the page that says it is cut off. */
    private inner class Notice : Runnable {
        private var view: View? = null
        val shown get() = view != null

        override fun run() {
            if (shown || screen != null) return
            val strip = label(R.string.reconnecting, 13f, R.color.accent_contrast).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(7), dp(16), dp(7))
                background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(getColor(R.color.accent)) }
                elevation = dp(4).toFloat()
            }
            view = strip
            root.addView(strip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(52) })
        }

        fun hide() {
            root.removeCallbacks(this)
            view?.let(root::removeView)
            view = null
        }
    }
    private val notice = Notice()

    // MARK: Pairing

    private fun scan() = scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
        .setOrientationLocked(false).setCaptureActivity(ScanActivity::class.java).setPrompt(getString(R.string.scan_prompt)))

    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        pair(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty())
    }

    private fun pair(text: String) {
        val pairing = Pairing.parse(text) ?: return Toast.makeText(this, R.string.bad_code, Toast.LENGTH_LONG).show()
        Tunnel.pairing = pairing
        web?.let { root.removeView(it); it.destroy() }
        web = null
        connect(pairing, fresh = true)
    }

    // MARK: The app's own screen

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** Laid out as Pi Web's sign-in page, which may come next in the same place. */
    private fun show(subtitle: Int, text: Int?, busy: Boolean, vararg actions: Pair<Int, () -> Unit>) {
        redraw = { show(subtitle, text, busy, *actions) }
        notice.hide()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.drawable.logo) }, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(14) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(R.string.app_name, 22f, R.color.text).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
                addView(label(subtitle, 13f, R.color.muted))
            })
        })
        column.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.accent))
            visibility = if (busy) View.VISIBLE else View.GONE
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(16)).apply { topMargin = dp(20) })
        if (text != null) column.addView(label(text, 15f, R.color.text).apply { setLineSpacing(0f, 1.3f) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })
        actions.forEachIndexed { index, (name, action) ->
            column.addView(button(name, primary = index == 0, action), LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(if (index == 0) 22 else 10) })
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isClickable = true
            setBackgroundColor(getColor(R.color.bg))
            addView(FrameLayout(context).apply {
                setPadding(dp(24), dp(24), dp(24), dp(24))
                val width = minOf(dp(360), resources.displayMetrics.widthPixels - dp(48))
                addView(column, FrameLayout.LayoutParams(width, WRAP_CONTENT, Gravity.CENTER))
            })
        }
        screen?.let(root::removeView)
        screen = scroll
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        paintBars(getColor(R.color.bg))
    }

    private fun hideScreen() {
        screen?.let(root::removeView)
        screen = null
        redraw = null
    }

    private fun label(text: Int, size: Float, color: Int) = TextView(this).apply {
        setText(text)
        textSize = size
        setTextColor(getColor(color))
    }

    private fun button(name: Int, primary: Boolean, action: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        isFocusable = true
        fun shape(color: Int) = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(getColor(color)) }
        val pressed = ColorUtils.setAlphaComponent(getColor(if (primary) R.color.accent_contrast else R.color.text), 40)
        background = RippleDrawable(ColorStateList.valueOf(pressed), shape(if (primary) R.color.accent else R.color.panel), null)
        if (name == R.string.scan) addView(ImageView(context).apply { setImageResource(R.drawable.ic_scan) }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
        addView(label(name, 15f, if (primary) R.color.accent_contrast else R.color.text).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        setOnClickListener { action() }
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        redraw?.invoke() ?: web?.let(::matchPage)
    }

    private fun showSetup() = show(R.string.connect, R.string.setup, false, R.string.scan to ::scan, R.string.paste to ::paste)

    private fun showConnecting() = show(R.string.connecting, null, true)

    private fun showProblem(text: Int) = show(R.string.failed, text, false,
        R.string.retry to { Tunnel.pairing?.let { connect(it, fresh = true) } ?: showSetup() }, R.string.other_computer to ::scan)

    /** The strips behind the system bars take the page's background. */
    private fun paintBars(color: Int) {
        root.setBackgroundColor(color)
        val light = ColorUtils.calculateLuminance(color) > 0.5
        WindowCompat.getInsetsController(window, root).run { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
    }

    // MARK: Pi Web

    @SuppressLint("SetJavaScriptEnabled")
    private fun showPage(pairing: Pairing) {
        val page = web ?: WebView(this).also { view ->
            web = view
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(true)
                allowFileAccess = false
                allowContentAccess = true
            }
            WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            view.webViewClient = Page(pairing)
            view.webChromeClient = Chrome(pairing)
            view.setDownloadListener { url, agent, disposition, _, _ -> download(url, agent, disposition) }
            view.setBackgroundColor(Color.TRANSPARENT)
            root.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            view.loadUrl(pairing.origin)
            return
        }
        if (pageFailed) {
            pageFailed = false
            page.reload()
            return
        }
        reveal(page)
    }

    private fun reveal(page: WebView) {
        hideScreen()
        page.requestFocus()
        matchPage(page)
    }

    private fun matchPage(view: WebView) = view.evaluateJavascript("getComputedStyle(document.body).backgroundColor") { value ->
        val parts = Regex("\\d+").findAll(value ?: "").map { it.value.toInt() }.toList()
        if (parts.size == 3 && screen == null) paintBars(Color.rgb(parts[0], parts[1], parts[2]))
    }

    private fun openOutside(uri: Uri) {
        if (uri.scheme in listOf("http", "https", "mailto")) runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }

    private inner class Page(private val pairing: Pairing) : WebViewClient() {
        /** Pi Web here, everything else in the phone's browser. */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame || request.url.toString().startsWith("${pairing.origin}/")) return false
            openOutside(request.url)
            return true
        }

        /** Until there is something to see, the connecting screen stays. */
        override fun onPageCommitVisible(view: WebView, url: String) {
            if (!pageFailed && screen != null) reveal(view)
        }

        override fun onPageFinished(view: WebView, url: String) {
            matchPage(view)
            view.postDelayed({ matchPage(view) }, 1_000)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            pageFailed = true
            connect(pairing, fresh = true)
        }

        /** Android took the page's memory in the background: load it again. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            root.removeView(view)
            view.destroy()
            web = null
            if (!isDestroyed) connect(pairing)
            return true
        }
    }

    private inner class Chrome(private val pairing: Pairing) : WebChromeClient() {
        /** window.open and target=_blank: Pi Web's own links stay here, others go to the browser. */
        override fun onCreateWindow(view: WebView, dialog: Boolean, gesture: Boolean, result: android.os.Message): Boolean {
            val probe = WebView(view.context)
            probe.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(from: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.toString().startsWith("${pairing.origin}/")) view.loadUrl(request.url.toString()) else openOutside(request.url)
                    from.post { from.destroy() }
                    return true
                }
            }
            (result.obj as WebView.WebViewTransport).webView = probe
            result.sendToTarget()
            return true
        }

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            files?.onReceiveValue(null)
            files = callback
            val intent = params.createIntent().putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
            return runCatching { picker.launch(intent) }.onFailure { files = null }.isSuccess
        }
    }

    /** Fetched here: the system's download manager has no way into the tunnel's port and no sign-in cookie. */
    private fun download(url: String, agent: String, disposition: String?) {
        if (!url.startsWith("http://127.0.0.1:")) return Toast.makeText(this, R.string.save_failed, Toast.LENGTH_LONG).show()
        val cookie = CookieManager.getInstance().getCookie(url)
        thread {
            val name = runCatching {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.setRequestProperty("Cookie", cookie)
                connection.setRequestProperty("User-Agent", agent)
                check(connection.responseCode == 200)
                // URLUtil.guessFileName() would turn notes.md into notes.bin.
                val name = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(disposition.orEmpty())?.let { Uri.decode(it.groupValues[1]) }
                    ?: Uri.parse(url).lastPathSegment ?: "download"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()) ?: "application/octet-stream")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val target = checkNotNull(contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                contentResolver.openOutputStream(target)!!.use { out -> connection.inputStream.use { it.copyTo(out) } }
                name
            }.onFailure { Log.w(TAG, "download", it) }.getOrNull()
            runOnUiThread { Toast.makeText(this, name?.let { getString(R.string.saved, it) } ?: getString(R.string.save_failed), Toast.LENGTH_LONG).show() }
        }
    }

    override fun onDestroy() {
        web?.destroy()
        super.onDestroy()
    }

    companion object {
        private const val WATCH_MS = 10_000L
        const val SETUP = "io.github.agegr.piweb.SETUP"
    }
}
