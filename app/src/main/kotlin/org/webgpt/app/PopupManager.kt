package org.webgpt.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.Locale

/**
 * Owns the extra WebViews the site opens with window.open(): the Meta / Google
 * sign-in chain, the share and export menus, and links that turn out to belong
 * in the system browser.
 *
 * A popup is created detached and attached to the layout only when it is known
 * to render something in-app. Attaching it at creation time flashed a fullscreen
 * frame between the tap and the browser opening for every external link.
 */
internal class PopupManager(private val activity: MainActivity) {

    private val views = mutableListOf<WebView>()

    /** Per-popup sign-in progress. */
    private class PopupState {
        /** True once the popup has been on the sign-in chain and the main WebView still needs a refresh. */
        var loginChain = false
    }

    /**
     * Builds the popup WebView for [resultMsg] (from onCreateWindow) and hands it to the
     * WebView transport. Returns the value for onCreateWindow.
     */
    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    fun create(resultMsg: Message): Boolean {
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        val mainView = activity.webViewOrNull ?: return false

        val popup = WebView(activity)
        popup.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        // Pages repaint over this right away. It only removes the white flash in dark mode.
        activity.applyWebViewBackground(popup)
        // Keypad phones have no touch: the popup must be able to take Android
        // focus so hardware keys and the IME bind to it once it is on screen
        // (attachOnce requests the focus). The main WebView is configured the
        // same way in MainActivity.configureWebView.
        popup.isFocusable = true
        popup.isFocusableInTouchMode = true
        // No Android blue focus surround alongside the orange keypad
        // highlight (Joe, Dec 24, 2026); same as the main WebView.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            popup.setDefaultFocusHighlightEnabled(false)
        }
        // Same remembered Scroll bars choice as the main page
        // (see ScrollBars), so a sign-in popup does not keep
        // a bar the reader turned off, or lose one they kept.
        ScrollBars.applyTo(activity, popup)
        // Same remembered Edge glow choice as the main page
        // (see EdgeGlow), so a sign-in popup does not keep a
        // glow the reader turned off, or lose one they kept.
        EdgeGlow.applyTo(activity, popup)

