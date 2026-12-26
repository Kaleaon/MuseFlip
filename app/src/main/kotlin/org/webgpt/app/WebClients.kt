package org.webgpt.app

import android.content.DialogInterface
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.util.Log
import android.view.View
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.webgpt.app.webview.CrashTracker

/**
 * The WebChromeClient and WebViewClient of the main WebView. Popup WebViews get
 * their own clients from [PopupManager]; this class only serves the main one.
 */
internal class WebClients(private val activity: MainActivity) {

    private var offlineDialog: AlertDialog? = null

    /** The page-asked-to-close question, while it is up, so a page asking again cannot stack a second one. */
    private var closeDialog: AlertDialog? = null

    /**
     * The last page of the site (not a sign-in page) the main WebView showed, kept so a
     * dead renderer can reopen the chat the user had instead of the home page. Written
     * on the UI thread only.
     */
    private var lastSiteUrl: String? = null

    /** True from a recovery reload until a page finishes, so a page that keeps killing the renderer cannot loop. */
    private var recoveryReloadPending = false

    private fun rememberSiteUrl(url: String?) {
        if (url != null && NavigationPolicy.isLoginFinishedUrl(url)) lastSiteUrl = url
    }

    /** Dismisses the offline and page-close dialogs if either is up (the activity is being destroyed). */
    fun dismissOfflineDialog() {
        offlineDialog?.dismiss()
        offlineDialog = null
        closeDialog?.dismiss()
        closeDialog = null
    }

    /** Installs both clients on [webView] (the initial instance or the one rebuilt after a renderer crash). */
    fun attachTo(webView: WebView) {
        webView.webChromeClient = chromeClient()
        webView.webViewClient = viewClient()
    }

