package org.webgpt.app

import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Share/save dialog for images in the WebView.
 *
 * On a keypad phone there is no long-press: highlight an image with D-pad
 * Left/Right and press Center, or use Image actions in the softkey menu
 * (largest image on screen). Touch devices can still long-press. Either
 * way the dialog offers two actions: share the image
 * through the system chooser, or save it into the public Download folder. http(s)
 * images are fetched natively with the WebView's cookies, because the URL usually
 * needs the logged-in session. data: images are decoded in place, and blob: images
 * are read by the page and handed over through the bridge.
 *
 * Long-press and dialog callbacks run on the UI thread. Network and disk work
 * runs on a worker thread, and toasts and the chooser are posted back to the UI thread.
 */
internal class ImageActions(private val activity: MainActivity) {

    private val folder = DownloadFolder(activity)

    fun attachTo(webView: WebView) {
        // Attaching is decoration on the D-pad path (Center/menu open
        // the same dialog); a WebView already going away must not
        // take the page with it, and a hit test that cannot answer
        // simply is not an image long-press.
        runCatching {
            webView.setOnLongClickListener {
                val imageUrl = runCatching {
                    val result = webView.hitTestResult
                    if (result.type == WebView.HitTestResult.IMAGE_TYPE) result.extra else null
                }.getOrNull()
                if (!imageUrl.isNullOrEmpty()) {
                    showDialog(imageUrl)
                    true
                } else {
                    false
                }
            }
        }
    }

    /** Also opened from the D-pad menu (no long-press on a keypad phone). */
    internal fun showDialog(imageUrl: String) {
        // Building or showing this dialog can fail on a window that
        // just went away; that must say so and leave the page up,
        // not close the app on the Center press that opened it.
        if (activity.isFinishing || activity.isDestroyed) return
        val view = try {
            activity.layoutInflater.inflate(R.layout.dialog_image_actions, null)
        } catch (t: Throwable) {
            Log.e(TAG, "image actions dialog failed to build", t)
            toastRes(R.string.image_actions_failed, long = true)
            return
        }
        val dialog = try {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.image_actions_title)
                .setView(view)
                .create()
        } catch (t: Throwable) {
            Log.e(TAG, "image actions dialog failed to build", t)
            toastRes(R.string.image_actions_failed, long = true)
            return
        }