        popup.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            userAgentString = mainView.settings.userAgentString
            cacheMode = WebSettings.LOAD_DEFAULT
            // Same keypad zoom as the main view: menu Zoom in/out drives
            // zoomIn()/zoomOut(), which need support enabled; no on-screen
            // zoom controls (nothing to tap them with).
            builtInZoomControls = true
            setSupportZoom(true)
            displayZoomControls = false
            // Same remembered text size as the main page, so a sign-in
            // popup does not shrink back to the page's own size.
            textZoom = TextSize.current(activity)
            // Same remembered Images choice as the main page, so a
            // sign-in popup does not fetch images the user turned off.
            loadsImagesAutomatically = PageImages.isEnabled(activity)
            // Same remembered Dark pages choice as the main page, so
            // a sign-in popup is not the one bright page at night.
            DarkPages.applyTo(activity, this)
            allowFileAccess = false
            allowContentAccess = false
            // Same security posture as the main page (see
            // MainActivity.configureWebView): a sign-in popup is the
            // most sensitive page in the app, so it must not be the
            // one place http:// subresources are let into an HTTPS
            // page, or the one view without Safe Browsing. These were
            // missing here while the main view had them.
            blockNetworkImage = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            // Same remembered Fit page to width choice as the main
            // page (see FitWidth), so a sign-in popup lays out the
            // same way as the page that opened it.
            FitWidth.applyTo(activity, this)
            // Same remembered Autoplay media choice as the main
            // page (see AutoplayMedia), so media in a popup
            // follows the same rule as media behind it.
            AutoplayMedia.applyTo(activity, this)
            // Same remembered Pop-up windows choice as the main
            // page (see PopupWindows), so a window opened from
            // a popup follows the same rule as one behind it.
            PopupWindows.applyTo(activity, this)
        }

        // Third-party cookies stay enabled here: the Muse sign-in redirect
        // chain (meta.com / facebook.com / accounts.google.com) needs them.
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(popup, true)
        }

        // Kept so the bridge's trust can be revoked when the popup lands on a foreign origin.
        val bridge = WebAppBridge(activity, popup)
        popup.addJavascriptInterface(bridge, "AndroidBridge")

        // Same document-start overrides as the main WebView: popup frames (sign-in,
        // share menus) need the blob and share hooks too. The ready watcher stays
        // out of popups.
        PageScripts.installAtDocumentStart(popup, mainWindow = false)

        val state = PopupState()
        popup.webViewClient = popupWebViewClient(popup, bridge, state)
        popup.webChromeClient = popupChromeClient(popup, state)
        // Same download handling as the main page: without a listener
        // a download started in a popup (an export or attachment the
        // site opened with window.open) was silently dropped, even
        // though the popup already carries the blob/share bridge.
        activity.downloads.attachTo(popup)

        views.add(popup)
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    /**
     * Closes the newest popup that is on screen. Returns false if there is none.
     * A popup that has not been attached yet (or never will be) is invisible, so Back
     * must not spend a press on it.
     */
    fun closeTop(): Boolean {
        val top = views.lastOrNull { it.parent != null } ?: return false
        remove(top)
        return true
    }

    /** True if a popup is on screen (same test [closeTop] uses). */
    fun hasOpenPopup(): Boolean = views.any { it.parent != null }

    /**
     * The popup currently on screen, if any. The keypad layer drives this
     * view instead of the main one while it is up: sign-in happens in a
     * popup, and D-pad highlight / Center / typing must land on the visible
     * page, not the hidden main page behind it.
     */
    fun topPopup(): WebView? = views.lastOrNull { it.parent != null }

    /** Applies a new menu text size to every popup already open. */
    fun applyTextZoom(percent: Int) {
        for (popup in views.toList()) {
            popup.settings.textZoom = percent
        }
    }

    /**
     * Applies a Desktop site toggle to every popup already created, so a
     * sign-in popup opened afterwards (it copies the main view's agent)
     * and one still around present the same browser as the main page.
     */
    fun applyUserAgent(userAgent: String) {
        for (popup in views.toList()) {
            popup.settings.userAgentString = userAgent
        }
    }

    /**
     * Applies an Images on/off toggle to every popup already created.
     * Turning images back on loads the ones a popup page deferred, with
     * no reload, so a half-finished sign-in keeps what was typed.
     */
    fun applyPageImages(enabled: Boolean) {
        for (popup in views.toList()) {
            popup.settings.loadsImagesAutomatically = enabled
        }
    }

    /**
     * Applies a Dark pages toggle to every popup already created,
     * so a sign-in popup darkens (or brightens) with the main page
     * instead of keeping the colours it opened with.
     */
    fun applyDarkPages() {
        for (popup in views.toList()) {
            DarkPages.applyTo(activity, popup.settings)
        }
    }

    /**
     * Applies a Fit page to width toggle to every popup already
     * created, so a sign-in popup opened afterwards and one still
     * around lay out the same way as the main page. A popup page
     * already loaded keeps its layout until it reloads.
     */
    fun applyFitWidth() {
        for (popup in views.toList()) {
            FitWidth.applyTo(activity, popup.settings)
        }
    }

    /**
     * Applies an Autoplay media toggle to every popup already
     * created, so a sign-in popup opened afterwards and one still
     * around follow the same media rule as the main page. Media
     * already playing in a popup keeps playing until paused.
     */
    fun applyAutoplayMedia() {
        for (popup in views.toList()) {
            AutoplayMedia.applyTo(activity, popup.settings)
        }
    }

    /**
     * Applies a Pop-up windows toggle to every popup already
     * created, so a sign-in popup opened afterwards and one
     * still around follow the same window rule as the main
     * page. A popup already open stays open until closed.
     */
    fun applyPopupWindows() {
        for (popup in views.toList()) {
            PopupWindows.applyTo(activity, popup.settings)
        }
    }

    /**
     * Applies a Scroll bars toggle to every popup already
     * created, so a sign-in popup opened afterwards and one
     * still around show (or hide) the bar the same way as
     * the main page. It takes hold at once, with no reload.
     */
    fun applyScrollBars() {
        for (popup in views.toList()) {
            ScrollBars.applyTo(activity, popup)
        }
    }

    /**
     * Applies an Edge glow toggle to every popup already
     * created, so a sign-in popup opened afterwards and one
     * still around light (or still) the edge the same way
     * as the main page. It takes hold at once, no reload.
     */
    fun applyEdgeGlow() {
        for (popup in views.toList()) {
            EdgeGlow.applyTo(activity, popup)
        }
    }

    fun pauseAll() {
        for (popup in views.toList()) {
            try {
                popup.onPause()
            } catch (_: Throwable) {
            }
        }
    }

    fun resumeAll() {
        for (popup in views.toList()) {
            try {
                popup.onResume()
            } catch (_: Throwable) {
            }
        }
    }

    /** For onDestroy: the activity is going away, so destroy inline. */
    fun destroyAll() {
        for (popup in views.toList()) remove(popup, immediate = true)
    }

    private fun popupWebViewClient(popup: WebView, bridge: WebAppBridge, state: PopupState) =
        object : WebViewClient() {

            @Deprecated("Legacy callback for API < 24")
            @Suppress("OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (NavigationPolicy.isLoginChainUrl(url)) state.loginChain = true
                val result = NavigationPolicy.decideFrame(url).apply(activity, url)
                if (result) removeForExternalLink(popup, state, url) else attachOnce(popup)
                return result
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val mainFrame = request.isForMainFrame
                if (mainFrame && NavigationPolicy.isLoginChainUrl(url)) state.loginChain = true
                val decision = if (!mainFrame) {
                    NavigationPolicy.decideFrame(url)
                } else {
                    // state.loginChain was just set if this URL is a sign-in page;
                    // otherwise the popup's current page decides.
                    NavigationPolicy.decideMainFrame(
                        url,
                        state.loginChain || NavigationPolicy.isSignInContextUrl(view.url),
                    )
                }
                val result = decision.apply(activity, url)
                if (result && mainFrame) removeForExternalLink(popup, state, url)
                else if (!result) attachOnce(popup)
                return result
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                activity.markPageLoading(view, true)
                // onPageStarted is main-frame only and also fires for redirect hops, which
                // skip shouldOverrideUrlLoading. It is the one reliable place to see the
                // popup land on a foreign origin and revoke its bridge trust.
                revokeTrustIfForeign(bridge, url)
                if (NavigationPolicy.isLoginChainUrl(url)) state.loginChain = true
                // blob: and about:blank popups (the share menu's window) never reach
                // shouldOverrideUrlLoading, so this is their only attach trigger.
                attachOnce(popup)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                activity.markPageLoading(view, false)
                remove(popup)
                reloadMainAfterLogin(state)
                return true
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
                    onMainFrameLoadFailed(popup)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                // Main frame only, so a failed subresource of the
                // sign-in page does not raise the toast. The main
                // page gets the offline dialog for this; a popup
                // previously got nothing at all - a blank page that
                // still counted as loading, with no way to tell a
                // dead connection from a slow sign-in.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    request.isForMainFrame
                ) {
                    onMainFrameLoadFailed(popup)
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // Same rule as the main page: never proceed past a
                // bad certificate on a page that may take a sign-in.
                // The default cancels silently, leaving a blank
                // popup still counting as loading; say what happened
                // instead. The popup stays up, so Back closes it and
                // another sign-in option can be tried. A popup
                // already torn down stays quiet.
                handler.cancel()
                // Subresources fire this too: cancel quietly so a
                // bad embedded file cannot claim the sign-in page
                // itself failed. Only the popup page (or a first
                // load with no page yet) toasts and clears loading.
                val host = try {
                    Uri.parse(error.url).host
                } catch (_: Exception) {
                    null
                }
                val pageHost = try {
                    Uri.parse(popup.url).host
                } catch (_: Exception) {
                    null
                }
                if (pageHost != null && host != null && host != pageHost) return
                activity.markPageLoading(popup, false)
                if (popup in views) {
                    activity.longToast(R.string.popup_ssl_failed)
                }
            }

            override fun onTooManyRedirects(view: WebView, cancelMsg: Message, continueMsg: Message) {
                // Same rule as the main page: a redirect loop in a
                // sign-in popup cancels, never continues, and says
                // so instead of a blank popup still counting as
                // loading. The popup stays up for Back.
                cancelMsg.sendToTarget()
                activity.markPageLoading(popup, false)
                if (popup in views) {
                    activity.longToast(R.string.popup_redirect_failed)
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                // Same rule as the main page: MuseFlip does not
                // answer HTTP basic-auth prompts, so cancel and
                // explain rather than strand the sign-in on a bare
                // 401. Another host's subresource stays quiet.
                handler.cancel()
                val pageHost = try {
                    Uri.parse(popup.url).host
                } catch (_: Exception) {
                    null
                }
                if (pageHost != null && host != pageHost) return
                if (popup in views) {
                    activity.longToast(R.string.http_auth_unsupported, host)
                }
            }

            override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
                // No client certificate to present (see the main
                // page): cancel and explain, popup stays up so
                // another sign-in option can be tried.
                request.cancel()
                val pageHost = try {
                    Uri.parse(popup.url).host
                } catch (_: Exception) {
                    null
                }
                if (pageHost != null && request.host != pageHost) return
                if (popup in views) {
                    activity.longToast(R.string.client_cert_unsupported, request.host)
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                // Same rule as the main page: a main-frame error
                // status names its host and code, the page stays
                // up for Back, subresources stay quiet, and a
                // torn-down popup says nothing.
                if (!request.isForMainFrame || errorResponse.statusCode < 400) return
                if (popup !in views) return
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
                // Same rule as the main page: back to safety,
                // never proceed, and say why. The popup stays up
                // so Back closes it and another sign-in option
                // can be tried.
                callback.backToSafety(true)
                if (!request.isForMainFrame) return
                activity.markPageLoading(popup, false)
                if (popup in views) {
                    activity.longToast(R.string.safe_browsing_blocked)
                }
            }

            override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
                // Same question as the main page: a sign-in form
                // resubmitted by a history step can repeat the
                // sign-in, so the safe answer holds focus. A popup
                // already torn down answers no without a dialog.
                if (popup in views) {
                    showFormResubmission(activity, dontResend, resend)
                } else {
                    dontResend.sendToTarget()
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                activity.markPageLoading(view, false)
                CookieManager.getInstance().flush()
                // Skipped when unreadable, so the login-finished handling
                // below still runs for this page.
                PageScripts.pageOverrides(activity)?.let { view.evaluateJavascript(it, null) }
                if (url == null) return
                if (NavigationPolicy.isLoginFinishedUrl(url)) {
                    state.loginChain = false // handled here, so no second reload
                    activity.webViewOrNull?.loadSiteUrl(url)
                    remove(popup)
                }
            }
        }

    private fun popupChromeClient(popup: WebView, state: PopupState) =
        object : WebChromeClient() {

            override fun onCloseWindow(window: WebView?) {
                remove(popup)
                reloadMainAfterLogin(state)
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                // A sign-in hop loading with no progress sign looks
                // hung; the top bar tracks it like a main-page load.
                // Only the popup on screen drives the bar: a detached
                // popup (an external link not yet routed out) and one
                // covered by a newer popup stay silent.
                if (popup in views && topPopup() === popup) {
                    activity.loadingScreen.onVisiblePageProgress(popup, newProgress)
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (BuildConfig.EXPERIMENTAL) {
                    Log.d(TAG, "[popup] ${consoleMessage?.message()}")
                }
                return true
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
                // Same rule as the main page: no location is
                // shared, the no is remembered for the origin,
                // and it is said once instead of silently.
                callback?.invoke(origin, false, true)
                if (popup !in views) return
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
                fileChooserParams: FileChooserParams?,
            ): Boolean = activity.fileChooser.open(webView, filePathCallback, fileChooserParams)

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                // A popup can open its own window (a sign-in hop
                // handing off to another provider). Without this the
                // default chrome client refuses and that hop silently
                // goes nowhere; route it through the same popup
                // creation, navigation policy included, as the main
                // page does.
                return create(resultMsg)
            }

            override fun onShowCustomView(
                view: View,
                callback: WebChromeClient.CustomViewCallback,
            ) {
                // Same full-screen hosting as the main page, owned
                // by this popup so closing it leaves full screen.
                if (popup in views) {
                    activity.showFullscreen(popup, view, callback)
                } else {
                    callback.onCustomViewHidden()
                }
            }

            override fun onHideCustomView() {
                activity.hideFullscreen(popup)
            }
        }

    /**
     * A popup main-frame load failed (dead connection, DNS, timeout).
     * Clear its loading mark so Stop loading / Back behave, and say
     * what happened instead of leaving a blank page. The popup stays
     * up: Back closes it, and a redirect hop that later succeeds can
     * still finish the sign-in. A popup already torn down stays quiet.
     */
    private fun onMainFrameLoadFailed(popup: WebView) {
        activity.markPageLoading(popup, false)
        if (popup !in views) return
        activity.longToast(R.string.popup_load_failed)
    }

    /**
     * Attaches a deferred popup the first time it will render in-app content.
     * Safe to call repeatedly. A popup that was already torn down is never
     * re-attached by a stale callback.
     */
    private fun attachOnce(popup: WebView) {
        if (popup.parent != null) return
        if (popup !in views) return
        try {
            activity.rootLayout.addView(popup)
            // Visible page takes the keys: without this, typing during
            // sign-in goes to the main WebView hidden behind the popup.
            popup.requestFocus()
        } catch (t: Throwable) {
            Log.e(TAG, "attachOnce failed", t)
        }
    }

    /**
     * The policy sent a main-frame URL to the browser, so the popup has nothing to
     * render. Remove it while it is still invisible, then refresh the main WebView
     * if the popup was part of a sign-in.
     */
    private fun removeForExternalLink(popup: WebView, state: PopupState, url: String?) {
        if (url == null) return
        val host = try {
            Uri.parse(url).host
        } catch (_: Exception) {
            null
        }
        // Only called after the policy routed this URL out of the app, so any host qualifies.
        if (host != null) {
            remove(popup)
            reloadMainAfterLogin(state)
        }
    }

    /**
     * Safety net: a sign-in popup that ends without its own onPageFinished leaves the
     * main WebView on the login page. Flush the cookie jar and reload it so a
     * cookie-based login is picked up. Runs at most once per popup, and only for
     * popups that were on the sign-in chain.
     */
    private fun reloadMainAfterLogin(state: PopupState) {
        if (!state.loginChain) return
        state.loginChain = false
        try {
            CookieManager.getInstance().flush()
            activity.webViewOrNull?.loadSiteUrl(SiteConfig.HOME_URL)
        } catch (t: Throwable) {
            Log.e(TAG, "reloadMainAfterLogin failed", t)
        }
    }

    /**
     * Revokes the popup's bridge trust, permanently, when its top frame is on a
     * non-allowlisted http(s) origin. Blank-shell URLs (null, about:, blob:, data:)
     * never revoke: that is the site's own share or export window.
     */
    private fun revokeTrustIfForeign(bridge: WebAppBridge, url: String?) {
        if (url.isNullOrEmpty()) return
        try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return
            if (scheme != "http" && scheme != "https") return
            val host = uri.host
            if (host != null && !NavigationPolicy.isAllowedHost(host)) {
                Log.w(TAG, "popup reached non-allowlisted origin; bridge trust revoked: $url")
                bridge.revokeTrust()
            }
        } catch (_: Throwable) {
            // Trust bookkeeping must never crash a navigation.
        }
    }

    /**
     * Detaches a popup and destroys it.
     *
     * With immediate = false (the default), used from inside WebView callbacks, the
     * view is detached now and destroy() is posted to the next message-loop pass.
     * Calling destroy() from inside shouldOverrideUrlLoading, onPageFinished,
     * onRenderProcessGone or a download listener crashes newer Chromium builds
     * (it killed the app on Android 15 when a login popup was torn down).
     *
     * immediate = true is for onDestroy(), where no further loop pass is useful.
     */
    private fun remove(popup: WebView, immediate: Boolean = false) {
        try {
            activity.markPageLoading(popup, false)
            activity.rootLayout.removeView(popup)
            views.remove(popup)
            // A popup that owned full screen takes it down with
            // it; after views.remove so focus lands on the next
            // visible page, not this one.
            activity.hideFullscreen(popup)
            // Hand the keys back: to the next popup still on screen, else to
            // the main WebView, so D-pad/typing never target a detached view.
            if (!immediate) {
                (topPopup() ?: activity.webViewOrNull)?.requestFocus()
            }
            if (immediate) {
                popup.destroy()
            } else {
                activity.rootLayout.post {
                    try {
                        popup.destroy()
                    } catch (t: Throwable) {
                        Log.e(TAG, "deferred popup destroy failed", t)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error removing popup", e)
        }
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG
    }
}
