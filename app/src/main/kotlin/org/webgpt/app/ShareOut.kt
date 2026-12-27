package org.webgpt.app

import android.app.Activity
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.Locale

private const val TAG = SiteConfig.LOG_TAG

/**
 * Largest file the page may hand over for sharing out. The data URL
 * arrives whole in memory and is decoded whole, so without a cap a
 * page could fill the phone (or kill the app with an out-of-memory
 * error) by sharing something enormous. Same ceiling the image
 * share/save path uses.
 */
private const val MAX_SHARE_FILE_BYTES = 64L * 1024 * 1024

/** Toast whose wording is read inside the guard, so a failed read cannot crash the caller. */
private fun Activity.toastRes(resId: Int, vararg args: Any) {
    runCatching { longToast(getString(resId, *args)) }
}

/** Opens the system share sheet with [text] and/or [url]. */
internal fun Activity.shareText(text: String?, url: String?) {
    val message = listOfNotNull(
        text?.takeIf { it.isNotEmpty() },
        url?.takeIf { it.isNotEmpty() },
    ).joinToString("\n")
    if (message.isEmpty()) {
        toastRes(R.string.share_nothing)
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
        runCatching { Log.e(TAG, "shareText failed", t) }
        toastRes(R.string.share_failed)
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
 * The numbering is capped: a folder that refuses every name must
 * fail the share, not spin this thread forever.
 */
private fun reserveShareFile(dir: File, name: String): File =
    synchronized(shareFileLock) {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var clash = 1
        while (!candidate.createNewFile()) {
            if (clash > 1000) throw IOException("no free share file name for $name")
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
 * The decoding runs on a background thread. Every step fails alone:
 * an oversized or unreadable file, a worker that cannot start, or a
 * share sheet that cannot open is said out loud and the app stays
 * on the page instead of closing or filling the phone.
 */
internal fun Activity.shareFile(title: String?, dataUrl: String?, fileName: String?, mime: String?) {
    runCatching { Log.i(TAG, "shareFile reached: $fileName") }
    if (dataUrl == null || !dataUrl.startsWith("data:", ignoreCase = true)) {
        toastRes(R.string.share_nothing)
        return
    }
    val comma = dataUrl.indexOf(',')
    if (comma < 0) {
        toastRes(R.string.share_nothing)
        return
    }
    // The size ceiling is the decoder's, checked before base64
    // decoding and while plain or percent-encoded data is read, so
    // an over-long payload is refused there instead of decoded into
    // memory first; the worker below turns that refusal into the
    // too-large word.

    val worker = Thread {
        try {
            // The page's type goes on the share intent as-is no
            // longer: parameters or capitals there match no
            // receiving app, so only a bare type is kept and
            // anything else falls back to the data URL's own.
            val declaredMime = FileNames.cleanMime(mime) ?: FileNames.mimeOfDataUrl(dataUrl)
            val bytes = decodeDataUrl(dataUrl, MAX_SHARE_FILE_BYTES)
            // A payload that decodes to nothing shares nothing:
            // say so instead of handing the next app an empty
            // file under a real name.
            if (bytes.isEmpty()) {
                runCatching { runOnUiThread { toastRes(R.string.share_nothing) } }
                return@Thread
            }
            // The page named the type, and its word is judged
            // by the bytes as on the network path: a blob image
            // whose type said PNG is shared as the JPEG it is,
            // a sign-in page handed over as a file is refused
            // instead of shared under that name, and bytes that
            // are not the claimed picture are refused.
            var name = FileNames.sanitizeShared(fileName?.takeIf { it.isNotEmpty() } ?: "shared_file")
            val verdict = judgeFileBytes(
                declaredMime,
                htmlNamed = name.endsWith(".html", ignoreCase = true) ||
                    name.endsWith(".htm", ignoreCase = true),
                bytes,
                minOf(bytes.size, 1024),
            )
            val realMime = when (verdict) {
                is FileBytesVerdict.Accepted -> verdict.mime
                FileBytesVerdict.WebPage -> {
                    runCatching {
                        runOnUiThread { toastRes(R.string.share_failed_webpage) }
                    }
                    return@Thread
                }
                FileBytesVerdict.NotImage -> {
                    runCatching {
                        runOnUiThread { toastRes(R.string.image_failed_not_image) }
                    }
                    return@Thread
                }
                FileBytesVerdict.WrongKind -> {
                    runCatching {
                        runOnUiThread { toastRes(R.string.file_failed_wrong_kind) }
                    }
                    return@Thread
                }
            }
            val extension = FileNames.extensionForMime(realMime)
            if (extension != null && !name.lowercase(Locale.ROOT).endsWith(".$extension")) {
                // When the bytes corrected the kind, a short
                // extension the name already carries is the
                // claimed kind's and goes, instead of stacking
                // the real one behind it ("photo.png.jpg").
                val stem = if (realMime != declaredMime) {
                    val dot = name.lastIndexOf('.')
                    if (dot > 0 && name.length - dot <= 5) {
                        name.substring(0, dot)
                    } else {
                        name
                    }
                } else {
                    name
                }
                // Sanitise again: appending the extension to a name
                // already at the length cap would push it past what a
                // folder entry holds.
                name = FileNames.sanitizeShared("$stem.$extension")
            }
            val file = reserveShareFile(CacheCleaner.sharedFilesDir(this), name)
            try {
                file.writeBytes(bytes)
            } catch (t: Throwable) {
                // A half-written copy is never shared; do not leave
                // it behind for the sweep to find days later. The
                // delete itself is guarded so it cannot mask the
                // failure that brought us here.
                runCatching { file.delete() }
                throw t
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            runCatching {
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
                        runCatching { Log.e(TAG, "shareFile intent failed", t) }
                        toastRes(R.string.share_failed)
                    }
                }
            }
        } catch (_: DataUrlTooLargeException) {
            runCatching { runOnUiThread { toastRes(R.string.share_file_too_large) } }
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "shareFile failed", t) }
            runCatching {
                runOnUiThread {
                    toastRes(R.string.share_failed_detail, t.message ?: "unknown error")
                }
            }
        }
    }
    try {
        worker.start()
    } catch (t: Throwable) {
        // A worker that cannot start must not leave the share
        // silently undone (or take the caller down with it).
        runCatching { Log.e(TAG, "shareFile worker failed to start", t) }
        toastRes(R.string.share_failed)
    }
}
