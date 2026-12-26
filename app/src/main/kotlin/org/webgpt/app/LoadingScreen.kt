package org.webgpt.app

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import android.webkit.WebView
import android.widget.ImageView
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * The full-screen overlay (spinning logo plus an optional progress bar) shown
 * until the site has really rendered. Its background is the theme's window
 * background, so it blends with the system splash screen and avoids a white
 * flash while the page loads its own theme.
 */
internal class LoadingScreen(private val activity: MainActivity) {

    val overlay: View = activity.findViewById(R.id.loading_overlay)
    private val logo: ImageView = activity.findViewById(R.id.loading_logo)
    val progressBar: LinearProgressIndicator = activity.findViewById(R.id.loading_progress_bar)

    /** Top bar for loads after the first one; see [onVisiblePageProgress]. */
    private val pageProgressBar: LinearProgressIndicator =
        activity.findViewById(R.id.page_progress_bar)

    /** The page whose load [pageProgressBar] is tracking, if any. */
    private var pageProgressOwner: WebView? = null

    private var logoAnimation: AnimatorSet? = null

    /**
     * Bumped every time the overlay is shown or hidden without a fade.
     * A fade-out captures the value it started with and only hides the
     * overlay if nothing has claimed it since: a re-show during the
     * 400 ms fade (renderer recovery, offline Retry) used to inherit
     * the stale fade, whose end then hid the fresh loading screen and
     * stopped its logo mid-reload.
     */
    private var overlayGeneration = 0

    /** The Settings toggle both progress bars answer to, read fresh each time. */
    private fun progressEnabled(): Boolean =
        // A toggle that cannot be read answers off: no bar beats a crash
        // out of a page-progress callback over a decoration.
        runCatching { activity.appPrefs.prefBoolean(App.PREF_LOADING_PROGRESS, false) }
            .getOrDefault(false)

    /** Black logo on the light background, white logo on the dark one. */
    fun updateLogoForTheme() {
        // The wrong shade of logo is a blemish; throwing here would take
        // the whole loading screen (and its caller) down with it.
        runCatching {
            logo.setImageResource(
                if (activity.isDarkMode) R.drawable.logo_white else R.drawable.logo_black
            )
        }
    }

    /**
     * Shows the overlay for a (re)load: cancels any fade still attached
     * to it, restores full opacity, restarts the logo and re-syncs the
     * progress bar. Every re-show goes through here so a fade left over
     * from the previous hide cannot end over the new load.
     */
    fun show() {
        overlayGeneration++
        runCatching { overlay.clearAnimation() }
        runCatching { overlay.alpha = 1f }
        runCatching { overlay.visibility = View.VISIBLE }
        // Each decoration fails alone: a logo or bar that cannot start
        // must not keep the overlay itself from appearing.
        updateLogoForTheme()
        startLogoAnimation()
        syncProgressBar()
    }

    /**
     * Takes the overlay away at once, with no fade — for the load-
     * failure dialog, which needs the screen now. Cancelling the fade
     * here is what keeps its end from hiding the overlay again when
     * Retry brings it back.
     */
    fun hideForDialog() {
        overlayGeneration++
        runCatching { overlay.clearAnimation() }
        runCatching { overlay.alpha = 1f }
        // Going away is the point of this call; nothing before or after
        // it may leave the overlay covering the page or the dialog.
        runCatching { overlay.visibility = View.GONE }
        stopLogoAnimation()
    }

    /**
     * Re-syncs the optional progress bar with the Settings toggle ("Show page
     * loading progress", off by default) and empties it for a fresh load. Call
     * it whenever the overlay appears so the bar starts empty and in step with
     * the logo. The preference is read each time, so toggling it applies on the
     * next load without a restart.
     */
    fun syncProgressBar() {
        runCatching {
            val show = progressEnabled()
            progressBar.visibility = if (show) View.VISIBLE else View.GONE
            if (show) progressBar.setProgressCompat(0, false)
        }
    }

    /**
     * Reports page progress to the bar. The site can report 100% before its
     * single-page app has hydrated, so the raw value is mapped onto 0 to 90%.
     * Only [hideNow] completes the bar, from the same "really ready" signal
     * that dismisses the overlay.
     */
    fun onPageProgress(rawPercent: Int) {
        // Progress callbacks arrive from the page; a bar that cannot
        // move must not throw back into the load it is decorating.
        runCatching {
            if (progressBar.visibility == View.VISIBLE && !activity.initialLoadComplete) {
                val percent = rawPercent.coerceIn(0, 100)
                progressBar.setProgressCompat(percent * MAX_RAW_PROGRESS / 100, true)
            }
        }
    }

    /**
     * Reports load progress for the page on screen after the first load:
     * a reload, a history step, or a sign-in popup. Those loads had no
     * progress sign at all — the overlay bar only ever covered the
     * initial load, and popups reported progress to nobody — so a slow
     * sign-in hop looked exactly like a hung one. Callers pass only the
     * visible page (the main page with no popup up, or the top popup);
     * a hidden page loading behind it never drives the bar. The same
     * Settings toggle as the overlay bar governs it, read fresh so
     * turning it off mid-load takes the bar away. Unlike the overlay
     * bar this one is honest raw progress: reaching 100, finishing,
     * failing or being stopped all clear it (see [clearPageProgress],
     * fed by MainActivity.markPageLoading).
     */
    fun onVisiblePageProgress(owner: WebView, rawPercent: Int) {
        // The overlay and its bar own the first load; a second bar at
        // the same edge would only double it.
        if (!activity.initialLoadComplete) return
        if (!progressEnabled()) {
            clearPageProgress(owner)
            return
        }
        val percent = rawPercent.coerceIn(0, 100)
        if (percent >= 100) {
            clearPageProgress(owner)
            return
        }
        pageProgressOwner = owner
        runCatching {
            pageProgressBar.visibility = View.VISIBLE
            // A popup is added to the layout after the bar, so without
            // this the sign-in page would paint over its own progress.
            pageProgressBar.bringToFront()
            pageProgressBar.setProgressCompat(percent, true)
        }
    }