        fun share() {
            runCatching { dialog.dismiss() }
            toastRes(R.string.image_loading_share)
            runCatching { shareImage(imageUrl) }.onFailure {
                Log.e(TAG, "image share failed to start", it)
                toastRes(R.string.image_failed_detail, it.message, long = true)
            }
        }
        fun download() {
            runCatching { dialog.dismiss() }
            toastRes(R.string.image_downloading)
            runCatching { downloadImage(imageUrl) }.onFailure {
                Log.e(TAG, "image download failed to start", it)
                toastRes(R.string.image_failed_detail, it.message, long = true)
            }
        }
        val shareButton = runCatching { view.findViewById<View>(R.id.action_share) }.getOrNull()
        val downloadButton = runCatching { view.findViewById<View>(R.id.action_download) }.getOrNull()
        runCatching { shareButton?.setOnClickListener { share() } }
        runCatching { downloadButton?.setOnClickListener { download() } }
        try {
            dialog.show()
        } catch (t: Throwable) {
            Log.e(TAG, "image actions dialog failed to show", t)
            toastRes(R.string.image_actions_failed, long = true)
            return
        }
        // One combined key listener (a second setOnKeyListener would
        // replace the first): 1 shares and 2 saves, matching the
        // numbers in the row labels and the number keys Settings
        // and the WebView manager answer, so neither action needs
        // a D-pad walk from the other; right softkey and Escape
        // still cancel, exactly as cancelOnRightSoftkey did here.
        // Home and Page Up land focus on Share and End and Page
        // Down on Download, the ends habit Settings and the
        // WebView picker teach, without doing either — Center
        // remains the press that shares or saves, so a stray
        // keyboard key cannot send the image anywhere. Plain
        // keys only: a modified Home or Page key belongs to the
        // system or a keyboard macro, handed back untouched.
        // The side volume keys walk Share/Save like D-pad Up/Down
        // (volumeFocusStep, repeats counting, the layout's explicit
        // nextFocus chain honoured) — this dialog's own listener was
        // the last native window where they still adjusted a volume
        // nothing was using. Sounding voice/read-aloud keeps them
        // volume keys, inside volumeFocusStep, as everywhere else.
        runCatching { dialog.setOnKeyListener { _, keyCode, event ->
            if (modifiedActivationKey(dialog.currentFocus, keyCode, event)) {
                // Modified Center, Enter or Space shares and
                // saves nothing through the focused row.
                true
            } else if (chatKeysBehindDialog(activity, keyCode, event)) {
                true
            } else if (volumeFocusStep(dialog.currentFocus, shareButton, keyCode, event)) {
                true
            } else if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) {
                false
            } else if (!event.isPlainKey) {
                // A modified 1 or 2 is a keyboard chord, not the
                // printed row: it must not share or save the image,
                // and a modified right softkey or Escape must not
                // cancel. Handed back untouched.
                false
            } else when (keyCode) {
                // Number-pad 1 and 2 answer the same printed rows.
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> { share(); true }
                KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> { download(); true }
                KeyEvent.KEYCODE_MOVE_HOME,
                KeyEvent.KEYCODE_PAGE_UP -> {
                    if (event.isCtrlPressed || event.isAltPressed ||
                        event.isMetaPressed || event.isShiftPressed
                    ) {
                        false
                    } else {
                        runCatching { shareButton?.requestFocus() }
                        true
                    }
                }
                KeyEvent.KEYCODE_MOVE_END,
                KeyEvent.KEYCODE_PAGE_DOWN -> {
                    if (event.isCtrlPressed || event.isAltPressed ||
                        event.isMetaPressed || event.isShiftPressed
                    ) {
                        false
                    } else {
                        runCatching { downloadButton?.requestFocus() }
                        true
                    }
                }
                KeyEvent.KEYCODE_SOFT_RIGHT,
                KeyEvent.KEYCODE_ESCAPE -> { runCatching { dialog.cancel() }; true }
                else -> false
            }
        } }
        // Keypad: land focus on the first action so Center works at once.
        runCatching { shareButton?.requestFocus() }
    }

    // ---- share ----------------------------------------------------------------------------

    /** Fetches [url] into the cache directory, then opens the share chooser. */
    private fun shareImage(url: String) {
        val trimmed = url.trim()
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            shareDataUrl(trimmed)
            return
        }
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            shareBlobImage(trimmed)
            return
        }
        fetchImage("image-share", url) { connection, mime, body ->
            val extension = FileNames.extensionForMime(mime) ?: DEFAULT_EXTENSION
            val file = File(activity.cacheDir, "shared_image_${System.currentTimeMillis()}.$extension")
            // Same rule as saving: a stream that ends short of
            // the declared length is a partial picture, not a
            // share. Null beside a content encoding, whose
            // header counts encoded bytes.
            val expected = connection.declaredBodyLength()
            // As in Downloads: a checksum the server named is
            // checked over the bytes copied, so a right-sized
            // wrong picture is not shared as the real one.
            val digestCheck = BodyDigestCheck.of(connection)
            try {
                val total = body.use { input ->
                    FileOutputStream(file).use { copyCapped(input, it, digestCheck) }
                }
                if (total < 0) {
                    runCatching { file.delete() }
                    toastRes(R.string.image_too_large, long = true)
                    return@fetchImage
                }
                // No image is zero bytes: an empty answer (a 204,
                // a dropped body) shared as a .png would hand the
                // receiving app a file that opens as nothing.
                if (total == 0L) {
                    runCatching { file.delete() }
                    toastRes(R.string.image_empty, long = true)
                    return@fetchImage
                }
                if (expected != null && total != expected) {
                    Log.e(TAG, "Shared image truncated: $total of $expected bytes")
                    runCatching { file.delete() }
                    toastRes(R.string.download_incomplete, long = true)
                    return@fetchImage
                }
                if (!digestCheck.matches()) {
                    Log.e(TAG, "Shared image checksum mismatch")
                    runCatching { file.delete() }
                    toastRes(R.string.download_checksum_failed, long = true)
                    return@fetchImage
                }
            } catch (t: Throwable) {
                runCatching { file.delete() }
                throw t
            }
            postToUi { shareFile(file, mime) }
        }
    }

    /** Decodes an inline data: image into the cache directory, then opens the share chooser. */
    private fun shareDataUrl(dataUrl: String) {
        val worker = try {
            thread(name = "image-share-data") {
            try {
                val declared = FileNames.mimeOfDataUrl(dataUrl)
                    .takeIf { it.startsWith("image/") }
                // Base64 or written-out text (an inline SVG): the
                // header decides, and the decoder holds the size
                // ceiling before and while it reads.
                val bytes = decodeDataUrl(dataUrl, MAX_IMAGE_BYTES)
                if (bytes.isEmpty()) {
                    toastRes(R.string.image_empty, long = true)
                    return@thread
                }
                // The header's word is judged by the bytes, as
                // in the network fetch: a JPEG inline under a
                // .png name is shared as the JPEG it is, and
                // bytes that are not the declared picture at
                // all are refused instead of shared.
                val mime = resolveImageMime(
                    declared, bytes, minOf(bytes.size, 512),
                )
                if (mime == null) {
                    toastRes(R.string.image_failed_not_image, long = true)
                    return@thread
                }
                val extension = FileNames.extensionForMime(mime) ?: DEFAULT_EXTENSION
                val file = File(activity.cacheDir, "shared_image_${System.currentTimeMillis()}.$extension")
                try {
                    FileOutputStream(file).use { it.write(bytes) }
                } catch (t: Throwable) {
                    runCatching { file.delete() }
                    throw t
                }
                postToUi { shareFile(file, mime) }
            } catch (_: DataUrlTooLargeException) {
                toastRes(R.string.image_too_large, long = true)
            } catch (t: Throwable) {
                Log.e(TAG, "inline image share failed", t)
                toastRes(R.string.image_failed_detail, t.message, long = true)
            }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "inline image share could not start", t)
            toastRes(R.string.image_failed_detail, t.message, long = true)
            return
        }
        worker
    }

    /**
     * A blob: URL only exists inside the page, so the page reads it and hands the bytes back as a
     * data URL through the bridge's existing `shareFile`, which writes the cache file and opens the
     * chooser (`Activity.shareFile` in ShareOut.kt). Conversation images may be blob: URLs.
     * The bridge call has no failure callback: if the page cannot read the blob, nothing more
     * happens after the "Loading image to share..." toast.
     */
    private fun shareBlobImage(blobUrl: String) {
        val webView = activity.webViewOrNull
        if (webView == null) {
            toastRes(R.string.image_failed_page_not_ready, long = true)
            return
        }
        runCatching { webView.evaluateJavascript(blobShareScript(blobUrl), null) }
            .onFailure {
                Log.e(TAG, "blob image share failed to ask the page", it)
                toastRes(R.string.image_failed_page_not_ready, long = true)
            }
    }

    private fun blobShareScript(blobUrl: String): String {
        val bridge = WebAppBridge.NAME
        return """
            (function () {
              try {
                fetch(${JSONObject.quote(blobUrl)})
                  .then(function (r) { return r.blob(); })
                  .then(function (b) {
                    var fr = new FileReader();
                    fr.onloadend = function () {
                      try {
                        if (window.$bridge && $bridge.shareFile) {
                          $bridge.shareFile(
                            '',
                            String(fr.result),
                            ${JSONObject.quote(SiteConfig.IMAGE_FILE_PREFIX)} + Date.now(),
                            String((b && b.type) || '')
                          );
                        }
                      } catch (e) {}
                    };
                    fr.readAsDataURL(b);
                  })
                  .catch(function () {});
              } catch (e) {}
            })();
        """.trimIndent()
    }

    private fun shareFile(file: File, mime: String) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val title = runCatching { activity.getString(R.string.share_title) }.getOrNull()
            activity.startActivity(Intent.createChooser(send, title))
        } catch (t: Throwable) {
            Log.e(TAG, "shareFile failed", t)
            toastRes(R.string.share_failed_detail, t.message, long = true)
        }
    }

    // ---- download -------------------------------------------------------------------------

    /** Fetches [url] and saves it into the public Download folder. */
    private fun downloadImage(url: String) {
        // data: and blob: images have no network URL. The download pipeline already decodes them.
        // The menu has already shown "Downloading image...", so the pipeline skips its own start
        // toasts: the user sees that one and then "Saved to Download/...".
        val trimmed = url.trim()
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            val extension = FileNames.extensionForMime(FileNames.mimeOfDataUrl(trimmed)) ?: DEFAULT_EXTENSION
            activity.downloads.handleBlobDownload(
                "${SiteConfig.IMAGE_FILE_PREFIX}${System.currentTimeMillis()}.$extension",
                trimmed,
                announceStart = false,
            )
            return
        }
        if (trimmed.startsWith("blob:", ignoreCase = true)) {
            val webView = activity.webViewOrNull
            if (webView != null) {
                // The disposition only carries the name; the extension is fixed from the payload's MIME type.
                val disposition = "attachment; filename=\"${SiteConfig.IMAGE_FILE_PREFIX}${System.currentTimeMillis()}\""
                activity.downloads.downloadBlobUrl(webView, trimmed, disposition, null, announceStart = false)
            } else {
                toastRes(R.string.image_failed_page_not_ready, long = true)
            }
            return
        }
        activity.downloads.withStoragePermission { fetchAndSaveImage(url) }
    }

    private fun fetchAndSaveImage(url: String) {
        fetchImage("image-download", url) { connection, mime, body ->
            val extension = FileNames.extensionForMime(mime) ?: DEFAULT_EXTENSION
            val fileName = "${SiteConfig.IMAGE_FILE_PREFIX}${System.currentTimeMillis()}.$extension"
            // Same rule as file downloads: a stream that ends short of
            // the declared length, or a write that dies partway, removes
            // the partial image instead of saving a broken one.
            // Null beside a content encoding, whose header counts
            // encoded bytes; the cap in copyCapped still applies.
            val expected = connection.declaredBodyLength()
            val digestCheck = BodyDigestCheck.of(connection)
            var target: DownloadFolder.Target? = null
            try {
                val opened = folder.open(fileName, mime)
                target = opened
                val total = body.use { input ->
                    opened.stream.use { copyCapped(input, it, digestCheck) }
                }
                if (total < 0) {
                    runCatching { folder.discard(opened) }
                    target = null
                    toastRes(R.string.image_too_large, long = true)
                    return@fetchImage
                }
                if (total == 0L) {
                    runCatching { folder.discard(opened) }
                    target = null
                    toastRes(R.string.image_empty, long = true)
                    return@fetchImage
                }
                if (expected != null && total != expected) {
                    Log.e(TAG, "Image truncated: $total of $expected bytes ($fileName)")
                    runCatching { folder.discard(opened) }
                    target = null
                    toastRes(R.string.download_incomplete, long = true)
                    return@fetchImage
                }
                if (!digestCheck.matches()) {
                    Log.e(TAG, "Image checksum mismatch ($fileName)")
                    runCatching { folder.discard(opened) }
                    target = null
                    toastRes(R.string.download_checksum_failed, long = true)
                    return@fetchImage
                }
                runCatching { folder.scanLegacy(opened.legacyFile, mime) }
                toastRes(R.string.download_saved, opened.displayName, long = true)
            } catch (t: Throwable) {
                target?.let { runCatching { folder.discard(it) } }
                throw t
            }
        }
    }

    // ---- shared fetch ---------------------------------------------------------------------

    /**
     * Requests [url] on a worker thread with the WebView's cookies and calls
     * [onImage] with the open connection, the image MIME type and the body
     * stream (already peeked at and rewound). HTTP errors, web
     * pages in place of an image and exceptions are reported as toasts and never
     * reach [onImage].
     */
    private fun fetchImage(
        threadName: String,
        url: String,
        onImage: (connection: HttpURLConnection, mime: String, body: InputStream) -> Unit,
    ) {
        // Both are read on the UI thread, where WebView and CookieManager are safe to use.
        // A cookie or user-agent read that cannot answer falls back
        // to fetching without it instead of killing the share/save.
        val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val userAgent = runCatching {
            activity.webViewOrNull?.settings?.userAgentString
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: SiteConfig.USER_AGENT

        val worker = try {
            thread(name = threadName) {
            var connection: HttpURLConnection? = null
            try {
                connection = openConnection(url, cookies, userAgent)
                val code = connection.responseCode
                // 204/205 carry no body by design: no picture
                // arrived, whatever a stray body might claim.
                if (code == 204 || code == 205) {
                    toastRes(R.string.image_empty, long = true)
                    return@thread
                }
                // Whole-body statuses only, as in Downloads: a
                // refused redirect's body is a redirect page, a
                // 206 is one range of the picture whose length
                // matches the slice, and the other 2xx answers
                // are status or delta bodies — none is the
                // image. A declared range beside a whole-body
                // status is a piece too.
                if (!isWholeBodyStatus(code) || connection.declaresPartialBody()) {
                    // A server that named a wait (429/503 with
                    // Retry-After, a spent rate limit) says how
                    // long in the failure itself, as in
                    // Downloads, instead of only the code.
                    val wait = connection.retryWait()
                    if (wait != null) {
                        val waitWords = runCatching {
                            activity.resources.getQuantityString(
                                wait.pluralsRes, wait.quantity, wait.quantity
                            )
                        }.getOrNull() ?: wait.english
                        toastRes(R.string.image_failed_retry, code, waitWords, long = true)
                    } else {
                        toastRes(R.string.image_failed_http, code, long = true)
                    }
                    return@thread
                }
                // Bare type only: parameters or a malformed token
                // must not reach the share intent or MediaStore.
                val declared = FileNames.cleanMime(connection.contentType)
                // A web page in place of an image is an expired link or a login redirect.
                if (declared == "text/html") {
                    Log.e(TAG, "Image request got an HTML interstitial: $url")
                    toastRes(R.string.image_failed_webpage, long = true)
                    return@thread
                }
                // The same answer in another dress — a JSON or
                // text error, an XML or script body — is not the
                // picture either; relabelling it image/png would
                // share or save the error under a picture name.
                // Generic binary types still pass: real images
                // are served under those, and the bytes decide.
                if (FileNames.isClearlyNotImageMime(declared)) {
                    Log.e(TAG, "Image request got $declared instead of an image: $url")
                    toastRes(R.string.image_failed_not_image, long = true)
                    return@thread
                }
                // A declared size past the cap is refused before
                // any cache or Download file is opened; an
                // undeclared or understated one is caught by
                // counting in copyCapped, as in Downloads.
                val expected = connection.declaredBodyLength()
                if (expected != null && expected > MAX_IMAGE_BYTES) {
                    Log.e(TAG, "Image too large: $expected bytes ($url)")
                    toastRes(R.string.image_too_large, long = true)
                    return@thread
                }
                // Generic binary types pass the checks above, as
                // real images are served under them; the bytes
                // decide. A sign-in page under such a type, no
                // type, or the picture's own declared type is
                // refused here, before any cache or Download
                // file opens, instead of being shared or saved
                // under a picture name. Only an SVG — XML that
                // can carry page tags of its own — is taken at
                // its word.
                val body = connection.decodedBodyStream().peekBodyPrefix()
                if (webPageCheckApplies(declared) &&
                    looksLikeWebPage(body.prefix, body.prefixLength)
                ) {
                    Log.e(TAG, "Image request got a web page under a generic type: $url")
                    runCatching { body.stream.close() }
                    toastRes(R.string.image_failed_webpage, long = true)
                    return@thread
                }
                // The declared type is the server's word: a JPEG
                // under the generic binary type was shared and
                // saved as a .png, and a JSON error dressed as
                // image/png was saved under a picture name. The
                // first bytes name the kind instead — a known
                // signature wins over the label, and a body that
                // is not the declared kind at all is refused
                // before any file opens.
                val mime = resolveImageMime(declared, body.prefix, body.prefixLength)
                if (mime == null) {
                    Log.e(TAG, "Image request got $declared bytes that are not that image: $url")
                    runCatching { body.stream.close() }
                    toastRes(R.string.image_failed_not_image, long = true)
                    return@thread
                }
                onImage(connection, mime, body.stream)
            } catch (t: Throwable) {
                Log.e(TAG, "image request failed", t)
                toastRes(R.string.image_failed_detail, t.message, long = true)
            } finally {
                runCatching { connection?.disconnect() }
            }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "image request could not start", t)
            toastRes(R.string.image_failed_detail, t.message, long = true)
            return
        }
        worker
    }

    /**
     * Copies at most [MAX_IMAGE_BYTES]; returns the byte count, or
     * -1 as soon as the stream passes the cap, so a mislabelled or
     * endless image cannot fill the cache or the Download folder.
     */
    private fun copyCapped(
        input: InputStream,
        output: OutputStream,
        digestCheck: BodyDigestCheck,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            // A zero-byte read with more promised would spin this
            // worker for good, as in Downloads; call it a stall.
            if (read == 0) throw java.io.IOException("image download stalled")
            total += read
            if (total > MAX_IMAGE_BYTES) return -1
            digestCheck.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
    }

    /** Posts to the UI thread; a window already gone drops the step. */
    private fun postToUi(block: () -> Unit) {
        runCatching { activity.runOnUiThread { runCatching(block) } }
    }

    private fun openConnection(url: String, cookies: String?, userAgent: String): HttpURLConnection =
        openHttpFollowingRedirects(url, userAgent, cookies, "image/*,*/*")

    /** Shows a toast from any thread; the word must not crash the work. */
    private fun toast(message: String, long: Boolean = false) {
        postToUi {
            Toast.makeText(
                activity, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** Reads the wording inside the guard, so it cannot crash the work either. */
    private fun toastRes(resId: Int, vararg args: Any?, long: Boolean = false) {
        val message = runCatching { activity.getString(resId, *args) }.getOrNull() ?: return
        toast(message, long)
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG

        /** Ceiling for one shared/saved image; past it the partial is dropped. */
        const val MAX_IMAGE_BYTES = 64L * 1024 * 1024

        /** Used when the server names no image type, as in the Java original. */
        const val DEFAULT_MIME = "image/png"
        const val DEFAULT_EXTENSION = "png"
    }
}
