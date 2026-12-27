package org.webgpt.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import kotlin.concurrent.thread

/**
 * Everything that saves a file into the device's Download folder.
 *
 * Three kinds of download reach the WebView's download listener:
 * - data: URLs carry the whole payload, so they are decoded and saved directly;
 * - blob: URLs only exist inside the page, so the page reads them and hands the
 *   bytes to [WebAppBridge], which calls back into [handleBlobResult] or
 *   [handleBlobDownload];
 * - http(s) URLs are fetched natively with the WebView's cookies.
 *
 * Callbacks from the bridge and from the WebView arrive on the UI thread. The
 * actual saving runs on a worker thread.
 */
internal class Downloads(private val activity: MainActivity) {

    /** Reassembles large exports that the page sends in pieces. */
    val blobTransfers = BlobTransfers()

    private class PendingDownload(
        val url: String,
        val userAgent: String?,
        val contentDisposition: String?,
        val mimeType: String?,
    )

    /**
     * A blob: download waiting for the page to answer. [announceStart] carries the caller's
     * choice to the answer, which arrives later through [handleBlobResult].
     */
    private class PendingBlob(val filename: String, val announceStart: Boolean)

    private val folder = DownloadFolder(activity)

    /**
     * The save that waits for the storage permission (Android 9 and below). One slot:
     * it is cleared on every outcome, and a newer request replaces an older one.
     */
    private var pendingSave: (() -> Unit)? = null
    private var pendingBlob: PendingBlob? = null

    private val saveLock = Any()
    private var lastSaveAt = -DEDUP_WINDOW_MS
    private var lastSaveLength = -1

    /** When the bridge last delivered a blob, to suppress the dead-URL fallback. */
    @Volatile
    private var lastBridgeSaveAt = -FALLBACK_SUPPRESS_MS

