package org.webgpt.app

import android.app.Activity
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

private const val TAG = SiteConfig.LOG_TAG

/** Opens the system share sheet with [text] and/or [url]. */
internal fun Activity.shareText(text: String?, url: String?) {
    val message = listOfNotNull(
        text?.takeIf { it.isNotEmpty() },
        url?.takeIf { it.isNotEmpty() },
    ).joinToString("\n")
    if (message.isEmpty()) {
        longToast(getString(R.string.share_nothing))
        return
    }
    try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share_title)))
    } catch (t: Throwable) {
        // No app can take the share (or the sheet died): say so and stay
        // alive/D-pad-movable instead of crashing or vanishing silently.
        Log.e(TAG, "shareText failed", t)
        longToast(getString(R.string.share_failed))
    }
}

/** Serialises reserving a share-out file name; shares can race on threads. */
private val shareFileLock = Any()

/**
 * Reserves a fresh file for [name] in [dir], numbering clashes
 * ("report (1).pdf") instead of overwriting. The earlier share may
 * still be open in the app that received it, and replacing its bytes
 * under it would hand that app the wrong file. createNewFile makes
 * the reservation atomic, so two shares at once cannot pick one name.
 */
private fun reserveShareFile(dir: File, name: String): File =
    synchronized(shareFileLock) {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var clash = 1
        while (!candidate.createNewFile()) {
            candidate = File(dir, "$stem ($clash)$extension")
            clash++
        }
        candidate
    }

/**
 * Decodes [dataUrl] into the swept shared-files cache folder and
 * shares the file through FileProvider. It used to land in the cache
 * root under whatever name the page sent, where the sweep only
 * removes the app's own prefixed files — so every shared file stayed
 * forever, and sharing the same name twice overwrote the first copy.
 * The decoding runs on a background thread.
 */
internal fun Activity.shareFile(title: String?, dataUrl: String?, fileName: String?, mime: String?) {
    Log.i(TAG, "shareFile reached: $fileName")
    if (dataUrl == null || !dataUrl.startsWith("data:")) {
        longToast(getString(R.string.share_nothing))
        return
    }
    val comma = dataUrl.indexOf(',')
    if (comma < 0) {
        longToast(getString(R.string.share_nothing))
        return
    }

    Thread {
        try {
            val realMime = if (mime != null && mime.contains('/')) mime else FileNames.mimeOfDataUrl(dataUrl)
            val extension = FileNames.extensionForMime(realMime)
            var name = FileNames.sanitizeShared(fileName?.takeIf { it.isNotEmpty() } ?: "shared_file")
            if (extension != null && !name.lowercase(Locale.ROOT).endsWith(".$extension")) {
                // Sanitise again: appending the extension to a name
                // already at the length cap would push it past what a
                // folder entry holds.
                name = FileNames.sanitizeShared("$name.$extension")
            }
            val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
            val file = reserveShareFile(CacheCleaner.sharedFilesDir(this), name)
            try {
                file.writeBytes(bytes)
            } catch (t: Throwable) {
                // A half-written copy is never shared; do not leave
                // it behind for the sweep to find days later.
                file.delete()
                throw t
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            runOnUiThread {
                try {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = realMime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (!title.isNullOrEmpty()) putExtra(Intent.EXTRA_TEXT, title)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(
                        Intent.createChooser(send, getString(R.string.share_title))
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "shareFile intent failed", t)
                    longToast(getString(R.string.share_failed))
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "shareFile failed", t)
            runOnUiThread {
                longToast(getString(R.string.share_failed_detail, t.message ?: "unknown error"))
            }
        }
    }.start()
}
