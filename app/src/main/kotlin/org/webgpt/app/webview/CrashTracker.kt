package org.webgpt.app.webview

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.webgpt.app.appPrefs

/**
 * Crash recovery safety net.
 *
 * Bumps a crash counter in SharedPreferences on every cold start.
 * [org.webgpt.app.MainActivity] resets it once the WebView finishes its first
 * page load, when the activity is paused (a background process kill is normal
 * lifecycle, not a crash), and on a clean destroy. If the counter reaches
 * [MAX_CRASHES], MainActivity sends the user to the WebView Manager picker
 * with a toast asking them to pick a different WebView.
 *
 * Without this, a bad WebView choice (a native lib that does not support the
 * device ABI, or a version that is too old) would crash-loop the app with no
 * way out.
 *
 * The counter is written with commit(), never apply(): apply() only queues
 * the disk write, and the crash this counter exists to count can kill the
 * process before that queue drains — the count would never climb, the
 * picker bounce would never fire, and a bad WebView would loop forever.
 * The same applies in reverse to reset(): a queued clear lost to a later
 * crash would resurrect a stale count and bounce a healthy launch to the
 * picker. commit() is a synchronous disk write, so reset() skips it when
 * the count is already zero — it is called on every page finish and every
 * pause, and there is nothing to persist then.
 */
object CrashTracker {

    private const val TAG = "CrashTracker"
    private const val PREF_KEY = "crash_count"
    private const val MAX_CRASHES = 3

    private var prefs: SharedPreferences? = null

    /** Called from Application.onCreate(). Counts this launch as a possible crash. */
    @JvmStatic
    fun init(context: Context) {
        // The safety net must never be the crash: a prefs read or write
        // that throws here would take down every launch before any
        // activity could offer the picker.
        try {
            prefs = context.appPrefs
            increase()
            logLine(Log.INFO, "Crash count = $count")
        } catch (t: Throwable) {
            logLine(Log.ERROR, "Crash tracker init failed", t)
        }
    }

    @JvmStatic
    fun increase() {
        // Capped at the threshold: past it the exact number carries no
        // information, and an uncapped counter only grows toward overflow.
        store((count + 1).coerceAtMost(MAX_CRASHES))
    }

    @JvmStatic
    val count: Int
        get() = try {
            // A corrupt or hand-edited value (wrong type, negative) reads
            // as zero instead of throwing ClassCastException into
            // Application.onCreate on every launch.
            (prefs?.getInt(PREF_KEY, 0) ?: 0).coerceIn(0, MAX_CRASHES)
        } catch (t: Throwable) {
            logLine(Log.ERROR, "Crash count read failed", t)
            0
        }

    @JvmStatic
    fun hasCrashes(): Boolean = count >= MAX_CRASHES

    /**
     * Resets the counter. Called after a successful page load and on a clean
     * activity destroy, so abandoned launches (no signal, swipe-away) do not
     * count as crashes.
     */
    @JvmStatic
    fun reset() {
        if (count == 0) return
        store(0)
    }

    /**
     * A log line that cannot become the crash this tracker exists
     * to count: several of these sit in failure handlers on the
     * Application.onCreate path, where a throw would take down
     * every launch before any activity could offer the picker.
     */
    private fun logLine(priority: Int, message: String, error: Throwable? = null) {
        runCatching {
            if (error == null) Log.println(priority, TAG, message)
            else Log.println(priority, TAG, message + "\n" + Log.getStackTraceString(error))
        }
    }

    /** Persists [value] synchronously; see the class doc for why not apply(). */
    private fun store(value: Int) {
        try {
            val editor = prefs?.edit() ?: return
            if (!editor.putInt(PREF_KEY, value).commit()) {
                logLine(Log.WARN, "Crash count write did not reach disk")
            }
        } catch (t: Throwable) {
            logLine(Log.ERROR, "Crash count write failed", t)
        }
    }
}
