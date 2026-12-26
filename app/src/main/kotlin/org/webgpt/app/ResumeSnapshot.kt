package org.webgpt.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Hides the black flash that appears when the app returns from the task
 * manager, while the GPU surface is recreated.
 *
 * When the window loses focus, a picture of the whole window is copied into an
 * ImageView on top of everything. After the window regains focus, the picture
 * stays for [FADE_OUT_DELAY_MS] so the WebView can repaint, then is removed.
 *
 * The overlay lives in the DecorView, not in the content layout. PixelCopy
 * captures the whole window, including the status-bar strip, so the overlay
 * must cover the same area. Placed in the content layout, the picture was
 * squeezed by the status-bar height and drew a second black strip for 300 ms.
 *
 * The window background colors set in [MainActivity] are the reliable first
 * defense. This overlay is the stronger mask when PixelCopy finishes in time.
 *
 * The mask is decoration, so every step fails alone and fails toward the
 * live page: a capture, a late PixelCopy answer, or a fade-out that
 * cannot run drops the picture instead of throwing out of a focus
 * callback or leaving a stale picture covering the page for good.
 */
internal class ResumeSnapshot private constructor(
    private val activity: Activity,
    private val view: ImageView,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var bitmap: Bitmap? = null

    /**
     * Which capture is current. PixelCopy answers asynchronously, and a
     * quick focus loss/gain/loss can have two copies in flight; only the
     * newest may show or restore visibility, or a stale answer could put
     * an old picture back over the live page.
     */
    private var captureGeneration = 0

    private val fadeOut = Runnable { clear() }

    /** Copies the current window onto the overlay. Call it while the surface is still alive. */
    fun capture() {
        var previousVisibility = View.GONE
        try {
            val decor = activity.window?.decorView ?: return
            val width = decor.width
            val height = decor.height
            if (width <= 0 || height <= 0) return

            // A fade-out scheduled by an earlier focus gain must not hide the new picture.
            handler.removeCallbacks(fadeOut)

            // Hide the overlay while copying so it does not capture itself.
            previousVisibility = view.visibility
            view.visibility = View.GONE
            val generation = ++captureGeneration

            var copy: Bitmap? = null
            try {
                copy = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    copyWithPixelCopy(copy, previousVisibility, generation)
                } else {
                    // Below API 26 there is no PixelCopy. A software draw is less
                    // reliable for GPU content but better than nothing.
                    decor.draw(Canvas(copy))
                    show(copy)
                }
            } catch (t: Throwable) {
                logError("snapshot capture failed", t)
                // The copy never reached the overlay, so nothing else owns it.
                runCatching { copy?.recycle() }
                restoreAfterFailedCapture(previousVisibility)
            }
        } catch (t: Throwable) {
            // Even reading the window or hiding the overlay can throw
            // while the activity is being torn down; that must not
            // escape into the focus callback that asked for a picture.
            logError("snapshot capture could not start", t)
            restoreAfterFailedCapture(previousVisibility)
        }
    }

    /**
     * Removes the overlay after [delayMs]. A newer call replaces a pending one.
     * Does nothing while the overlay is hidden. A fade that cannot be
     * scheduled takes the picture away at once instead: leaving it up
     * with nothing behind it would cover the live page for good.
     */
    fun scheduleFadeOut(delayMs: Long) {
        try {
            if (view.visibility != View.VISIBLE) return
            handler.removeCallbacks(fadeOut)
            if (!handler.postDelayed(fadeOut, delayMs)) clear()
        } catch (t: Throwable) {
            logError("snapshot fade-out could not be scheduled", t)
            clear()
        }
    }

    private fun copyWithPixelCopy(target: Bitmap, previousVisibility: Int, generation: Int) {
        // PixelCopy is asynchronous. It only accepts a Surface, SurfaceView or
        // Window, so the whole window is captured. The callback runs on the main thread.
        PixelCopy.request(activity.window, target, { result ->
            // The answer can land while the activity is being torn
            // down; nothing it does to the overlay may throw back
            // onto the main thread.
            try {
                if (generation != captureGeneration) {
                    // A newer capture owns the overlay now; this picture is
                    // stale and must not show or restore visibility over it.
                    runCatching { target.recycle() }
                } else if (result == PixelCopy.SUCCESS && !activity.isDestroyed) {
                    show(target)
                    // The copy can finish after focus was regained. The focus callback has
                    // already come and gone then, so the fade-out must be scheduled here.
                    if (activity.hasWindowFocus()) scheduleFadeOut(FADE_OUT_DELAY_MS)
                } else {
                    logWarn("snapshot PixelCopy failed, code=$result")
                    runCatching { target.recycle() }
                    restoreAfterFailedCapture(previousVisibility)
                }
            } catch (t: Throwable) {
                logError("snapshot PixelCopy answer could not be handled", t)
                // Only drop the picture this answer still owns; a
                // newer capture's picture is not this answer's to take.
                if (generation == captureGeneration) clear()
                runCatching { target.recycle() }
            }
        }, handler)
    }

    /**
     * Puts the overlay back as it was before a capture that produced no
     * new picture. Restoring a visible old picture is only safe with a
     * fade-out behind it: the copy can fail after focus was regained,
     * when the focus callback already ran (and found the overlay hidden
     * for the copy, so it scheduled nothing) — restoring visibility
     * bare would leave the old picture covering the live page for good.
     * With no picture to restore, stay hidden.
     */
    private fun restoreAfterFailedCapture(previousVisibility: Int) {
        try {
            if (previousVisibility != View.VISIBLE || bitmap == null || activity.isDestroyed) {
                view.visibility = View.GONE
                return
            }
            view.visibility = View.VISIBLE
            if (activity.hasWindowFocus()) scheduleFadeOut(FADE_OUT_DELAY_MS)
        } catch (t: Throwable) {
            // A restore that cannot be carried out drops the picture
            // rather than risking it stranded over the live page.
            logError("snapshot restore failed", t)
            clear()
        }
    }

    private fun show(newBitmap: Bitmap) {
        try {
            releaseBitmap()
            bitmap = newBitmap
            view.setImageBitmap(newBitmap)
            view.visibility = View.VISIBLE
        } catch (t: Throwable) {
            logError("snapshot could not be shown", t)
            // The new picture is this overlay's now either way; drop
            // it and stay hidden instead of half-showing it.
            if (bitmap === newBitmap) bitmap = null
            val detached = runCatching { view.setImageBitmap(null) }.isSuccess
            runCatching { view.visibility = View.GONE }
            if (detached) runCatching { newBitmap.recycle() }
        }
    }

    private fun clear() {
        // No early return on a hidden overlay: a capture hides the view
        // while its picture is still held, and the bitmap must be
        // released either way instead of lingering until the next show.
        // Each step stands alone: hiding must not be stopped by the
        // release, or the other way round.
        runCatching { view.visibility = View.GONE }
            .onFailure { logError("snapshot overlay could not be hidden", it) }
        releaseBitmap()
    }

    /** Detaches the bitmap from the view before recycling, so the view never draws a recycled bitmap. */
    private fun releaseBitmap() {
        val held = bitmap ?: return
        bitmap = null
        // Only recycle once the view has let go of it. If detaching
        // throws, the picture is left for the garbage collector
        // rather than recycled under a view that may still draw it.
        val detached = runCatching { view.setImageBitmap(null) }.isSuccess
        if (detached) runCatching { held.recycle() }
    }

    companion object {
        private const val TAG = SiteConfig.LOG_TAG

        // The mask is decoration and its failure handlers are the
        // last line; a log line that cannot be written must not
        // escape them or skip the cleanup behind it (attachTo
        // removing a half-attached overlay, clear hiding it).
        fun logError(message: String, t: Throwable) {
            runCatching { Log.e(TAG, message, t) }
        }

        fun logWarn(message: String) {
            runCatching { Log.w(TAG, message) }
        }

        /** Time the WebView gets to repaint after the window regains focus. */
        const val FADE_OUT_DELAY_MS = 300L

        /**
         * Adds the overlay on top of the window. Returns null if that fails, which
         * disables the mask; an overlay problem must never take the app down.
         */
        fun attachTo(activity: Activity): ResumeSnapshot? {
            var view: ImageView? = null
            return try {
                val overlay = ImageView(activity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    visibility = View.GONE
                }
                view = overlay
                (activity.window.decorView as ViewGroup).addView(overlay)
                ResumeSnapshot(activity, overlay)
            } catch (t: Throwable) {
                logError("snapshot overlay attach failed", t)
                // A half-attached overlay is taken back out rather
                // than left sitting in the window with nobody owning it.
                runCatching { (view?.parent as? ViewGroup)?.removeView(view) }
                null
            }
        }
    }
}