    fun attachTo(webView: WebView) {
        // A WebView already being torn down must not take the page with it
        // just because downloads were being wired up.
        runCatching {
            webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                // The listener runs on the UI thread inside the WebView's
                // callback; nothing it does may throw back into the page.
                runCatching {
                    onDownloadRequested(webView, url, userAgent, contentDisposition, mimeType)
                }.onFailure {
                    Log.e(TAG, "download request failed", it)
                    toastRes(R.string.download_start_failed, long = true)
                }
            }
        }.onFailure { Log.e(TAG, "attaching download listener failed", it) }
    }

    private fun onDownloadRequested(
        webView: WebView,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
    ) {
        if (url.isNullOrEmpty()) return
        // A data: URL is the whole payload, so only its start goes to the log.
        Log.i(TAG, "Download requested: ${url.take(LOG_URL_CHARS)} (mime: $mimeType)")
        when {
            url.startsWith("data:", ignoreCase = true) ->
                handleBlobDownload(FileNames.fromDownload(url, contentDisposition, mimeType), url)

            url.startsWith("blob:") -> {
                // The bridge may have saved this blob already. Fetching the dead
                // URL again would only add failure toasts after a good save.
                if (SystemClock.elapsedRealtime() - lastBridgeSaveAt < FALLBACK_SUPPRESS_MS) {
                    Log.i(TAG, "blob fallback suppressed")
                } else {
                    downloadBlobUrl(webView, url, contentDisposition, mimeType)
                }
            }

            else -> startDownload(PendingDownload(url, userAgent, contentDisposition, mimeType))
        }
    }

    // ---- blob: and data: URLs ----------------------------------------------------------

    /**
     * Reads a blob: URL through in-page JavaScript and receives the bytes as a data
     * URL on the bridge. This still works after the site called revokeObjectURL(),
     * because the injected hook delays the real revocation.
     *
     * With [announceStart] false the "Downloading..." toasts are skipped. The image menu
     * passes false because it has already shown "Downloading image...".
     */
    internal fun downloadBlobUrl(
        webView: WebView,
        blobUrl: String,
        contentDisposition: String?,
        mimeType: String?,
        announceStart: Boolean = true,
    ) {
        // Also reached from the image dialog; naming the file may not
        // throw back into whichever caller asked for the download.
        runCatching { downloadBlobUrlInner(webView, blobUrl, contentDisposition, mimeType, announceStart) }
            .onFailure {
                Log.e(TAG, "blob download failed to start", it)
                toastRes(R.string.download_start_failed, long = true)
            }
    }

    private fun downloadBlobUrlInner(
        webView: WebView,
        blobUrl: String,
        contentDisposition: String?,
        mimeType: String?,
        announceStart: Boolean,
    ) {
        if (announceStart) toastRes(R.string.download_starting)
        // A blob: URL carries no file name and the disposition is usually missing.
        // The extension is fixed later from the payload's MIME type.
        val filename = if (!contentDisposition.isNullOrEmpty()) {
            FileNames.fromDownload(blobUrl, contentDisposition, mimeType)
        } else {
            "download_${System.currentTimeMillis()}"
        }
        val pending = PendingBlob(filename, announceStart)
        pendingBlob = pending
        // Asking the page for the bytes can fail outright when its WebView
        // is being torn down; that is a failed download, not a closed app,
        // and no timeout is left armed for a fetch that never started.
        val asked = runCatching {
            webView.evaluateJavascript(blobFetchScript(blobUrl), null)
            // If the bridge never answers (page navigated away, renderer killed), give up.
            webView.postDelayed({
                if (pendingBlob === pending) {
                    pendingBlob = null
                    toastRes(R.string.download_blob_timeout, long = true)
                }
            }, BLOB_TIMEOUT_MS)
        }
        if (asked.isFailure) {
            if (pendingBlob === pending) pendingBlob = null
            Log.e(TAG, "asking page for blob failed", asked.exceptionOrNull())
            toastRes(R.string.download_blob_failed, long = true)
        }
    }

    private fun blobFetchScript(blobUrl: String): String {
        val bridge = WebAppBridge.NAME
        return """
            (function () {
              function fail() {
                try { window.$bridge && $bridge.onBlobFailed && $bridge.onBlobFailed(); } catch (e) {}
              }
              try {
                fetch(${JSONObject.quote(blobUrl)})
                  .then(function (r) { return r.blob(); })
                  .then(function (b) {
                    var fr = new FileReader();
                    fr.onloadend = function () {
                      try {
                        if (window.$bridge && $bridge.onBlobResult) { $bridge.onBlobResult(String(fr.result)); }
                        else { fail(); }
                      } catch (e) { fail(); }
                    };
                    fr.onerror = fail;
                    fr.readAsDataURL(b);
                  })
                  .catch(fail);
              } catch (e) { fail(); }
            })();
        """.trimIndent()
    }

    /** The page delivered the bytes of the blob requested in [downloadBlobUrl]. */
    fun handleBlobResult(dataUrl: String) {
        val pending = pendingBlob ?: return
        pendingBlob = null
        handleBlobDownload(pending.filename, dataUrl, pending.announceStart)
    }

    /** The in-page fetch of the blob failed. */
    fun handleBlobFailed() {
        if (pendingBlob == null) return
        pendingBlob = null
        toastRes(R.string.download_blob_failed, long = true)
    }

    /**
     * A file arriving in pieces was dropped whole — a piece did not fit, the
     * size cap was reached, or too many were already under way — so nothing
     * was saved. Said once per failed transfer, never per piece.
     */
    fun handleBlobTransferRejected() {
        toastRes(R.string.download_blob_rejected, long = true)
    }

    /**
     * Saves a payload that arrived as a data URL (base64 from the bridge,
     * plain or percent-encoded from a page) under the suggested [name]. The extension is corrected from the payload's real MIME
     * type, since exports such as PDF, Word and Markdown often come without one.
     * With [announceStart] false the "Downloading <name>..." toast is skipped; the final
     * "Saved to Download/<name>" toast always appears.
     */
    fun handleBlobDownload(name: String?, dataUrl: String?, announceStart: Boolean = true) {
        // Bridge and listener callbacks land here on the UI thread; a name
        // or payload the helpers choke on drops this download, not the app.
        runCatching { handleBlobDownloadInner(name, dataUrl, announceStart) }
            .onFailure {
                Log.e(TAG, "blob download failed to start", it)
                toastRes(R.string.download_start_failed, long = true)
            }
    }

    private fun handleBlobDownloadInner(name: String?, dataUrl: String?, announceStart: Boolean) {
        if (dataUrl == null || !dataUrl.startsWith("data:", ignoreCase = true)) return
        val comma = dataUrl.indexOf(',')
        if (comma < 0) return

        // The anchor-click hook and the download listener can deliver the same blob.
        if (isRecentDuplicate(dataUrl.length)) {
            Log.i(TAG, "blob duplicate skipped: $name")
            return
        }
        Log.i(TAG, "blob download reached: $name")
        lastBridgeSaveAt = SystemClock.elapsedRealtime()

        val mime = FileNames.mimeOfDataUrl(dataUrl)
        val baseName = FileNames.sanitize(name?.takeIf { it.isNotEmpty() } ?: "download_${System.currentTimeMillis()}")
        val filename = withMimeExtension(baseName, mime)
        if (announceStart) toastRes(R.string.download_named, filename)
        withStoragePermission { saveDataUrl(dataUrl, filename, mime) }
    }

    private fun isRecentDuplicate(length: Int): Boolean = synchronized(saveLock) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSaveAt < DEDUP_WINDOW_MS && length == lastSaveLength) return true
        lastSaveAt = now
        lastSaveLength = length
        false
    }

    private fun saveDataUrl(dataUrl: String, fileName: String, mime: String) {
        startWorker("blob-save") {
            var target: DownloadFolder.Target? = null
            try {
                // Decoding holds the whole payload twice over; the
                // decoder refuses a payload past the cap before or
                // while reading it, instead of dying in the decoder
                // or filling the phone. The header picks the shape:
                // base64 from the bridge, plain or percent-encoded
                // text from a page download.
                val bytes = decodeDataUrl(dataUrl, MAX_DOWNLOAD_BYTES)
                // An export that decodes to nothing is not a file;
                // saving it would leave an empty namesake that
                // looks like the download and opens as nothing.
                if (bytes.isEmpty()) {
                    toastRes(R.string.download_empty, long = true)
                    return@startWorker
                }
                // The page named the type, and its word is judged
                // by the bytes as on the network path: a sign-in
                // page handed over as a PDF is refused instead of
                // saved under the export's name, a JPEG blob typed
                // as PNG lands under its real kind, and bytes
                // that are not the claimed picture are refused.
                val verdict = judgeFileBytes(
                    FileNames.cleanMime(mime),
                    htmlNamed = fileName.endsWith(".html", ignoreCase = true) ||
                        fileName.endsWith(".htm", ignoreCase = true),
                    bytes,
                    minOf(bytes.size, 1024),
                )
                val effectiveMime = when (verdict) {
                    is FileBytesVerdict.Accepted -> verdict.mime
                    FileBytesVerdict.WebPage -> {
                        toastRes(
                            R.string.download_failed_handed_webpage,
                            long = true,
                        )
                        return@startWorker
                    }
                    FileBytesVerdict.NotImage -> {
                        toastRes(R.string.image_failed_not_image, long = true)
                        return@startWorker
                    }
                    FileBytesVerdict.WrongKind -> {
                        toastRes(R.string.file_failed_wrong_kind, long = true)
                        return@startWorker
                    }
                }
                val effectiveName = withMimeExtension(fileName, effectiveMime)
                val opened = folder.open(effectiveName, knownMime(effectiveMime))
                target = opened
                opened.stream.use { it.write(bytes) }
                folder.scanLegacy(opened.legacyFile, effectiveMime)
                toastRes(R.string.download_saved, opened.displayName, long = true)
            } catch (_: DataUrlTooLargeException) {
                toastRes(R.string.download_too_large, long = true)
            } catch (t: Throwable) {
                // A write that died partway (full storage, say) leaves a
                // broken file that looks like the export; remove it. A
                // payload too large to decode dies the same way instead
                // of killing the worker with no word at all.
                target?.let { runCatching { folder.discard(it) } }
                Log.e(TAG, "saving blob failed", t)
                toastRes(R.string.download_failed_detail, t.message, long = true)
            }
        }
    }

    // ---- http(s) downloads --------------------------------------------------------------

    private fun startDownload(download: PendingDownload) = withStoragePermission {
        val fileName = FileNames.fromDownload(download.url, download.contentDisposition, download.mimeType)
        toastRes(R.string.download_colon_named, fileName)
        // Cookies make the fetch signed-in; a cookie store that cannot be
        // read still tries without them (a login page in answer is caught
        // and reported) instead of losing the download outright.
        val cookies = runCatching {
            CookieManager.getInstance().getCookie(download.url)
        }.getOrNull()
        startWorker("download") {
            downloadBlocking(download, cookies, fileName)
        }
    }

    /** Starts a save worker; a thread that cannot start is a failed download. */
    private fun startWorker(name: String, work: () -> Unit) {
        runCatching { thread(name = name) { work() } }
            .onFailure {
                Log.e(TAG, "starting download worker failed", it)
                toastRes(R.string.download_start_failed, long = true)
            }
    }

    /**
     * Runs [action] once the app may write into the Download folder. From Android 10
     * the folder needs no permission. On Android 9 and below the action waits for the
     * user's answer to the prompt: it runs on yes, and a denial shows a toast instead.
     * Call it on the UI thread, before any file is touched.
     */
    fun withStoragePermission(action: () -> Unit) {
        // A permission check that itself fails answers not-granted, so the
        // ask below is the path taken instead of a throw on the UI thread.
        val granted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            runCatching {
                ContextCompat.checkSelfPermission(
                    activity, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        if (granted) {
            runSave(action)
            return
        }
        pendingSave = action
        // An ask that cannot open must not strand the pending save where a
        // later unrelated answer could run it cold.
        runCatching {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                RequestCodes.STORAGE_FOR_DOWNLOAD,
            )
        }.onFailure {
            pendingSave = null
            Log.e(TAG, "asking storage permission failed", it)
            toastRes(R.string.download_cancelled_storage, long = true)
        }
    }

    /** Runs a save that may start; starting it may not close the app. */
    private fun runSave(action: () -> Unit) {
        runCatching { action() }.onFailure {
            Log.e(TAG, "download failed to start", it)
            toastRes(R.string.download_start_failed, long = true)
        }
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != RequestCodes.STORAGE_FOR_DOWNLOAD) return
        val save = pendingSave ?: return
        pendingSave = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            runSave(save)
        } else {
            toastRes(R.string.download_cancelled_storage, long = true)
        }
    }

    /** Fetches [download] with the WebView's cookies and saves it. Runs on a worker thread. */
    private fun downloadBlocking(download: PendingDownload, cookies: String?, fileName: String) {
        var connection: HttpURLConnection? = null
        var target: DownloadFolder.Target? = null
        try {
            connection = openConnection(download, cookies)
            val code = connection.responseCode
            // 204/205 answer with no body by design: the server
            // took the request and sent no file, so there is
            // nothing to save under the download's name.
            if (code == 204 || code == 205) {
                toastRes(R.string.download_empty, long = true)
                return
            }
            // Whole-body statuses only: a 3xx here is a redirect
            // openHttpFollowingRedirects refused (downgrade, hop
            // cap) and its body is a redirect page, a 206 is one
            // range of the file whose length matches the slice,
            // and the other 2xx answers are status or delta
            // bodies — none of them is the download. A declared
            // range beside a whole-body status is a piece too.
            if (!isWholeBodyStatus(code) || connection.declaresPartialBody()) {
                // A server that named a wait (429/503 with
                // Retry-After, a spent rate limit) says how long
                // in the failure itself, so the next press is
                // not spent earning the same refusal at once.
                val wait = connection.retryWait()
                if (wait != null) {
                    val waitWords = runCatching {
                        activity.resources.getQuantityString(
                            wait.pluralsRes, wait.quantity, wait.quantity
                        )
                    }.getOrNull() ?: wait.english
                    toastRes(R.string.download_failed_retry, code, waitWords, long = true)
                } else {
                    toastRes(R.string.download_failed_http, code, long = true)
                }
                return
            }

            // Both types are sender-chosen; only a bare, well-formed
            // one goes on to MediaStore, the scanner and the checks
            // below, parameters and capitals stripped.
            val fallbackMime = FileNames.cleanMime(download.mimeType)
                ?: FileNames.DEFAULT_MIME
            val declaredMime = FileNames.cleanMime(connection.contentType)
            val mime = declaredMime ?: fallbackMime

            // After redirects, the final response's Content-Disposition is authoritative.
            val headerName = FileNames.fromDisposition(connection.getHeaderField("Content-Disposition"))
                ?.takeIf { it.isNotBlank() }
                ?.let(FileNames::sanitize)
            val name = headerName ?: fileName

            // A web page in answer to a non-HTML download is an error or login page.
            // Saving it would write HTML into a file named like the download.
            if (mime == "text/html" &&
                !name.endsWith(".html", ignoreCase = true) && !name.endsWith(".htm", ignoreCase = true)
            ) {
                Log.e(TAG, "Download got HTML interstitial for $name")
                toastRes(R.string.download_failed_webpage, long = true)
                return
            }

            // The declared length, read from the header so large files
            // and old Android versions both work. A connection that
            // drops mid-file can end the stream cleanly, and without
            // this check the short file would be reported as saved.
            // Beside a content encoding the header counts encoded
            // bytes, so it is not read at all; the counting below
            // still caps the decoded stream.
            val expected = connection.declaredBodyLength()
            // A declared size past the cap is refused before any file
            // is opened; an undeclared or understated one is caught by
            // counting below, so an endless stream cannot fill the phone.
            if (expected != null && expected > MAX_DOWNLOAD_BYTES) {
                Log.e(TAG, "Download too large: $expected bytes ($name)")
                toastRes(R.string.download_too_large, long = true)
                return
            }
            // The type check above trusts a declared type. A
            // sign-in page can wear a generic binary type, no
            // type, or the download's own specific type, so
            // unless the declared type is one whose honest
            // bytes can open like a page (words, XML), the
            // first bytes decide: a web page in answer to a
            // download that is not itself a page is refused
            // before any file opens, instead of being saved
            // under the download's name.
            val body = connection.decodedBodyStream().peekBodyPrefix()
            if (webPageCheckApplies(
                    declaredMime,
                    htmlNamed = name.endsWith(".html", ignoreCase = true) ||
                        name.endsWith(".htm", ignoreCase = true),
                ) &&
                looksLikeWebPage(body.prefix, body.prefixLength)
            ) {
                Log.e(TAG, "Download got a web page under a generic type for $name")
                runCatching { body.stream.close() }
                toastRes(R.string.download_failed_webpage, long = true)
                return
            }
            // The same first bytes judge a claimed picture or
            // file kind, as they already do for a blob download
            // and the image menu: a JPEG sent as PNG (or under
            // the generic binary type) lands under its real kind
            // instead of a .png some apps refuse to open, a PDF
            // or document whose bytes name another known kind
            // lands under that kind, and an error body dressed
            // as the claimed kind is refused before any file
            // opens instead of saved under its name. The
            // web-page check above stays on the server's own
            // declared type, so a type the listener guessed
            // cannot exempt a sign-in page from it.
            val verdict = judgeFileBytes(
                mime,
                htmlNamed = name.endsWith(".html", ignoreCase = true) ||
                    name.endsWith(".htm", ignoreCase = true),
                body.prefix,
                body.prefixLength,
            )
            val effectiveMime = when (verdict) {
                is FileBytesVerdict.Accepted -> verdict.mime
                FileBytesVerdict.WebPage -> {
                    Log.e(TAG, "Download got a web page for $name")
                    runCatching { body.stream.close() }
                    toastRes(R.string.download_failed_webpage, long = true)
                    return
                }
                FileBytesVerdict.NotImage -> {
                    Log.e(TAG, "Download got non-image bytes for $name")
                    runCatching { body.stream.close() }
                    toastRes(R.string.image_failed_not_image, long = true)
                    return
                }
                FileBytesVerdict.WrongKind -> {
                    Log.e(TAG, "Download bytes do not match its type for $name")
                    runCatching { body.stream.close() }
                    toastRes(R.string.file_failed_wrong_kind, long = true)
                    return
                }
            }
            val displayName = withMimeExtension(name, effectiveMime)
            val opened = folder.open(displayName, knownMime(effectiveMime))
            target = opened
            // The server's own checksum, when it named one, is
            // checked over the same bytes that are saved; a
            // right-sized body with wrong bytes in it would
            // otherwise pass the length check below as whole.
            val digestCheck = BodyDigestCheck.of(connection)
            var total = 0L
            var tooLarge = false
            body.stream.use { input ->
                opened.stream.use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        // A zero-byte read with more promised would spin
                        // this worker for good; treat it as a stall.
                        if (read == 0) throw java.io.IOException("download stalled")
                        total += read
                        digestCheck.update(buffer, 0, read)
                        if (total > MAX_DOWNLOAD_BYTES) {
                            tooLarge = true
                            break
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (tooLarge) {
                Log.e(TAG, "Download past cap: $total bytes ($displayName)")
                folder.discard(opened)
                target = null
                toastRes(R.string.download_too_large, long = true)
                return
            }
            // No declared length and no bytes either: an empty
            // answer, not a file. A server that declares zero
            // bytes outright is taken at its word above, since
            // an empty file can be the real download there.
            if (total == 0L && expected == null) {
                Log.e(TAG, "Download arrived empty ($displayName)")
                folder.discard(opened)
                target = null
                toastRes(R.string.download_empty, long = true)
                return
            }
            if (expected != null && total != expected) {
                Log.e(TAG, "Download truncated: $total of $expected bytes ($displayName)")
                folder.discard(opened)
                target = null
                toastRes(R.string.download_incomplete, long = true)
                return
            }
            if (!digestCheck.matches()) {
                Log.e(TAG, "Download checksum mismatch ($displayName)")
                folder.discard(opened)
                target = null
                toastRes(R.string.download_checksum_failed, long = true)
                return
            }
            Log.i(TAG, "Downloaded $total bytes (${opened.displayName})")
            folder.scanLegacy(opened.legacyFile, effectiveMime)
            toastRes(R.string.download_saved, opened.displayName, long = true)
        } catch (t: Throwable) {
            // Whatever partial file was written is not the download;
            // remove it instead of leaving a broken namesake behind.
            target?.let { runCatching { folder.discard(it) } }
            Log.e(TAG, "Download failed", t)
            toastRes(R.string.download_failed_detail, t.message, long = true)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun openConnection(download: PendingDownload, cookies: String?): HttpURLConnection {
        val agent = download.userAgent?.takeIf { it.isNotEmpty() } ?: SiteConfig.USER_AGENT
        return openHttpFollowingRedirects(download.url, agent, cookies, "*/*")
    }

    /** [mime] if it names a specific type, null for the generic or an unknown one. */
    private fun knownMime(mime: String): String? =
        mime.takeIf { it != FileNames.DEFAULT_MIME && FileNames.extensionForMime(it) != null }

    /**
     * Gives [name] the extension that belongs to [mime]. A short existing extension
     * (up to four characters) is treated as the wrong one and replaced, while a
     * name such as "report.v2" keeps its dot. A generic MIME type changes nothing.
     */
    private fun withMimeExtension(name: String, mime: String): String {
        val extension = knownMime(mime)?.let(FileNames::extensionForMime) ?: return name
        if (name.endsWith(".$extension", ignoreCase = true)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0 && name.length - dot <= MAX_EXTENSION_WITH_DOT) name.substring(0, dot) else name
        return "$base.$extension"
    }

    /**
     * Shows a string-resource toast from any thread. Reading the words is
     * guarded too, so a caller never has to evaluate getString first.
     */
    private fun toastRes(resId: Int, vararg args: Any?, long: Boolean = false) {
        runCatching { toast(activity.getString(resId, *args), long) }
    }

    /** Shows a toast from any thread; the word must not crash the download. */
    private fun toast(message: String, long: Boolean = false) {
        runCatching {
            activity.runOnUiThread {
                if (long) activity.longToast(message) else activity.shortToast(message)
            }
        }
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG

        const val BLOB_TIMEOUT_MS = 30_000L
        const val DEDUP_WINDOW_MS = 4_000L
        const val FALLBACK_SUPPRESS_MS = 8_000L
        const val LOG_URL_CHARS = 100

        /** Same hold limit as a file shared into MuseFlip. */
        const val MAX_DOWNLOAD_BYTES = 200L * 1024 * 1024
        const val COPY_BUFFER_BYTES = 64 * 1024

        /** ".html" is 5 characters including the dot. */
        const val MAX_EXTENSION_WITH_DOT = 5
    }
}
