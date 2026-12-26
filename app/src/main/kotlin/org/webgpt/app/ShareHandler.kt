package org.webgpt.app

import android.content.Intent
import android.net.Uri
import android.os.Parcelable
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * The stream attached to a share intent, or null if it is missing or not a Uri.
 * Reading another app's extras can throw (a crafted or corrupt parcel), and a
 * share must never take the app down with it, so any failure reads as no stream.
 */
@Suppress("DEPRECATION")
internal fun Intent.streamUri(): Uri? =
    runCatching { getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri }.getOrNull()

/**
 * Receives text and files shared into the app (ACTION_SEND, ACTION_PROCESS_TEXT)
 * and gets them into the site's composer.
 *
 *  - Text is copied to the clipboard, then the composer is focused and the
 *    keyboard opened so the user can paste.
 *  - A file is copied to the cache dir and then attached automatically by
 *    feeding it to the composer as an HTML5 drop (base64 "drop injection").
 *    The cached copy is also kept as [pendingShareFileUri], a fallback for the
 *    site's own "+ → Files" flow, which the file chooser answers without
 *    showing the system picker.
 *
 * The fallback is a transaction: it is only handed to the MAIN WebView's
 * chooser and only within [SHARE_ATTACH_WINDOW_MS] of [pendingShareReceivedAt].
 * A stale share can therefore never attach to a much later picker, and a popup
 * can never consume it.
 */
class ShareHandler(private val activity: MainActivity) {

    /** Cached copy of the shared file. Cleared in MainActivity.onStop. */
    @Volatile var pendingShareFileUri: Uri? = null

    /** elapsedRealtime when [pendingShareFileUri] was set. */
    @Volatile var pendingShareReceivedAt = 0L

    /** A shared file is waiting for the page to finish loading. */
    @Volatile var pendingAutoAttach = false

    /** Shared text is waiting for the page to finish loading. */
    @Volatile var pendingAutoFocusText = false

    /** The file held as base64 until it is dropped into the composer. */
    @Volatile var pendingFileB64: String? = null
    @Volatile var pendingFileName: String? = null
    @Volatile var pendingFileMime: String? = null

    /**
     * When a file was last injected. The site re-opens its file input after a
     * programmatic attach, and answering that with the pending file would
     * attach it twice and trip the site's attachment limit.
     */
    @Volatile var lastFileInjectionAt = 0L

    /**
     * Forgets everything a share left pending: the manual-attach Uri, the queued
     * pipelines and the base64 payload (up to about 67 MB of text for a 50 MiB file).
     * Runs when the activity is destroyed and when the attach window is seen expired.
     * onStop clears only the Uri, so a quick switch away and back during a cold-start
     * share still attaches.
     */
    fun clearPending() {
        pendingShareFileUri = null
        pendingShareReceivedAt = 0L
        pendingAutoAttach = false
        pendingAutoFocusText = false
        pendingFileB64 = null
        pendingFileName = null
        pendingFileMime = null
    }

    /** Handles an incoming ACTION_SEND or ACTION_PROCESS_TEXT intent. */
    fun handleShareIntent(intent: Intent?) {
        val action = intent?.action ?: return
        // A launcher tap (ACTION_MAIN) is not a share. Arming the focus-guard bypass for it
        // would let the keyboard open by itself in an existing chat.
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_PROCESS_TEXT) return
        Log.i(TAG, "handleShareIntent: action=$action, type=${intent.type}")
        markShareActive()

        var text: String? = null
        var fileUri: Uri? = null
        var fileMime: String? = null
        when (action) {
            Intent.ACTION_SEND -> {
                val type = intent.type
                // Another app's extras can throw on read; a share that cannot
                // be read must say so below, not crash the app.
                val extraText = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }
                    .getOrNull()?.takeIf { it.isNotEmpty() }
                val stream = intent.streamUri()
                when {
                    type != null && type.startsWith("text/") && extraText != null ->
                        text = extraText
                    stream != null -> {
                        fileUri = stream
                        fileMime = type ?: "*/*"
                    }
                    // Some senders share plain words with no type at all;
                    // those used to fall into the file branch and vanish.
                    extraText != null -> text = extraText
                }
            }
            Intent.ACTION_PROCESS_TEXT ->
                text = runCatching {
                    intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        when {
            text != null -> handleSharedText(text)
            fileUri != null -> handleSharedFile(fileUri, fileMime)
            // A share arrived but carried nothing readable (no words, no
            // file, or extras that would not unparcel). Say so instead of
            // opening as if nothing was shared.
            else -> runCatching {
                activity.longToast(activity.getString(R.string.share_nothing_received))
            }
        }
    }

