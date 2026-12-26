package org.webgpt.app

import android.net.Uri
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import java.util.Locale

/**
 * The JavaScript bridge, exposed to pages as `window.AndroidBridge`.
 *
 * Every call comes from web content, so every argument is untrusted and may be
 * null. Methods reject bad input instead of throwing.
 *
 * Fail-soft at the boundary too: a page can call in while its WebView or the
 * activity is being torn down, and the work a call posts to the UI thread can
 * land after that teardown. Posting and the posted work are both guarded, so
 * one late share, copy or download callback drops that request instead of
 * throwing out of the bridge or out of the UI thread. A chunk that cannot be
 * collected (memory pressure on a small phone) is reported as a rejected
 * transfer, the same word a refused piece gets, rather than crashing.
 *
 * Origin gate ([hostAllowed]): the bridge serves only pages on allowlisted hosts.
 * - Main WebView: allowed while its top-level URL is allowlisted. addJavascriptInterface
 *   does not tell the Java side which frame is calling, so this checks the top-level page only.
 * - Popup WebView: allowed while the popup's own top-level URL is allowlisted, or while
 *   it is a blank shell (null, about:, blob:). The site's share and export UI runs in
 *   blob: popups, which have no origin of their own and keep the trust they got from being
 *   opened by our page. Once the popup's top frame is seen on a foreign http(s) origin,
 *   [revokeTrust] ends that trust for good.
 * - A WebView never inherits trust from a different one.
 *
 * Sharing is not gated on purpose: the system share sheet is the consent screen, and a
 * gate would break sharing from the site's popup, whose URL is blob: or about:blank.
 */