    /**
     * Takes the page-load bar away when [owner]'s load ends — finished,
     * failed, stopped, or its popup closed. Another page's bar is left
     * alone: a hidden page finishing behind a sign-in popup must not
     * clear the popup's progress.
     */
    fun clearPageProgress(owner: WebView) {
        if (pageProgressOwner !== owner) return
        // Ownership clears first, so a bar that cannot hide does not
        // keep answering for a page whose load already ended.
        pageProgressOwner = null
        runCatching {
            pageProgressBar.visibility = View.GONE
            pageProgressBar.setProgressCompat(0, false)
        }
    }

    /**
     * Spin and pulse use property animators on a hardware layer. The older view
     * animation stuttered while the WebView kept the UI thread busy loading the
     * page. With the logo pinned in a GPU texture, the render thread applies the
     * transforms. One revolution per 2 s (linear), alpha 0.3 to 1 to 0.3 per 2 s.
     */
    fun startLogoAnimation() {
        stopLogoAnimation()
        try {
            // Hardware layer only while animating, so the texture is
            // released afterwards.
            logo.setLayerType(View.LAYER_TYPE_HARDWARE, null)

            val spin = ObjectAnimator.ofFloat(logo, View.ROTATION, 0f, 360f).apply {
                duration = SPIN_PERIOD_MS
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
            }
            val pulse = ObjectAnimator.ofFloat(logo, View.ALPHA, 0.3f, 1f).apply {
                duration = PULSE_HALF_PERIOD_MS
                interpolator = AccelerateDecelerateInterpolator()
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
            }
            logoAnimation = AnimatorSet().apply {
                playTogether(spin, pulse)
                start()
            }
        } catch (t: Throwable) {
            // A still logo still says "loading"; a spin that cannot
            // start must not close the app over the page loading
            // underneath it. Resting state, same as a normal stop.
            logoAnimation = null
            runCatching { logo.setLayerType(View.LAYER_TYPE_NONE, null) }
            runCatching { logo.alpha = 1f }
            runCatching { logo.rotation = 0f }
        }
    }

    /** Cancels the logo animation and releases its hardware layer. */
    fun stopLogoAnimation() {
        // Each step fails alone, and the reference drops first: a
        // cancel that throws must not leave a dead animation held
        // for the next show to trip over, or the logo half-faded.
        val animation = logoAnimation
        logoAnimation = null
        runCatching { animation?.cancel() }
        runCatching { logo.clearAnimation() }
        runCatching { logo.setLayerType(View.LAYER_TYPE_NONE, null) }
        // A cancelled pulse/rotation leaves the logo wherever it was —
        // half-faded and tilted if the overlay comes back without the
        // animation restarting. Resting state is upright and opaque.
        runCatching { logo.alpha = 1f }
        runCatching { logo.rotation = 0f }
    }

    /** The site's DOM-ready signal fired: dismiss the overlay and start any queued share. */
    fun onDomReady() {
        if (activity.isFinishing || activity.initialLoadComplete) return
        hideNow()
        // The composer is interactive now, so a share that arrived during boot can start
        // immediately instead of waiting for onPageFinished. A share
        // that cannot start here still gets its onPageFinished chance;
        // it must not throw out of the page-ready signal.
        runCatching { activity.share.kickPendingSharePipelines() }
    }

    /**
     * Marks the initial load complete and fades the overlay out. The flag is
     * set before the animation starts: an onPageStarted during the fade (an SPA
     * navigation) must see it and not bring the overlay back.
     */
    fun hideNow() {
        if (activity.initialLoadComplete) return
        activity.initialLoadComplete = true
        // "Bar full" and "overlay gone" are the same event.
        runCatching {
            if (progressBar.visibility == View.VISIBLE) {
                progressBar.setProgressCompat(100, true)
            }
        }

        // No fade for an overlay that is not on screen (the load-failure
        // dialog already took it away) or an activity on its way out:
        // an animation started on a hidden or detaching view may never
        // deliver its end, and the logo would keep ticking unseen.
        if (overlay.visibility != View.VISIBLE || activity.isFinishing || activity.isDestroyed) {
            hideForDialog()
            return
        }

        val generation = overlayGeneration
        // A fade that cannot load or start must not strand the overlay
        // over a ready page: initialLoadComplete is already set, so
        // nothing would ever come back to take it away. No fade, then.
        val fadeOut = try {
            AnimationUtils.loadAnimation(activity, R.anim.fade_out)
        } catch (t: Throwable) {
            hideForDialog()
            return
        }
        fadeOut.setAnimationListener(object : Animation.AnimationListener {
            override fun onAnimationStart(animation: Animation) = Unit

            override fun onAnimationEnd(animation: Animation) {
                // A re-show during the fade claimed the overlay for a
                // new load; this stale end must not hide it or stop
                // its logo.
                if (generation != overlayGeneration) return
                runCatching { overlay.visibility = View.GONE }
                runCatching { overlay.alpha = 1f }
                stopLogoAnimation()
            }

            override fun onAnimationRepeat(animation: Animation) = Unit
        })
        try {
            overlay.startAnimation(fadeOut)
        } catch (t: Throwable) {
            hideForDialog()
        }
    }

    private companion object {
        const val MAX_RAW_PROGRESS = 90
        const val SPIN_PERIOD_MS = 2000L
        const val PULSE_HALF_PERIOD_MS = 1000L
    }
}