    /**
     * Shared text is copied to the clipboard and the user pastes it. The page is
     * either still loading (cold share-in) or already open (onNewIntent), so no
     * reload is needed. The composer is focused only once the SPA has really
     * rendered it: onPageFinished fires too early, and the page steals focus
     * back while it finishes, which closes the keyboard.
     */
    private fun handleSharedText(text: String) {
        // Shared content is only logged in experimental builds (privacy).
        if (BuildConfig.EXPERIMENTAL) {
            Log.i(TAG, "handleSharedText: ${text.take(LOG_PREVIEW_CHARS)}${if (text.length > LOG_PREVIEW_CHARS) "..." else ""}")
        }
        activity.copyShareToClipboard(text)
        if (activity.webViewOrNull == null || activity.isFinishing) return
        if (activity.initialLoadComplete) {
            waitForComposerReady(20_000, ::settleComposerAfterAutoAttach)
        } else {
            pendingAutoFocusText = true
        }
    }

    /**
     * Copies the shared file into the cache dir on a worker thread, then queues
     * the automatic attach. Files over [MAX_INJECT_BYTES] are not injected; the
     * user attaches those through "+ → Files" and the chooser hands the file over.
     */
    private fun handleSharedFile(fileUri: Uri, mime: String?) {
        Log.i(TAG, "handleSharedFile: $fileUri ($mime)")
        val started = runCatching { thread(name = "share-file-copy") {
            try {
                val result = copyToCache(fileUri, mime)
                val copy = result.file
                if (copy == null) {
                    val message = if (result.tooLarge) {
                        R.string.share_file_too_large_incoming
                    } else {
                        R.string.share_file_unreadable
                    }
                    activity.runOnUiThread { activity.longToast(activity.getString(message)) }
                    return@thread
                }
                val sharedUri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", copy)
                val b64 = if (copy.length() < MAX_INJECT_BYTES) {
                    Base64.encodeToString(copy.readBytes(), Base64.NO_WRAP)
                } else {
                    null
                }
                val resolvedMime = if (mime != null && '/' in mime) {
                    mime
                } else {
                    val ext = MimeTypeMap.getFileExtensionFromUrl("file://x/${copy.name}")
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                }
                activity.runOnUiThread { onSharedFileReady(sharedUri, copy.name, resolvedMime, b64) }
            } catch (e: Throwable) {
                // Guarded: a throw from the log line would skip the toast
                // and the share would vanish with no word.
                runCatching { Log.e(TAG, "handleSharedFile failed", e) }
                activity.runOnUiThread { activity.longToast(activity.getString(R.string.share_file_failed_detail, e.message)) }
            }
        } }
        if (started.isFailure) {
            runCatching { Log.e(TAG, "share copy thread would not start", started.exceptionOrNull()) }
            runCatching {
                activity.longToast(activity.getString(R.string.share_file_unreadable))
            }
        }
    }

    /** Runs on the UI thread once the copy is ready. */
    private fun onSharedFileReady(sharedUri: Uri, name: String, mime: String?, b64: String?) {
        pendingShareFileUri = sharedUri // fallback for the manual "+ → Files" flow
        pendingShareReceivedAt = SystemClock.elapsedRealtime()
        if (b64 != null) {
            pendingFileB64 = b64
            pendingFileName = name
            pendingFileMime = mime ?: "application/octet-stream"
            // Pressing Center on "+" now would cancel the automatic injection.
            activity.longToast(activity.getString(R.string.share_file_wait))
        }
        if (activity.initialLoadComplete && activity.webViewOrNull != null) {
            if (b64 != null) waitForComposerReady(25_000, ::runFileDropSequence)
        } else {
            pendingAutoAttach = true
        }
        activity.webViewOrNull?.postDelayed({
            if (pendingShareFileUri != null && !activity.isFinishing) {
                activity.longToast(activity.getString(R.string.share_attach_manual))
            }
        }, 25_000)
    }

