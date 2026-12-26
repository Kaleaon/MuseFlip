package org.webgpt.app.webview

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log

/**
 * Fake "developer mode" flags provider.
 *
 * Chromium WebView queries a content provider with authority
 * `<own-package>.DeveloperModeContentProvider` for developer-mode flag
 * overrides. [Hooker.hookInstallContentProviders] installs this class under the
 * chosen WebView package's name, so we get to fabricate the answers.
 *
 * Two flags are returned as enabled:
 *  - `ignore-gpu-blocklist` forces GPU acceleration even on blocklisted drivers.
 *    Useful on Android TV and low-end devices that would otherwise fall back to
 *    software rendering.
 *  - `WebViewSurfaceControl` composites through SurfaceControl, which is faster
 *    on devices that support it.
 *
 * Chromium only ever calls `query`. The write methods answer as a
 * read-only provider (null / zero rows) instead of throwing: an
 * exception out of a content provider surfaces in the caller, and a
 * stray write probe must not be able to break the WebView process
 * that asked.
 */
class DeveloperModeContentProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        // Answer with the flags, or with an empty cursor of the same
        // shape if building the rows somehow fails: an exception out
        // of query surfaces inside the Chromium code that asked, and
        // no flag overrides is a safe answer where a crash is not.
        return try {
            val cursor = MatrixCursor(arrayOf("flagName", "flagState"), FLAGS.size)
            FLAGS.forEach { (name, enabled) -> cursor.addRow(arrayOf<Any>(name, if (enabled) 1 else 0)) }
            runCatching { Log.i(TAG, "Returning flags: $FLAGS") }
            cursor
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "Flag query failed; answering with no overrides", t) }
            MatrixCursor(arrayOf("flagName", "flagState"), 0)
        }
    }

    override fun getType(uri: Uri): String = "content"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private companion object {
        const val TAG = "DevModeContentProvider"
        val FLAGS = mapOf(
            "ignore-gpu-blocklist" to true,
            "WebViewSurfaceControl" to true
        )
    }
}