internal class WebAppBridge(
    private val activity: MainActivity,
    private val hostWebView: WebView,
) {

    /**
     * Set only on popups. Redirect hops skip shouldOverrideUrlLoading but always fire
     * onPageStarted, so the popup's onPageStarted calls [revokeTrust] when it sees a
     * foreign origin.
     */
    @Volatile
    private var trustRevoked = false

    /** Called from the popup's onPageStarted once its top frame is on a foreign origin. */
    fun revokeTrust() {
        // Set the flag before anything that could throw, and do not read the
        // WebView back for the log line: a torn-down WebView throws on url,
        // and that must not keep the revocation from standing.
        trustRevoked = true
        debugLog("bridge trust revoked")
    }

    /**
     * Hands work to the UI thread, guarded at both ends. runOnUiThread runs
     * the block at once when already on that thread and posts it otherwise;
     * either way a throw is logged and dropped, never propagated to the page
     * or left to close the app over a late callback.
     */
    private fun postToUi(work: () -> Unit) {
        try {
            activity.runOnUiThread {
                try {
                    work()
                } catch (t: Throwable) {
                    Log.w(TAG, "bridge work dropped", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "bridge post dropped", t)
        }
    }

    private fun hostAllowed(): Boolean = try {
        val url = hostWebView.url
        when {
            trustRevoked -> {
                debugLog("bridge blocked: trust revoked")
                false
            }
            isAllowedPageUrl(url) -> true
            hostWebView !== activity.webViewOrNull && isBlankShellUrl(url) -> true
            else -> {
                debugLog("bridge blocked: $url")
                false
            }
        }
    } catch (t: Throwable) {
        false
    }

    /** Called by the page-ready watcher when the SPA has really rendered. */
    @JavascriptInterface
    fun pageReady() {
        // hostAllowed() reads WebView state, which belongs to the UI thread.
        postToUi {
            if (hostAllowed()) activity.loadingScreen.onDomReady()
        }
    }

    /** navigator.share({ text }) fallback: copies silently, the site shows its own "Copied!". */
    @JavascriptInterface
    fun copyToClipboard(text: String?) {
        if (text == null) return
        // hostAllowed() reads WebView state, so the check runs on the UI thread.
        postToUi { if (hostAllowed()) activity.copyText(text) }
    }

    /** navigator.share({ text, url }): opens the system share sheet. */
    @JavascriptInterface
    fun shareText(text: String?, url: String?) {
        debugLog("shareText invoked")
        postToUi { activity.shareText(text, url) }
    }

    /** navigator.share({ files }): shares one file, given as a data URL. */
    @JavascriptInterface
    fun shareFile(title: String?, dataUrl: String?, fileName: String?, mime: String?) {
        debugLog("shareFile invoked: $fileName")
        postToUi { activity.shareFile(title, dataUrl, fileName, mime) }
    }

    /** Blob-download callback: the in-page read finished and delivers a data URL. */
    @JavascriptInterface
    fun onBlobResult(dataUrl: String?) {
        if (dataUrl == null) return
        postToUi { if (hostAllowed()) activity.downloads.handleBlobResult(dataUrl) }
    }

    /** Blob-download callback: the in-page fetch or read failed. */
    @JavascriptInterface
    fun onBlobFailed() {
        // Gated because it changes shared download state. The gate runs on the UI thread.
        postToUi { if (hostAllowed()) activity.downloads.handleBlobFailed() }
    }

    /** Direct blob download from the anchor-click hook, while the blob URL is still alive. */
    @JavascriptInterface
    fun onBlobDownload(name: String?, dataUrl: String?) {
        if (name == null || dataUrl == null) return
        postToUi { if (hostAllowed()) activity.downloads.handleBlobDownload(name, dataUrl) }
    }

    /** One piece of a large export. The last piece assembles and saves the file. */
    @JavascriptInterface
    fun onBlobChunk(name: String?, mime: String?, index: Int, total: Int, data: String?) {
        // Pieces are collected on the JavaBridge thread: calls from one page arrive in order,
        // and BlobTransfers locks internally and caps count, size and idle time. A 100 MB export
        // would otherwise post hundreds of tasks to the UI thread. Only the finished payload
        // crosses to the UI thread, where the host gate runs once, before anything is saved.
        // A rejected transfer crosses too, so the user hears the download did not
        // finish instead of waiting for a file that is never coming; the gate
        // keeps a foreign page from raising that message.
        try {
            when (val result = activity.downloads.blobTransfers.append(name, index, total, data)) {
                is BlobTransfers.Result.Complete -> {
                    val dataUrl = "data:${safeMime(mime)};base64,${result.payload}"
                    val fileName = name.orEmpty()
                    postToUi {
                        if (hostAllowed()) activity.downloads.handleBlobDownload(fileName, dataUrl)
                    }
                }
                BlobTransfers.Result.Rejected -> postToUi {
                    if (hostAllowed()) activity.downloads.handleBlobTransferRejected()
                }
                BlobTransfers.Result.Pending -> Unit
            }
        } catch (t: Throwable) {
            // Collecting or assembling the pieces ran out of room or hit a
            // torn-down downloads owner. The transfer is over either way, so
            // give the same word a rejected piece gets instead of crashing
            // on the bridge thread; the host gate still applies.
            Log.w(TAG, "bridge chunk dropped", t)
            postToUi {
                if (hostAllowed()) activity.downloads.handleBlobTransferRejected()
            }
        }
    }

    /** Result of the file-drop injection: clears the manual fallback or prompts the user. */
    @JavascriptInterface
    fun onFileDropResult(ok: Boolean, detail: String?) {
        // Gated so an unserved frame cannot confirm or cancel the user's pending share.
        // The gate reads WebView state, so it runs on the UI thread, not the JavaBridge thread.
        postToUi { if (hostAllowed()) activity.share.handleFileDropResult(ok, detail) }
    }

    /** Page-side diagnostics. Logcat only, in experimental builds. Never a toast. */
    @JavascriptInterface
    fun debugLog(msg: String?) {
        if (!BuildConfig.EXPERIMENTAL) return
        try {
            Log.d(TAG, "bridge: $msg")
        } catch (t: Throwable) {
            // Diagnostics never take the bridge down with them.
        }
    }

    companion object {
        /** The name pages see: `window.AndroidBridge`. */
        const val NAME = "AndroidBridge"

        private const val TAG = SiteConfig.LOG_TAG
        private const val MAX_MIME_LENGTH = 64
        private val MIME_SHAPE = Regex("[\\w.+-]+/[\\w.+-]+")

        /**
         * The MIME type ends up inside a data URL, so it is reduced to a short safe
         * token. Anything else becomes a generic type.
         */
        private fun safeMime(mime: String?): String {
            // Length first: trim/lowercase copy the string, and the page
            // chooses how long it is. A real type with a little padding
            // still fits; anything longer is not a type worth keeping.
            if (mime == null || mime.length > MAX_MIME_LENGTH * 2) return FileNames.DEFAULT_MIME
            val m = mime.trim().lowercase(Locale.ROOT)
            return if (m.length <= MAX_MIME_LENGTH && MIME_SHAPE.matches(m)) m else FileNames.DEFAULT_MIME
        }

        private fun isAllowedPageUrl(url: String?): Boolean {
            if (url == null) return false
            return runCatching {
                val uri = Uri.parse(url)
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                (scheme == "https" || scheme == "http") && NavigationPolicy.isAllowedHost(uri.host)
            }.getOrDefault(false)
        }

        /**
         * A popup that has not navigated yet, or one of the blob:/about:blank windows the
         * site opens for share and export. data: URLs are not blank shells: the site never
         * uses them for this, and they run scripts under an opaque origin we have no reason
         * to serve.
         */
        private fun isBlankShellUrl(url: String?): Boolean {
            if (url.isNullOrEmpty()) return true
            return runCatching {
                when (Uri.parse(url).scheme?.lowercase(Locale.ROOT)) {
                    null, "about", "blob" -> true
                    else -> false
                }
            }.getOrDefault(false)
        }
    }
}
