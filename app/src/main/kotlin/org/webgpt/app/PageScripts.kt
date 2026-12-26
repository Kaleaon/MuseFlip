package org.webgpt.app

import android.content.Context
import android.util.Log
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import org.webgpt.app.webview.WebViewUtil

/**
 * The JavaScript the app injects into the site. The sources live in
 * assets/js so they can be edited and diffed as JavaScript instead of as
 * escaped Kotlin strings.
 */
internal object PageScripts {

    private const val TAG = SiteConfig.LOG_TAG

    /** Patches clipboard, share, blob downloads and window.open for the WebView. */
    private const val PAGE_OVERRIDES = "js/page_overrides.js"

    /** Reports to the app when the site's composer has really rendered. */
    private const val PAGE_READY_WATCHER = "js/page_ready_watcher.js"

    /** Stops the site from focusing the composer (and opening the keyboard) by itself. */
    private const val FOCUS_GUARD = "js/focus_guard.js"

    private val cache = HashMap<String, String>()

    /** Largest helper source accepted; the shipped ones are far below this. */
    private const val MAX_SCRIPT_CHARS = 1_000_000

    /**
     * One script's source, or null when it cannot be read.
     *
     * These run from page-finished callbacks, so a read failure (a damaged
     * install, a missing asset in a bad build) must not throw into them:
     * in a sign-in popup the throw would also skip the login-finished
     * handling below it. A failure is not cached, so the next page retries
     * instead of the helper staying dead for the whole process. An empty
     * asset counts as a failure: registering or evaluating nothing would
     * look installed while doing nothing.
     */
    @Synchronized
    private fun load(context: Context, path: String): String? {
        cache[path]?.let { return it }
        // Bounded read: a damaged install must not hand back an
        // endless asset to hold in memory on a low-end phone. An
        // oversized helper counts as unreadable, like a missing one.
        val text = try {
            context.applicationContext.assets.open(path).bufferedReader().use { reader ->
                val out = StringBuilder()
                val chunk = CharArray(8192)
                while (true) {
                    val read = reader.read(chunk)
                    if (read < 0) break
                    if (out.length + read > MAX_SCRIPT_CHARS) return null
                    out.append(chunk, 0, read)
                }
                out.toString()
            }
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "page script unreadable: $path", t) }
            return null
        }
        if (text.isBlank()) {
            runCatching { Log.e(TAG, "page script empty: $path") }
            return null
        }
        cache[path] = text
        return text
    }

    fun pageOverrides(context: Context): String? = load(context, PAGE_OVERRIDES)

    fun pageReadyWatcher(context: Context): String? = load(context, PAGE_READY_WATCHER)

    fun focusGuard(context: Context): String? = load(context, FOCUS_GUARD)

    /**
     * Registers the scripts to run at document start in every frame (main frame
     * and iframes) before any site script, on every navigation. This matters
     * for the site's export and share features, which run inside iframes:
     * evaluateJavascript at page finish only reaches the main frame.
     *
     * The order is significant. The ready watcher's fallback reads
     * window.__webgptLoad, which the overrides script installs, and document
     * start scripts run in registration order.
     */
    fun installAtDocumentStart(webView: WebView, mainWindow: Boolean = true) {
        // The support check and the context read sit outside the
        // per-script guards below; either failing means no document-
        // start helpers this time, not a throw into page setup. The
        // page-finished evaluate path still runs.
        if (!runCatching { WebViewUtil.isSupported() }.getOrDefault(false)) return
        val context = runCatching { webView.context }.getOrNull() ?: return
        // Each script stands alone: one unreadable asset, or one refused
        // registration, must not keep the rest off the page. The order of
        // the ones that do register stays as listed.
        val scripts = mutableListOf(pageOverrides(context))
        if (mainWindow) {
            scripts += pageReadyWatcher(context)
            scripts += focusGuard(context)
        }
        val everywhere = setOf("*")
        for (script in scripts) {
            if (script == null) continue
            try {
                WebViewCompat.addDocumentStartJavaScript(webView, script, everywhere)
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "addDocumentStartJavaScript failed", t) }
            }
        }
    }
}