    /**
     * Copies [uri] into the cache dir under a sanitized name. The copy is
     * bounded at [MAX_SHARED_FILE_BYTES]: a provider can hand over a file
     * far larger than the phone can hold (or a stream that never ends),
     * and an unbounded copy would fill the cache before anyone could
     * attach anything. A declared size past the bound is refused before
     * a byte is copied; the stream itself is counted as it lands, since
     * a provider can understate its size. Either way the partial copy is
     * removed and the refusal is reported apart from an unreadable file.
     * The copy's name is reserved, never truncated into, so a same-name
     * share cannot overwrite or delete a copy still waiting to attach.
     */
    private fun copyToCache(uri: Uri, mime: String?): CopyResult {
        var name = "shared_file_${System.currentTimeMillis()}"
        val (originalName, declaredSize) = displayNameAndSizeOf(uri)
        if (declaredSize > MAX_SHARED_FILE_BYTES) return CopyResult(null, tooLarge = true)
        if (!originalName.isNullOrEmpty()) {
            // The display name comes from the sharing app's provider and must never be trusted as a path.
            name = FileNames.sanitizeShared(originalName)
        } else {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            // Only a plain short extension may join the name we made.
            if (!ext.isNullOrEmpty() && ext.length <= 16 && ext.all { it.isLetterOrDigit() }) {
                name += ".$ext"
            }
        }
        // Open the source before reserving a name, so an unreadable
        // share leaves no empty copy behind.
        val input = runCatching { activity.contentResolver.openInputStream(uri) }
            .getOrNull() ?: return CopyResult(null, tooLarge = false)
        // Reserve the copy's name atomically instead of opening the
        // plain name: FileOutputStream truncates, so a second share
        // under the same display name would write over the copy
        // still waiting to attach (and a failed second copy would
        // delete it in the finally below). Numbered instead, the
        // way downloads and shares out already keep both.
        val out = reserveCopyFile(CacheCleaner.sharedFilesDir(activity), name)
        if (out == null) {
            runCatching { input.close() }
            return CopyResult(null, tooLarge = false)
        }
        var complete = false
        var tooLarge = false
        var stalled = false
        try {
            input.use { source ->
                FileOutputStream(out).use { sink ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var total = 0L
                    var zeroReads = 0
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) {
                            // A stream that keeps answering with nothing
                            // would spin this thread for good; a few
                            // empty answers in a row read as stalled.
                            if (++zeroReads > 3) {
                                stalled = true
                                break
                            }
                            continue
                        }
                        zeroReads = 0
                        total += read
                        if (total > MAX_SHARED_FILE_BYTES) {
                            tooLarge = true
                            break
                        }
                        sink.write(buffer, 0, read)
                    }
                }
            }
            complete = !tooLarge && !stalled
        } finally {
            // A refused or failed copy leaves nothing behind: a short
            // file under the shared name would look whole to the
            // manual "+ → Files" fallback.
            if (!complete) runCatching { out.delete() }
        }
        return CopyResult(if (complete) out else null, tooLarge)
    }

    /** The outcome of [copyToCache]: the copy, or why there is none. */
    private data class CopyResult(val file: File?, val tooLarge: Boolean)

    /**
     * Claims [name] in [dir] by creating it empty, numbering
     * "name (1).ext", "name (2).ext", ... while earlier copies are
     * still there. createNewFile is the atomic claim, so two shares
     * copying at once cannot land on the same file. Capped at
     * [MAX_NAME_CLASHES] tries so a folder refusing every name
     * fails instead of spinning; any failure reads as no copy.
     */
    private fun reserveCopyFile(dir: File, name: String): File? {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 0..MAX_NAME_CLASHES) {
            val candidate = if (i == 0) name else "$stem ($i)$ext"
            val file = File(dir, candidate)
            val created = runCatching { file.createNewFile() }.getOrNull()
                ?: return null
            if (created) return file
        }
        return null
    }

    /**
     * The provider's display name and declared size for [uri]. Both come
     * from another app and either read can throw or lie, so failures
     * fall back to the Uri's last segment and an unknown size; the
     * counted copy in [copyToCache] is the real bound.
     */
    private fun displayNameAndSizeOf(uri: Uri): Pair<String?, Long> {
        var result: String? = null
        var size = -1L
        if (uri.scheme == "content") {
            runCatching {
                activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) result = runCatching { cursor.getString(nameIdx) }.getOrNull()
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0) size = runCatching { cursor.getLong(sizeIdx) }.getOrDefault(-1L)
                    }
                }
            }
        }
        val fallback = runCatching { uri.lastPathSegment }.getOrNull()
        return (result ?: fallback) to size
    }

    /**
     * Tells the page's focus guard that a share is in progress, so it lets the
     * composer take focus for the next few seconds.
     */
    fun markShareActive() {
        val webView = activity.webViewOrNull ?: return
        if (activity.isFinishing) return
        webView.evaluateJavascript("try{window.__webgptShareActiveUntil=Date.now()+6000;}catch(e){}", null)
    }

    /**
     * Starts the share pipelines that were deferred because the page was still loading.
     * Called from both the DOM-ready signal and onPageFinished. Whichever comes first
     * wins: the flags are cleared synchronously on the UI thread before the async wait
     * begins, so a second call does nothing and a file cannot be attached twice.
     */
    fun kickPendingSharePipelines() {
        if (pendingAutoAttach) {
            pendingAutoAttach = false
            // Without a base64 payload (file too large) only the manual "+ → Files" path remains.
            if (pendingFileB64 != null) waitForComposerReady(25_000, ::runFileDropSequence)
        }
        if (pendingAutoFocusText) {
            pendingAutoFocusText = false
            waitForComposerReady(25_000, ::settleComposerAfterAutoAttach)
        }
    }

    /**
     * Polls the page until the SPA has really loaded, then runs [action].
     *
     * Ready means the composer exists and either the splash greeting or the prompt
     * chips are visible, or the page has had no DOM mutation for 2 s and no
     * fetch/XHR start for 1.5 s (trackers installed at document start in
     * `window.__webgptLoad`). [maxMs] is a safety net: when it passes, [action]
     * runs anyway.
     */
    fun waitForComposerReady(maxMs: Int, action: () -> Unit) {
        if (activity.webViewOrNull == null || activity.isFinishing) return
        val deadline = SystemClock.elapsedRealtime() + maxMs
        lateinit var tick: Runnable
        tick = Runnable {
            val webView = activity.webViewOrNull
            if (webView == null || activity.isFinishing) return@Runnable
            webView.evaluateJavascript(COMPOSER_READY_JS) { result ->
                // evaluateJavascript delivers strings JSON-quoted.
                val signal = result?.trim('"').orEmpty()
                if (signal.startsWith("ready") || SystemClock.elapsedRealtime() >= deadline) {
                    action()
                } else {
                    webView.postDelayed(tick, COMPOSER_POLL_MS)
                }
            }
        }
        tick.run()
    }

    /**
     * Feeds the pending shared file into the site's composer. The base64 payload is
     * pushed into the page in chunks, then a File is built in JavaScript and handed
     * to the composer's `<input type=file>`, which runs the site's own attach
     * handler. Synthetic drag events are used only when the page has no file input.
     */
    fun runFileDropSequence() {
        val webView = activity.webViewOrNull ?: return
        val b64 = pendingFileB64
        val name = pendingFileName
        if (activity.isFinishing || b64 == null || name == null) return
        pendingFileB64 = null // consumed

        webView.evaluateJavascript("window.__webgptFileB64='';", null)
        var start = 0
        while (start < b64.length) {
            val end = minOf(start + FILE_CHUNK_CHARS, b64.length)
            // The base64 alphabet is safe inside a JavaScript string literal.
            webView.evaluateJavascript(
                "(function(){window.__webgptFileB64=(window.__webgptFileB64||'')+'${b64.substring(start, end)}';})();",
                null,
            )
            start = end
        }

        // Mark the injection before dispatching: a file chooser that opens during or
        // right after it is the site re-triggering, not the user (see FileChooser).
        lastFileInjectionAt = SystemClock.elapsedRealtime()
        webView.evaluateJavascript(
            fileDropScript(name, pendingFileMime ?: FileNames.DEFAULT_MIME),
            null,
        )

        // The SPA can run a late hydration pass that steals focus, so re-assert
        // focus and the keyboard several times after the drop lands.
        for (delayMs in longArrayOf(500, 1500, 2500)) {
            webView.postDelayed({ settleComposerAfterAutoAttach() }, delayMs)
        }
        for (delayMs in longArrayOf(800, 2000)) {
            webView.postDelayed({ showKeyboardForComposer() }, delayMs)
        }
    }

    private fun fileDropScript(name: String, mime: String): String = """
        (function () {
          try {
            window.__webgptShareActiveUntil = Date.now() + 6000;
            var b64 = window.__webgptFileB64 || '';
            window.__webgptFileB64 = null;
            var AB = window.${WebAppBridge.NAME};
            if (!b64) { if (AB && AB.onFileDropResult) AB.onFileDropResult(false, 'no data'); return; }
            var bin = atob(b64);
            var n = bin.length;
            var bytes = new Uint8Array(n);
            for (var i = 0; i < n; i++) bytes[i] = bin.charCodeAt(i);
            var file = new File([bytes], ${JSONObject.quote(name)}, {type: ${JSONObject.quote(mime)}});
            var dt = new DataTransfer();
            dt.items.add(file);
            var el = $COMPOSER_LOOKUP_JS;
            var input = null;
            try {
              var inputs = document.querySelectorAll('input[type=file]');
              if (inputs.length) input = inputs[0];
            } catch (e) {}
            if (input) {
              try { input.files = dt.files; } catch (e) {
                try { Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'files').set.call(input, dt.files); } catch (e2) {}
              }
              try { input.dispatchEvent(new Event('input', {bubbles: true})); } catch (e) {}
              try { input.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {}
              if (el) { try { el.focus({preventScroll: true}); } catch (e) {} }
              if (AB && AB.onFileDropResult) AB.onFileDropResult(true, 'input ' + n + ' bytes');
              return;
            }
            if (!el) { if (AB && AB.onFileDropResult) AB.onFileDropResult(false, 'no composer'); return; }
            try { el.dispatchEvent(new DragEvent('dragenter', {bubbles: true, cancelable: true, dataTransfer: dt})); } catch (e) {}
            try { el.dispatchEvent(new DragEvent('dragover', {bubbles: true, cancelable: true, dataTransfer: dt})); } catch (e) {}
            try { el.dispatchEvent(new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer: dt})); } catch (e) {}
            try { document.dispatchEvent(new DragEvent('drop', {bubbles: true, cancelable: true, dataTransfer: dt})); } catch (e) {}
            try { document.dispatchEvent(new DragEvent('dragend', {bubbles: true, cancelable: true})); } catch (e) {}
            try { document.dispatchEvent(new DragEvent('dragleave', {bubbles: true, cancelable: true})); } catch (e) {}
            try { el.focus({preventScroll: true}); } catch (e) {}
            setTimeout(function () {
              try { document.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true})); } catch (e) {}
              try { document.dispatchEvent(new KeyboardEvent('keyup', {key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true})); } catch (e) {}
              try { el.focus({preventScroll: true}); } catch (e) {}
            }, 350);
            if (AB && AB.onFileDropResult) AB.onFileDropResult(true, 'dropped ' + n + ' bytes');
          } catch (e) {
            try { var AB2 = window.${WebAppBridge.NAME}; if (AB2 && AB2.onFileDropResult) AB2.onFileDropResult(false, String(e)); } catch (e2) {}
          }
        })();
    """.trimIndent()

    /** Bridge callback: the page accepted or rejected the injected file. */
    fun handleFileDropResult(ok: Boolean, detail: String?) {
        Log.i(TAG, "drop result: ${if (ok) "ok" else "failed"} $detail")
        if (ok) {
            // Attached. Clear the manual-fallback Uri so it cannot hijack a later chooser.
            pendingShareFileUri = null
        } else if (pendingShareFileUri != null) {
            activity.longToast(activity.getString(R.string.share_attach_manual))
        }
    }

    /**
     * Focuses the composer so a pending attachment commits and pasted text lands.
     * Focus only, no click: an earlier selector matched the "+" attach button.
     * [COMPOSER_LOOKUP_JS] matches editable elements only.
     */
    fun settleComposerAfterAutoAttach() {
        val webView = activity.webViewOrNull ?: return
        if (activity.isFinishing) return
        val script = """
            (function () {
              try {
                window.__webgptShareActiveUntil = Date.now() + 6000;
                var el = $COMPOSER_LOOKUP_JS;
                var AB = window.${WebAppBridge.NAME};
                if (!el) { try { if (AB && AB.debugLog) AB.debugLog('composer NOT FOUND'); } catch (e) {} return; }
                try { if (AB && AB.debugLog) AB.debugLog('composer focus: ' + (el.id || el.getAttribute('data-testid') || el.tagName)); } catch (e) {}
                try { el.focus({preventScroll: true}); } catch (e) { try { el.focus(); } catch (e2) {} }
                try { el.dispatchEvent(new Event('focus', {bubbles: true})); } catch (e) {}
                try { el.dispatchEvent(new Event('focusin', {bubbles: true})); } catch (e) {}
              } catch (e) {}
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
        // JavaScript focus alone does not reliably bring up the Android keyboard, and the
        // site only commits a pending attachment while the composer is focused.
        showKeyboardForComposer()
    }

    /** Shows the soft keyboard for the WebView's composer. */
    fun showKeyboardForComposer() {
        try {
            val webView = activity.webViewOrNull ?: return
            if (activity.isFinishing) return
            webView.requestFocus()
            activity.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
        } catch (t: Throwable) {
            Log.e(TAG, "showKeyboardForComposer failed", t)
        }
    }

    companion object {
        private const val TAG = SiteConfig.LOG_TAG
        private const val LOG_PREVIEW_CHARS = 80
        private const val MAX_INJECT_BYTES = 50L * 1024 * 1024

        /** Largest shared file copied into the cache; past this it is refused whole. */
        private const val MAX_SHARED_FILE_BYTES = 200L * 1024 * 1024
        private const val COPY_BUFFER_BYTES = 64 * 1024

        /** Same-name copies tried before a shared file reads as unreadable. */
        private const val MAX_NAME_CLASHES = 1000
        private const val FILE_CHUNK_CHARS = 524_288
        private const val COMPOSER_POLL_MS = 700L

        /** A JavaScript expression that evaluates to the composer element, or null. */
        private val COMPOSER_LOOKUP_JS = SiteConfig.composerLookupJs()

        /** Evaluates to 'ready|..' or 'wait|..' (or a boolean when the load trackers are missing). */
        private val COMPOSER_READY_JS = """
            (function () {
              var el = !!$COMPOSER_LOOKUP_JS;
              var hEl = document.querySelector('[data-splash-headline-option]');
              var cEl = document.querySelector('[data-testid="use-case-prompt-chips"] button');
              function vis(e) {
                try { var r = e && e.getClientRects(); return !!(r && r.length && r[0].height > 0 && r[0].width > 0); }
                catch (x) { return false; }
              }
              var mk = !!((hEl && vis(hEl)) || (cEl && vis(cEl)));
              var L = window.__webgptLoad;
              if (!L) return el;
              var now = Date.now();
              var domAge = now - L.lastMut, netAge = now - L.lastStart;
              return (el && (mk || (domAge > 2000 && netAge > 1500)))
                ? 'ready|' + domAge + '|' + netAge : 'wait|' + domAge + '|' + netAge;
            })();
        """.trimIndent()

        /** How long after a share the file chooser may hand over the pending file. */
        const val SHARE_ATTACH_WINDOW_MS = 60_000L
    }
}