    private fun chromeClient() = object : WebChromeClient() {

        override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
            // The site's console can contain chat fragments, so release builds
            // must not mirror it into logcat.
            if (BuildConfig.EXPERIMENTAL) {
                Log.d(TAG, "${cm.message()} -- line ${cm.lineNumber()} of ${cm.sourceId()}")
            }
            return true
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            activity.loadingScreen.onPageProgress(newProgress.coerceIn(0, 100))
            // After the first load the top bar tracks the page on
            // screen; while a sign-in popup is up that page is the
            // popup, and the main page loading behind it (the login
            // refresh) must not drive the bar.
            if (!activity.popups.hasOpenPopup()) {
                activity.loadingScreen.onVisiblePageProgress(view, newProgress)
            }
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            activity.webPermissions.handle(request)
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            activity.webPermissions.cancelled(request)
        }

        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult) =
            showJsAlert(activity, message, result)

        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult) =
            showJsConfirm(activity, message, result)

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String,
            defaultValue: String,
            result: JsPromptResult,
        ) = showJsPrompt(activity, message, defaultValue, result)

        override fun onJsBeforeUnload(
            view: WebView,
            url: String,
            message: String,
            result: JsResult,
        ) = showJsBeforeUnload(activity, message, result)

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback?,
        ) {
            // MuseFlip holds no location permission and does not
            // share where the phone is. Answer no, remember the no
            // for this origin so the page cannot ask on every
            // load, and say so once instead of leaving a control
            // that silently does nothing.
            callback?.invoke(origin, false, true)
            val host = try {
                Uri.parse(origin).host
            } catch (_: Exception) {
                null
            }
            activity.longToast(R.string.location_unsupported, host ?: SiteConfig.HOME_HOST)
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean = activity.fileChooser.open(webView, filePathCallback, fileChooserParams)

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            // Routing happens in the popup's own shouldOverrideUrlLoading:
            // internal pages load in the popup, external hosts go to the browser.
            return activity.popups.create(resultMsg)
        }

        override fun onCloseWindow(window: WebView?) {
            // A popup closing itself is PopupManager's; the main
            // page asking to close its window had no handler, so
            // the default did nothing and a finished sign-in
            // callback (or any page that meant to hand back and
            // vanish) sat there dead with no word. Here that
            // window is the whole app, so ask instead of either
            // ignoring the page or closing over a draft.
            showPageCloseQuestion(window)
        }

        override fun onShowCustomView(
            view: View,
            callback: WebChromeClient.CustomViewCallback,
        ) {
            // HTML full screen (video): the activity hosts the
            // custom view; Back leaves it (see MainActivity).
            activity.webViewOrNull?.let { activity.showFullscreen(it, view, callback) }
                ?: callback.onCustomViewHidden()
        }

        override fun onHideCustomView() {
            activity.hideFullscreen(activity.webViewOrNull)
        }
    }

    private fun viewClient() = object : WebViewClient() {

        @Deprecated("Legacy callback for API < 24")
        @Suppress("OVERRIDE_DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            // Legacy callback (fires for all frames): URLs without a host
            // (blob:, data:) must load, or iframe apps break.
            return NavigationPolicy.decideFrame(url).apply(activity, url)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !request.isForMainFrame) {
                return NavigationPolicy.decideFrame(url).apply(activity, url)
            }
            val signInContext = NavigationPolicy.isSignInContextUrl(view.url)
            return NavigationPolicy.decideMainFrame(url, signInContext).apply(activity, url)
        }

        @Deprecated("Legacy callback for API < 23")
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onReceivedError(
            view: WebView,
            errorCode: Int,
            description: String?,
            failingUrl: String?,
        ) {
            // The legacy callback fires for the main frame only.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                activity.markPageLoading(view, false)
                showOfflineDialog()
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            // Main frame only, so a failed subresource of the SPA does not raise the dialog.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request.isForMainFrame) {
                activity.markPageLoading(view, false)
                showOfflineDialog()
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // Never proceed past a bad certificate: this page may be
            // about to take a sign-in. The default handler cancels
            // silently and leaves a blank page that still counts as
            // loading, with nothing to tell a wrong phone clock (the
            // usual cause on a keypad phone) from a hostile network.
            handler.cancel()
            val host = try {
                Uri.parse(error.url).host
            } catch (_: Exception) {
                null
            }
            val pageHost = try {
                Uri.parse(view.url).host
            } catch (_: Exception) {
                null
            }
            // This callback also fires for subresources: a bad
            // certificate on some embedded file is cancelled above
            // and stays quiet, so it cannot block the whole chat.
            // Only the page itself (or a first load with no page
            // yet) raises the dialog and clears the loading mark.
            if (pageHost != null && host != null && host != pageHost) return
            activity.markPageLoading(view, false)
            showLoadFailureDialog(
                R.string.ssl_title,
                activity.getString(R.string.ssl_message, host ?: SiteConfig.HOME_HOST),
            )
        }

        override fun onTooManyRedirects(view: WebView, cancelMsg: Message, continueMsg: Message) {
            // A redirect loop (a sign-in hop bouncing between hosts
            // is the usual cause) otherwise cancels silently and
            // leaves a blank page still counting as loading. Never
            // continue: the loop would just burn data. Retry goes
            // home, which breaks out of the loop.
            cancelMsg.sendToTarget()
            activity.markPageLoading(view, false)
            val host = try {
                Uri.parse(view.url).host
            } catch (_: Exception) {
                null
            }
            showLoadFailureDialog(
                R.string.redirect_title,
                activity.getString(R.string.redirect_message, host ?: SiteConfig.HOME_HOST),
            )
        }

        override fun onReceivedHttpAuthRequest(
            view: WebView,
            handler: HttpAuthHandler,
            host: String,
            realm: String,
        ) {
            // Muse sign-in is a page form / provider chain, never
            // an HTTP basic-auth prompt, so MuseFlip does not
            // collect a username and password for one: answering
            // an unexpected prompt is how credentials leak to the
            // wrong host. Cancel and say so instead of leaving a
            // bare 401 page with no explanation. A subresource on
            // another host stays quiet, like the certificate rule.
            handler.cancel()
            val pageHost = try {
                Uri.parse(view.url).host
            } catch (_: Exception) {
                null
            }
            if (pageHost != null && host != pageHost) return
            activity.longToast(R.string.http_auth_unsupported, host)
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            // No client certificate is installed for MuseFlip to
            // present, and picking one is not a keypad flow this
            // app offers. Cancel and say so instead of a silent
            // blank sign-in hop; another sign-in option is the way.
            request.cancel()
            val pageHost = try {
                Uri.parse(view.url).host
            } catch (_: Exception) {
                null
            }
            if (pageHost != null && request.host != pageHost) return
            activity.longToast(R.string.client_cert_unsupported, request.host)
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            // A main-frame 4xx/5xx still renders whatever the
            // server sent, which may be a bare error page with no
            // keypad way forward and nothing saying the load
            // failed. Name the host and code; the page stays on
            // screen, since it may explain itself. Subresources
            // stay quiet, like the certificate rule.
            if (!request.isForMainFrame || errorResponse.statusCode < 400) return
            val host = try {
                request.url.host
            } catch (_: Exception) {
                null
            }
            activity.longToast(
                R.string.http_error_message,
                host ?: SiteConfig.HOME_HOST,
                errorResponse.statusCode,
            )
        }

        override fun onSafeBrowsingHit(
            view: WebView,
            request: WebResourceRequest,
            threatType: Int,
            callback: SafeBrowsingResponse,
        ) {
            // Safe Browsing is on (configureWebView), but with no
            // handler the hit had no explained way back on a
            // keypad. Always back to safety, never proceed, and
            // say why the page vanished. A subresource hit is
            // turned back quietly so it cannot claim the chat
            // itself was blocked.
            callback.backToSafety(true)
            if (!request.isForMainFrame) return
            activity.markPageLoading(view, false)
            activity.longToast(R.string.safe_browsing_blocked)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
            activity.markPageLoading(view, false)
            val isMain = view === activity.webViewOrNull
            val reason = if (detail?.didCrash() == true) "CRASH" else "OOM_KILL"
            Log.e(TAG, "WebView renderer gone; recreating WebView (main=$isMain, reason=$reason)")
            if (isMain) {
                activity.initialLoadComplete = false
                // The overlay is not shown here. onPageStarted shows it after
                // 200 ms, so a reload from cache never flashes the loading screen.
                activity.recreateMainWebView()
                // Reopen the chat that was showing. If the recovery reload itself lost the
                // renderer before finishing, the page is the likely cause: go home instead.
                val target = lastSiteUrl.takeUnless { recoveryReloadPending } ?: SiteConfig.HOME_URL
                if (target == SiteConfig.HOME_URL) lastSiteUrl = null
                recoveryReloadPending = target != SiteConfig.HOME_URL
                activity.webView.loadSiteUrl(target)
            }
            // Popups have their own client in PopupManager.
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            activity.markPageLoading(view, true)
            rememberSiteUrl(url)
            // Only the initial load shows the overlay. SPA navigations fire
            // onPageStarted too and must not bring it back.
            val loadingScreen = activity.loadingScreen
            if (activity.initialLoadComplete || loadingScreen.overlay.visibility == android.view.View.VISIBLE) return
            // Delayed by 200 ms: a page that loads from cache within that
            // window never shows the loading screen.
            activity.webView.postDelayed({
                if (!activity.initialLoadComplete &&
                    loadingScreen.overlay.visibility != android.view.View.VISIBLE
                ) {
                    loadingScreen.show()
                }
            }, OVERLAY_SHOW_DELAY_MS)
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            // Back/Forward landed on a page reached by submitting a
            // form. Ask, starting on the safe answer, instead of the
            // default silent drop that leaves the page unloaded.
            showFormResubmission(activity, dontResend, resend)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            // The chat URL changes by history.pushState, which fires this and not onPageStarted.
            rememberSiteUrl(url)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            activity.markPageLoading(view, false)
            recoveryReloadPending = false
            // A finished load marks this launch as non-crashing.
            CrashTracker.reset()
            CookieManager.getInstance().flush()
            injectAllOverrides(view)
            activity.share.kickPendingSharePipelines()
            if (activity.initialLoadComplete) return
            // Fallback only. The primary signal is the DOM-ready watcher
            // (WebAppBridge.pageReady). This timer keeps the overlay from
            // getting stuck if the watcher never ran.
            activity.webView.postDelayed({
                if (!activity.initialLoadComplete) activity.loadingScreen.hideNow()
            }, OVERLAY_FALLBACK_HIDE_MS)
        }
    }

    /** onPageFinished fallback, and re-injection after SPA navigations. */
    private fun injectAllOverrides(view: WebView) {
        // A script that cannot be read is skipped, not thrown into the
        // page-finished callback; the other one still runs.
        PageScripts.pageOverrides(activity)?.let { view.evaluateJavascript(it, null) }
        // Fallback for WebViews without document-start script support.
        // Main WebView only: the watcher must never run in OAuth or share popups.
        if (view === activity.webViewOrNull) {
            PageScripts.pageReadyWatcher(activity)?.let { view.evaluateJavascript(it, null) }
        }
    }

    /**
     * The main page asked to close its window. Focus starts on
     * Stay here, Back and the right softkey stay too, and no
     * number key answers it: closing the app is the destructive
     * side, so it takes a deliberate move to Close app and
     * Center, like the clear and sign-out questions. A stale
     * WebView (rebuilt after a renderer crash) asking late is
     * ignored, a second ask while the question is up does not
     * stack another, and an ask from behind a sign-in popup is
     * only said aloud — a question over that popup would read
     * as part of signing in, and closing then would throw the
     * sign-in away with it.
     */
    private fun showPageCloseQuestion(window: WebView?) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (window != null && window !== activity.webViewOrNull) return
        if (closeDialog != null) return
        if (activity.popups.hasOpenPopup()) {
            activity.longToast(R.string.page_close_behind_popup)
            return
        }
        val host = try {
            Uri.parse(window?.url ?: activity.webViewOrNull?.url).host
        } catch (_: Exception) {
            null
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.page_close_title)
            .setMessage(
                activity.getString(
                    R.string.page_close_message,
                    host ?: SiteConfig.HOME_HOST,
                )
            )
            .setPositiveButton(R.string.page_close_close) { _, _ ->
                activity.finishAffinity()
            }
            .setNegativeButton(R.string.page_close_stay, null)
            .setOnDismissListener { closeDialog = null }
            .showOrNull()
            ?.cancelOnRightSoftkey()
        if (dialog == null) {
            // Cannot open: stay open, the safe answer, and say
            // so instead of leaving the page's ask unanswered.
            activity.longToast(R.string.page_close_dialog_failed)
            return
        }
        closeDialog = dialog
        dialog.focusNegativeButton()
    }

    /** Offline dialog with retry, shown for main-frame load failures. */
    private fun showOfflineDialog() = showLoadFailureDialog(
        R.string.offline_title,
        activity.getString(R.string.offline_message, SiteConfig.HOME_HOST),
    )

    /**
     * Non-cancelable load-failure dialog (offline / certificate):
     * 1 retries the home page, 2 closes the app, Retry holds D-pad
     * focus. Shared so the certificate dialog cannot drift from the
     * offline one the help text describes.
     */
    private fun showLoadFailureDialog(titleRes: Int, message: String) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || offlineDialog != null) return@runOnUiThread
            val loadingScreen = activity.loadingScreen
            // The overlay is hidden, so its infinite animators would
            // only tick under the dialog; hideForDialog also cancels
            // any fade so its end cannot hide the Retry overlay.
            loadingScreen.hideForDialog()
            // Showing can fail on a window that just went away.
            // That must not close the app over a page that already
            // failed to load, nor strand offlineDialog holding a
            // dialog that is not on screen (every later failure
            // would then stay silent): say so, leave the reference
            // clear, and the next failure can ask again.
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(titleRes)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton(R.string.offline_retry) { _, _ ->
                    offlineDialog = null
                    activity.initialLoadComplete = false
                    // The overlay was hidden while the dialog was up:
                    // show() restarts the logo, re-syncs the progress
                    // bar and cancels any stale fade.
                    loadingScreen.show()
                    activity.webView.loadSiteUrl(SiteConfig.HOME_URL)
                }
                .setNegativeButton(R.string.offline_close_app) { _, _ ->
                    offlineDialog = null
                    activity.finishAffinity()
                }
                .showOrNull()
            if (dialog == null) {
                activity.longToast(R.string.load_failure_dialog_failed)
                return@runOnUiThread
            }
            offlineDialog = dialog
                // 1 retries and 2 closes, matching the numbers in
                // the button labels. Right softkey must NOT cancel
                // here (see buttonsByNumber): this dialog is
                // non-cancelable, and cancel would strand the
                // offlineDialog reference with nothing on screen.
                .buttonsByNumber(
                    DialogInterface.BUTTON_POSITIVE,
                    DialogInterface.BUTTON_NEGATIVE,
                    rightSoftkeyCancels = false,
                )
                // Non-cancelable: Retry must hold D-pad focus or a keypad
                // user is stuck on this dialog.
                .also { it.focusPositiveButton() }
        }
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG
        const val OVERLAY_SHOW_DELAY_MS = 200L
        const val OVERLAY_FALLBACK_HIDE_MS = 3_500L
    }
}
