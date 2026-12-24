package org.webgpt.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/**
 * Opens [url] in the user's default browser or another handling app.
 *
 * Fail-soft (Joe, Dec 24, 2026: the phone said no browsers were available
 * and the app died): a keypad phone may have no browser at all, and no
 * failure here — missing handler, malformed URL, a handler that throws —
 * may take the app down or leave the user staring at a dead page. Returns
 * true only when something actually opened; callers that can fall back
 * (loading an http/https link in the WebView) pass
 * [showToastIfMissing] = false and show their own message instead.
 */
internal fun Context.openInBrowser(url: String, showToastIfMissing: Boolean = true): Boolean {
    val uri = try {
        Uri.parse(url)
    } catch (t: Throwable) {
        null
    }
    if (uri == null || uri.scheme.isNullOrBlank()) {
        if (showToastIfMissing) toastNoBrowser()
        return false
    }
    return try {
        startActivity(
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (t: Throwable) {
        // ActivityNotFoundException is the usual case (no browser on the
        // phone); SecurityException and friends land here too. None of
        // them is worth a crash.
        if (showToastIfMissing) toastNoBrowser()
        false
    }
}

private fun Context.toastNoBrowser() {
    try {
        Toast.makeText(this, R.string.no_browser_available, Toast.LENGTH_SHORT).show()
    } catch (t: Throwable) {
        // Even the toast must not crash the caller (dead window token etc.).
    }
}
