package org.webgpt.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import org.webgpt.app.webview.CrashTracker
import org.webgpt.app.webview.WebViewManagerDialog
import org.webgpt.app.webview.WebViewUtil
import org.webgpt.app.webview.WelcomeDialog
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

class MainActivity : Activity() {

    internal lateinit var webView: WebView
        private set

    /** Null until onCreate has built the UI (the activity can receive intents before that). */
    internal val webViewOrNull: WebView?
        get() = if (::webView.isInitialized) webView else null

    internal lateinit var rootLayout: ViewGroup
        private set

    internal lateinit var loadingScreen: LoadingScreen
        private set

    /** Masks the black flash when the GPU surface is recreated on resume. Null if it could not be attached. */
    internal var resumeSnapshot: ResumeSnapshot? = null
        private set

    /**
     * True once the initial page load has completed and the loading overlay has
     * started fading out. After that, SPA navigations (which still fire
     * onPageStarted/onPageFinished, e.g. Muse's settings tabs) must NOT show
     * the loading overlay again.
     */
    internal var initialLoadComplete = false

    /**
     * WebViews (main or popup) with a main-frame load in flight, fed by
     * onPageStarted/onPageFinished in WebClients and PopupManager. There
     * is no browser chrome on a keypad phone, so this set is what lets
     * the menu offer Stop loading only while a page is actually loading
     * and lets Back stop a hung load instead of exiting the app.
     * Weak keys: a destroyed popup drops out on its own.
     */
    private val loadingViews: MutableSet<WebView> =
        Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())

    internal fun markPageLoading(view: WebView, loading: Boolean) {
        if (loading) {
            loadingViews.add(view)
        } else {
            loadingViews.remove(view)
            // Every way a load ends funnels through here — finished,
            // failed, stopped, popup closed — so the page-load
            // progress bar is cleared here too and can never stick
            // on screen over a page that is no longer loading.
            if (::loadingScreen.isInitialized) {
                loadingScreen.clearPageProgress(view)
            }
        }
    }

    internal fun isPageLoading(view: WebView?): Boolean =
        view != null && view in loadingViews

    /**
     * Stops [view]'s load if one is in flight. Returns true when a load
     * was actually stopped, so callers can stay silent otherwise.
     */
    internal fun stopPageLoading(view: WebView?): Boolean {
        if (!isPageLoading(view)) return false
        markPageLoading(view!!, false)
        view.stopLoading()
        // Stopping the very first load must not leave the loading
        // overlay spinning over a page that will never finish: dismiss
        // it the same way a finished load would. Reload still works;
        // it just loads in plain sight instead of behind the overlay.
        if (view === webViewOrNull && !initialLoadComplete &&
            ::loadingScreen.isInitialized
        ) {
            loadingScreen.hideNow()
        }
        return true
    }

    /**
     * Applies the saved keep-screen-on choice to this window. Called
     * from onCreate and from the keypad menu toggle; the flag only
     * holds the screen awake while this window is in front, so no
     * wake-lock permission is involved and leaving the app restores
     * the phone's own timeout.
     */
    internal fun applyKeepScreenOn() {
        if (KeepScreenOn.isEnabled(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // HTML full screen (a video or page element): neither chrome
    // client handled onShowCustomView, so the request was refused
    // silently and full screen simply never happened. One custom
    // view at a time, owned by the WebView that asked (main or a
    // popup); Back leaves it before anything else Back means.
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenOwner: WebView? = null
    private var savedSystemUiVisibility: Int? = null

    internal val isFullscreenShowing: Boolean
        get() = fullscreenView != null

    // Phone bars hidden on purpose (menu Page view row, F11): on a
    // 480x800 screen the status and navigation bars are a real slice
    // of a long reply. Session-only, never remembered — a fresh
    // launch always shows the bars, so nobody opens the app into a
    // screen with no clock and no way named to get them back.
    private var immersiveBarsHidden = false

    internal val isImmersiveBarsHidden: Boolean
        get() = immersiveBarsHidden

    /** Flips the phone bars; returns true when they are now hidden. */
    internal fun toggleImmersiveBars(): Boolean {
        immersiveBarsHidden = !immersiveBarsHidden
        applyImmersiveBars()
        return immersiveBarsHidden
    }

    /**
     * Puts the bars in the state [immersiveBarsHidden] names. Page
     * full screen owns the bars while it is up, so this stands down
     * then: the visibility saved on the way into full screen already
     * carries the hidden flags, and leaving restores them. Called
     * again when the window regains focus, since a dialog or a
     * permission ask can hand the bars back behind our back.
     */
    @Suppress("DEPRECATION")
    internal fun applyImmersiveBars() {
        if (fullscreenView != null) return
        try {
            val decor = window.decorView
            val flags = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            decor.systemUiVisibility = if (immersiveBarsHidden) {
                decor.systemUiVisibility or flags
            } else {
                decor.systemUiVisibility and flags.inv()
            }
            if (!immersiveBarsHidden) applySystemBarColors()
        } catch (t: Throwable) {
            Log.e(TAG, "applyImmersiveBars failed", t)
        }
    }

    @Suppress("DEPRECATION")
    internal fun showFullscreen(
        owner: WebView,
        customView: View,
        callback: WebChromeClient.CustomViewCallback,
    ) {
        if (fullscreenView != null || !::rootLayout.isInitialized) {
            // One at a time: tell the page its request was refused
            // instead of leaving it waiting on a callback.
            try {
                callback.onCustomViewHidden()
            } catch (t: Throwable) {
                Log.e(TAG, "fullscreen refusal callback failed", t)
            }
            return
        }
        try {
            (customView.parent as? ViewGroup)?.removeView(customView)
            customView.setBackgroundColor(FULLSCREEN_BACKGROUND)
            customView.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            customView.isFocusable = true
            customView.isFocusableInTouchMode = true
            fullscreenView = customView
            fullscreenCallback = callback
            fullscreenOwner = owner
            rootLayout.addView(customView)
            customView.requestFocus()
            // A playing video must not sleep mid-scene; the saved
            // keep-screen-on choice is reapplied on the way out.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val decor = window.decorView
            savedSystemUiVisibility = decor.systemUiVisibility
            decor.systemUiVisibility = decor.systemUiVisibility or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            longToast(R.string.fullscreen_started)
        } catch (t: Throwable) {
            Log.e(TAG, "showFullscreen failed", t)
            hideFullscreen(owner)
        }
    }

    /**
     * Leaves full screen, if [owner] is the view that asked for it
     * (null owner: whoever asked). Returns true when one was up.
     * Fields clear before the callback, so the page answering with
     * onHideCustomView cannot re-enter.
     */
    @Suppress("DEPRECATION")
    internal fun hideFullscreen(owner: WebView? = null): Boolean {
        val view = fullscreenView ?: return false
        if (owner != null && owner !== fullscreenOwner) return false
        val callback = fullscreenCallback
        fullscreenView = null
        fullscreenCallback = null
        fullscreenOwner = null
        try {
            rootLayout.removeView(view)
        } catch (t: Throwable) {
            Log.e(TAG, "fullscreen view removal failed", t)
        }
        savedSystemUiVisibility?.let { window.decorView.systemUiVisibility = it }
        savedSystemUiVisibility = null
        applySystemBarColors()
        applyKeepScreenOn()
        // Hand the keys back to the visible page.
        (popups.topPopup() ?: webViewOrNull)?.requestFocus()
        try {
            callback?.onCustomViewHidden()
        } catch (t: Throwable) {
            Log.e(TAG, "fullscreen hidden callback failed", t)
        }
        return true
    }

    internal val share = ShareHandler(this)

    /** Popup windows (sign-in chain, share menus, external links). */
    internal val popups = PopupManager(this)

    /** File picker, camera capture and the permission prompts that go with them. */
    internal val fileChooser = FileChooser(this)

    /** Camera and microphone requests from the site. */
    internal val webPermissions = WebPermissions(this)

    // These keep state across a renderer crash, so they are created once and
    // re-attached to the replacement WebView.
    private val webClients = WebClients(this)
    internal val downloads = Downloads(this)
    private val imageActions = ImageActions(this)

    /** D-pad / softkey layer: keypad phones have no touch or long-press. */
    private val keypad = KeypadLayer(this, imageActions)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installSplash()
        if (isFinishing) return
        if (relayForeignTaskShare()) return
        if (!passesWebViewPreLaunchChecks()) return

        setContentView(R.layout.activity_main)
        applyKeepScreenOn()

        webView = findViewById(R.id.activity_main_webview)
        rootLayout = webView.parent as ViewGroup
        loadingScreen = LoadingScreen(this)
        // Bar visibility follows the Settings toggle; re-synced whenever the loading screen appears.
        loadingScreen.syncProgressBar()

        // Pin window and root backgrounds to the colors the page uses. Without
        // this, the one-frame GPU-surface gap on resume shows the theme's pure
        // black colorBackground through the transparent root: the "black flash".
        // The snapshot overlay is a stronger mask but races PixelCopy's async callback.
        applyBackgroundColors()
        applySystemBarColors()

        logDisplayModes()
        resumeSnapshot = ResumeSnapshot.attachTo(this)

        loadingScreen.updateLogoForTheme()
        loadingScreen.startLogoAnimation()

        // Also called again if the renderer ever dies (see recreateMainWebView).
        setupMainWebView()

        CacheCleaner.sweep(this)
        WelcomeDialog.showIfNeeded(this)

        val restored = savedInstanceState != null && restoreWebViewState(savedInstanceState)
        if (!restored) {
            // A muse.ai link tapped in another app opens that page
            // instead of the home page. Skipped when restored, like
            // the share below: the launch intent is stale then, and
            // re-opening it would throw away the restored chat.
            val link = museLinkFrom(intent)
            if (link == null && isRefusedLink(intent)) {
                longToast(R.string.deep_link_refused)
            }
            webView.loadSiteUrl(link ?: SiteConfig.HOME_URL)
            // Handled after the initial load starts, so shared text does not trigger a second
            // navigation. Skipped when restored: the launch intent is stale, and re-processing it
            // after a rotation or process restart would re-copy an old share to the clipboard.
            share.handleShareIntent(intent)
        }
    }

    /**
     * Android 12+ shows a system splash screen. Its exit is a 300 ms crossfade
     * into the loading screen, which is painted in the same background color, so
     * the only visible change is the logo fading in. Without a listener some OEMs
     * play their own exit animation (an icon that zooms to fill the screen).
     * Below Android 12 only the theme swap from Theme.AppSplash to AppTheme applies.
     */
    private fun installSplash() {
        val splash = installSplashScreen()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        splash.setOnExitAnimationListener(object : SplashScreen.OnExitAnimationListener {
            override fun onSplashScreenExit(splashScreenViewProvider: SplashScreenViewProvider) {
                ObjectAnimator.ofFloat(splashScreenViewProvider.view, View.ALPHA, 1f, 0f).apply {
                    duration = SPLASH_FADE_MS
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            // The system expects the app to remove the view itself.
                            splashScreenViewProvider.remove()
                        }
                    })
                    start()
                }
            }
        })
    }

    /**
     * Safety net. Shares arrive at [ShareRelayActivity] directly (it holds the share
     * intent filters), so none should reach this activity inside another task. One
     * that still does, such as an explicit start or a stale share shortcut, is
     * detected by "not the root of our task" and handed to the relay, which forwards
     * it into our own task once it is resumed (see its documentation for why the
     * order matters).
     * Shares with a file stream are excluded: the intent wrapped here carries no
     * URI grant for the relay to forward.
     *
     * @return true if the relay took over and this instance finished.
     */
    private fun relayForeignTaskShare(): Boolean {
        val boot = intent ?: return false
        if (boot.getBooleanExtra(ShareRelayActivity.EXTRA_RELAUNCHED, false) ||
            // A Muse link is not a share: relaying it would hand the
            // share handler an intent it cannot use and lose the page
            // the link named.
            boot.action == Intent.ACTION_VIEW ||
            isTaskRoot ||
            boot.streamUri() != null ||
            boot.streamUris().isNotEmpty()
        ) {
            return false
        }
        return try {
            // Same task, no flags: a plain start the system always honors.
            startActivity(
                Intent(this, ShareRelayActivity::class.java)
                    .putExtra(ShareRelayActivity.EXTRA_SHARE_INTENT, boot)
            )
            finish()
            true
        } catch (t: Throwable) {
            // Never expected. Boot normally in this task: visible and functional, if in the wrong task.
            Log.e(TAG, "share relay start failed; booting in place", t)
            false
        }
    }

    /**
     * WebView switcher checks that run before any UI is built.
     *  1. A WebView too old for DOCUMENT_START_SCRIPT opens the WebView Manager
     *     non-cancelable. The user must pick or install a newer one.
     *  2. If the last launches all crashed, the chosen WebView is assumed broken
     *     on this device and the user is sent to Settings to pick another.
     *
     * @return false if the checks took over and onCreate must stop.
     */
    private fun passesWebViewPreLaunchChecks(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true

        if (!WebViewUtil.isSupported()) {
            // The gate is the only way out of an unsupported WebView, so
            // it must not itself be the crash: building it scans
            // providers and inflates the picker, and showing it needs a
            // live window. If either throws, carrying on with the
            // current WebView (degraded, but the page may still work
            // and Settings can retry the manager) beats closing on
            // every launch before the crash bounce below can help.
            val shown = try {
                lateinit var dialog: WebViewManagerDialog
                dialog = WebViewManagerDialog(this) {
                    // No page behind this gate: if the relaunch cannot start,
                    // finish with the restart_failed word already shown
                    // instead of sitting on a blank screen.
                    if (!dialog.changedWebView() || !restartApp()) finish()
                }
                dialog.setCancelable(false)
                dialog.show()
                true
            } catch (t: Throwable) {
                Log.e(TAG, "WebView gate dialog failed to open", t)
                false
            }
            if (shown) return false
            try {
                Toast.makeText(this, R.string.webview_manager_failed, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                // Even the word must not crash the launch.
            }
            return true
        }

        if (CrashTracker.hasCrashes()) {
            Log.w(TAG, "Crash threshold reached; bouncing to WebView Manager")
            try {
                Toast.makeText(this, R.string.webview_pick_another, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                // A dead window token must not stop the bounce itself.
            }
            // Reset only once Settings has actually started: resetting
            // first and then failing to start would both throw out of
            // onCreate and erase the count, so the next launch would
            // walk straight back into the crashing WebView. On failure
            // the count stands, the next launch tries the bounce
            // again, and this launch carries on as the only chance
            // the current WebView works after all.
            val started = try {
                startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (t: Throwable) {
                Log.e(TAG, "crash bounce to Settings failed to start", t)
                false
            }
            if (!started) {
                try {
                    Toast.makeText(this, R.string.webview_manager_failed, Toast.LENGTH_LONG).show()
                } catch (t: Throwable) {
                    // Even the word must not crash the launch.
                }
                return true
            }
            CrashTracker.reset()
            finish()
            return false
        }
        return true
    }

    /**
     * Restores the WebView's back/forward list after the activity was recreated
     * or the process killed, so the open conversation survives. The page is
     * navigated again explicitly because restoreState alone loads without the
     * extra headers, which trips Muse's "install the app" banner.
     *
     * @return true if a valid history was restored.
     */
    private fun restoreWebViewState(saved: Bundle): Boolean = try {
        val history = webView.restoreState(saved)
        val url = history?.currentItem?.url
        // A blob:, about: or data: current entry cannot be loaded again, so it does not
        // count as restored: the caller then opens the home page instead of a blank one.
        if (history != null && history.size > 0 && url != null &&
            (url.startsWith("http://") || url.startsWith("https://"))
        ) {
            webView.loadSiteUrl(url)
            true
        } else {
            false
        }
    } catch (t: Throwable) {
        Log.e(TAG, "WebView state restore failed", t)
        false
    }

    /**
     * Logcat-only: the panel's refresh-rate situation, to tell whether an OEM
     * throttles third-party apps to 60 Hz while Chrome runs at 90/120 Hz.
     */
    @Suppress("DEPRECATION")
    private fun logDisplayModes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val display = windowManager.defaultDisplay
            val current = display.mode
            val supported = display.supportedModes.joinToString(" ") {
                String.format(Locale.US, "%dx%d@%.0f", it.physicalWidth, it.physicalHeight, it.refreshRate)
            }
            Log.d(
                TAG,
                String.format(
                    Locale.US, "display: current mode %dx%d@%.0fHz, supported: %s",
                    current.physicalWidth, current.physicalHeight, current.refreshRate, supported
                )
            )
        } catch (t: Throwable) {
            Log.e(TAG, "display mode query failed", t)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A Muse link tapped while MuseFlip is already open goes to
        // that page. Before the UI exists the intent just stands:
        // onCreate reads it when it builds the page. A link that is
        // not a Muse address is refused out loud and the page on
        // screen stays put, instead of a foreign page loading in
        // the signed-in WebView.
        if (intent.action == Intent.ACTION_VIEW) {
            val link = museLinkFrom(intent)
            when {
                link != null && webViewOrNull != null -> openMuseLink(link)
                link == null -> longToast(R.string.deep_link_refused)
            }
            return
        }
        share.handleShareIntent(intent)
    }

    /**
     * The Muse page a VIEW intent names, or null when it names
     * anything else. The manifest filter already asks Android for
     * https muse.ai links only, but this activity is exported, so
     * any app can still send an explicit VIEW naming another
     * address: scheme, host, port and user-info are all re-checked
     * here, and only the site's own hosts load. A look-alike host,
     * a plain-http spelling, a non-standard port or credentials
     * dressed into the address all read as not-a-Muse-link.
     */
    private fun museLinkFrom(source: Intent?): String? {
        if (source?.action != Intent.ACTION_VIEW) return null
        return try {
            val uri = source.data ?: return null
            val url = uri.toString()
            when {
                url.length > MAX_DEEP_LINK_CHARS -> null
                !"https".equals(uri.scheme, ignoreCase = true) -> null
                uri.userInfo != null -> null
                uri.port != -1 && uri.port != 443 -> null
                !NavigationPolicy.isSiteHost(uri.host) -> null
                else -> url
            }
        } catch (t: Throwable) {
            // A malformed authority throws out of the Uri getters;
            // that is a refused link, not a crash on launch.
            null
        }
    }

    /** True for a VIEW intent [museLinkFrom] turned away. */
    private fun isRefusedLink(source: Intent?): Boolean =
        source?.action == Intent.ACTION_VIEW && museLinkFrom(source) == null

    /**
     * Opens [url] in the main page. The link tap is the newest
     * instruction, so a full-screen video or a sign-in/share popup
     * left open from before closes first instead of the linked
     * page loading hidden behind it; sign-in can be started again
     * from the page the link opened.
     */
    private fun openMuseLink(url: String) {
        try {
            hideFullscreen()
            var closed = 0
            while (closed < MAX_POPUPS_TO_CLOSE && popups.closeTop()) closed++
            webView.loadSiteUrl(url)
            runCatching { webView.requestFocus() }
        } catch (t: Throwable) {
            // The WebView may be mid-teardown when the link lands;
            // say the link did not open instead of closing over it.
            runCatching { Log.e(TAG, "deep link failed to open", t) }
            longToast(R.string.deep_link_refused)
        }
    }

    override fun onStop() {
        super.onStop()
        // Leaving the app invalidates pending shared files so they can never
        // silently hijack a later file-picker invocation.
        share.forgetManualFiles()
    }

    /**
     * Wires up the main WebView: the initial instance from the layout, or the
     * fresh one after a renderer crash.
     */
    private fun setupMainWebView() {
        configureWebView(webView.settings)
        webClients.attachTo(webView)
        downloads.attachTo(webView)
        imageActions.attachTo(webView)
        PageScripts.installAtDocumentStart(webView)
    }

    /** Replaces a dead main WebView with a fresh one (renderer crash path). */
    internal fun recreateMainWebView() {
        val dead = webView
        hideFullscreen(dead)
        try {
            rootLayout.removeView(dead)
            // destroy() is deferred: this runs inside onRenderProcessGone of the
            // dead WebView, and destroying it from within that callback crashes
            // some Chromium builds (Android 15).
            rootLayout.post {
                try {
                    dead.destroy()
                } catch (t: Throwable) {
                    Log.e(TAG, "deferred main WebView destroy failed", t)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error destroying dead WebView", t)
        }
        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rootLayout.addView(webView, 0)
        setupMainWebView()
    }

    // PopupManager.create mirrors these settings for sign-in/share
    // popups; a setting added here belongs there too, or the popup
    // quietly becomes the weaker view.
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(settings: WebSettings) {
        settings.apply {
            javaScriptEnabled = true
            // Stay signed in across restarts (Joe, Dec 24, 2026): DOM storage
            // and the WebView database hold the provider session alongside
            // cookies. Nothing clears them on launch or update; CacheCleaner
            // only sweeps share/camera files in cacheDir.
            domStorageEnabled = true
            databaseEnabled = true
            blockNetworkImage = false
            // Remembered Images on/off from the keypad menu (see
            // PageImages); reapplied here so a renderer rebuild keeps it.
            loadsImagesAutomatically = PageImages.isEnabled(this@MainActivity)
            // Remembered Dark pages choice from the keypad menu (see
            // DarkPages); a provider that cannot darken pages leaves
            // them as they are.
            DarkPages.applyTo(this@MainActivity, this)

            // Explicit security posture instead of platform defaults, which shift
            // with targetSdk: no local file or content access from the page, Safe
            // Browsing on, and no http:// subresources inside the HTTPS page
            // (muse.ai and every auth host are HTTPS-only).
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true

            cacheMode = WebSettings.LOAD_DEFAULT
            // Remembered Autoplay media choice from the keypad
            // menu (see AutoplayMedia); on lets a voice reply
            // start without a touch gesture this phone cannot
            // make, off makes media wait for a press.
            AutoplayMedia.applyTo(this@MainActivity, this)

            // Needed so window.open() from sign-in and share menus reaches onCreateWindow.
            setSupportMultipleWindows(true)
            // Remembered Pop-up windows choice from the keypad
            // menu (see PopupWindows); on lets a page open a
            // sign-in or share window by itself, off makes it
            // wait for a press.
            PopupWindows.applyTo(this@MainActivity, this)

            // Mobile by default; the menu's Desktop site toggle is
            // remembered, so a rebuilt WebView keeps the chosen form.
            userAgentString = SiteMode.userAgent(this@MainActivity)

            // Remembered Fit page to width choice from the keypad
            // menu (see FitWidth); on scales the whole page to the
            // screen, off lays it out at the screen's own width.
            FitWidth.applyTo(this@MainActivity, this)
            builtInZoomControls = true
            setSupportZoom(true)
            displayZoomControls = false
            // Remembered text size from the keypad menu (see TextSize);
            // reapplied here so a renderer rebuild keeps it too.
            textZoom = TextSize.current(this@MainActivity)
        }

        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        // Single highlighter (Joe, Dec 24, 2026): Android's default focus
        // highlight drew a blue surround around the focused WebView while
        // the keypad layer's orange highlight was also up, jamming
        // selection. The orange DOM highlight (or the composer's own
        // ring while typing) is the only indicator.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setDefaultFocusHighlightEnabled(false)
        }
        webView.requestFocus()
        // Remembered Scroll bars choice from the keypad menu
        // (see ScrollBars); on shows how far through a page
        // the reader is, off gives the page the full width
        // of this small screen.
        ScrollBars.applyTo(this, webView)
        // Remembered Edge glow choice from the keypad menu
        // (see EdgeGlow); on lights the edge when a page
        // ends, off stills that glow.
        EdgeGlow.applyTo(this, webView)
        applyWebViewBackground(webView)

        // Stay signed in (Joe, Dec 24, 2026): accept cookies explicitly
        // instead of relying on the platform default, and allow third-party
        // cookies on the main view too - the auth chain (meta.com,
        // facebook.com, accounts.google.com) does not always run in a popup,
        // and rejecting
        // its cookies there dropped the session between launches. This is a
        // single-purpose client; session persistence wins over tracker
        // blocking. Cookies flush on page finish, pause, stop and destroy.
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        // chrome://inspect only in experimental builds, never in release.
        if (BuildConfig.EXPERIMENTAL) WebView.setWebContentsDebuggingEnabled(true)

        webView.addJavascriptInterface(WebAppBridge(this, webView), WebAppBridge.NAME)
    }

    /**
     * Solid WebView background matching the theme. The default is opaque white,
     * which flashes on every reload, renderer rebuild and popup navigation
     * before the site's CSS paints. Only that pre-paint flash depends on it.
     */
    internal fun applyWebViewBackground(target: WebView) {
        target.setBackgroundColor(pageBackground)
    }

    /**
     * Pins the window and root layout to the page background. Without it, the
     * one-frame gap when the GPU surface is recreated on resume shows the
     * theme's pure black colorBackground through the transparent root (the
     * "black flash"). This is the reliable first defense; [ResumeSnapshot] is
     * the stronger mask on top when its PixelCopy finishes in time.
     */
    private fun applyBackgroundColors() {
        val color = pageBackground
        try {
            window.setBackgroundDrawable(ColorDrawable(color))
        } catch (t: Throwable) {
            Log.e(TAG, "window setBackgroundDrawable threw", t)
        }
        if (::rootLayout.isInitialized) rootLayout.setBackgroundColor(color)
    }

    /**
     * Re-applies the status and navigation bar colors and icon appearance from
     * the current configuration. The theme sets them once at window creation,
     * and uiMode is in configChanges (to keep the WebView and its conversation
     * alive when the system toggles dark mode), so the activity is not recreated
     * and the bars would keep the old mode. Idempotent when the mode did not change.
     */
    @Suppress("DEPRECATION")
    private fun applySystemBarColors() {
        try {
            val barColor = ContextCompat.getColor(this, R.color.status_bar_bg)
            val lightBars = resources.getBoolean(R.bool.window_light_status_bar)
            window.statusBarColor = barColor
            window.navigationBarColor = barColor

            val decor = window.decorView
            var flags = decor.systemUiVisibility
            flags = flags.withFlag(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR, lightBars)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags.withFlag(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR, lightBars)
            }
            decor.systemUiVisibility = flags
        } catch (t: Throwable) {
            Log.e(TAG, "applySystemBarColors failed", t)
        }
    }

    private fun Int.withFlag(flag: Int, enabled: Boolean): Int =
        if (enabled) this or flag else this and flag.inv()

    /** The color the page itself paints behind its content, per theme. */
    private val pageBackground: Int
        get() = if (isDarkMode) DARK_BACKGROUND else LIGHT_BACKGROUND

    override fun onPause() {
        super.onPause()
        // Reaching pause proves this launch was real and interactive. A process
        // death while backgrounded is then normal lifecycle (OEM task managers
        // kill background processes aggressively), not a WebView crash, so the
        // crash counter is reset here to stop background kills from adding up
        // to a WebView-picker bounce. A genuine crash loop still trips it,
        // because those launches die in the foreground before the first pause.
        CrashTracker.reset()
        // Pause JS timers and layout so a streaming chat does not drain the battery in the background.
        webViewOrNull?.onPause()
        popups.pauseAll()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        webViewOrNull?.onResume()
        popups.resumeAll()
    }

    /** Persists the back/forward list so [restoreWebViewState] can reopen the conversation. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            webViewOrNull?.saveState(outState)
        } catch (t: Throwable) {
            Log.e(TAG, "WebView saveState failed", t)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            // About to be backgrounded: capture now, while the surface is alive, to mask the resume flash.
            resumeSnapshot?.capture()
        } else {
            // Give the WebView time to repaint before the snapshot goes away.
            resumeSnapshot?.scheduleFadeOut(ResumeSnapshot.FADE_OUT_DELAY_MS)
            // A dialog or permission ask may have handed the phone
            // bars back; put them where the menu row left them.
            applyImmersiveBars()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // uiMode is in configChanges, so the activity and WebView survive a dark-mode
        // switch. Everything that was themed at creation is re-applied by hand.
        if (::loadingScreen.isInitialized) loadingScreen.updateLogoForTheme()
        applyBackgroundColors()
        applySystemBarColors()
    }

    /** D-pad/softkeys first; everything else (typing) falls through. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::webView.isInitialized && keypad.handle(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /** RIGHT softkey / Back fallback: close popup, else WebView history, else exit.
     *  (KeypadLayer intercepts first while typing, to leave the message box.) */
    internal fun handleBackKey() {
        when {
            // Full screen first: Back leaving a video must not also
            // close the popup or walk history underneath it.
            hideFullscreen() -> Unit
            popups.closeTop() -> Unit
            // A hung load is what Back means in every browser: stop it
            // first, so the first press on a stuck page never exits the
            // app or walks history out from under the load. The next
            // press goes back (or exits) as usual.
            stopPageLoading(webViewOrNull) -> shortToast(R.string.keypad_loading_stopped)
            webViewOrNull?.canGoBack() == true -> webView.goBack()
            else -> finish()
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() = handleBackKey()

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!fileChooser.onActivityResult(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        fileChooser.onRequestPermissionsResult(requestCode, grantResults)
        webPermissions.onRequestPermissionsResult(requestCode)
        downloads.onRequestPermissionsResult(requestCode, grantResults)
    }

    override fun onDestroy() {
        // Last chance to persist session cookies before teardown.
        CookieManager.getInstance().flush()
        // A clean destroy is not a crash. Resetting here stops abandoned launches
        // (swipe-away) from counting toward the "pick another WebView" bounce.
        CrashTracker.reset()
        hideFullscreen()
        popups.destroyAll()
        webClients.dismissOfflineDialog()
        // Not initialized when onCreate bailed out early (share relay, pre-launch checks).
        if (::loadingScreen.isInitialized) loadingScreen.stopLogoAnimation()
        if (::webView.isInitialized) {
            // Documented teardown order: detach, remove child views, destroy.
            try {
                rootLayout.removeView(webView)
                webView.removeAllViews()
                webView.destroy()
            } catch (e: Exception) {
                Log.e(TAG, "Error destroying WebView", e)
            }
        }
        fileChooser.release()
        share.clearPending()
        super.onDestroy()
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG
        const val SPLASH_FADE_MS = 300L

        /** Longest Muse link accepted from another app; real ones are far shorter. */
        const val MAX_DEEP_LINK_CHARS = 8192

        /** Bound on popups a deep link closes, so a stuck one cannot spin. */
        const val MAX_POPUPS_TO_CLOSE = 16

        // Neutral surface colors matching the site's light/dark themes.
        const val FULLSCREEN_BACKGROUND = 0xFF000000.toInt()
        const val DARK_BACKGROUND = 0xFF0D0D0D.toInt()
        const val LIGHT_BACKGROUND = 0xFFFFFFFF.toInt()
    }
}
