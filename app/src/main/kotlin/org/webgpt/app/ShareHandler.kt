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
 * Every stream attached to a share intent: the EXTRA_STREAM list a
 * multi-file share carries, or the ClipData Uris some senders use
 * instead of (or beside) the extra. Duplicates are dropped, order is
 * kept, and any read failure reads as no streams, like [streamUri].
 * The list is capped by the caller before anything is copied.
 */
@Suppress("DEPRECATION")
internal fun Intent.streamUris(): List<Uri> {
    val fromExtra = runCatching {
        getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
            ?.filterIsInstance<Uri>()
    }.getOrNull().orEmpty()
    if (fromExtra.isNotEmpty()) return fromExtra.distinct()
    val clip = runCatching { clipData }.getOrNull() ?: return emptyList()
    val out = mutableListOf<Uri>()
    // A crafted ClipData can claim any item count; only a bounded
    // prefix is ever looked at, and the caller caps what it takes.
    val count = runCatching { minOf(clip.itemCount, MAX_STREAM_URIS_READ) }.getOrDefault(0)
    for (i in 0 until count) {
        runCatching { clip.getItemAt(i)?.uri }.getOrNull()?.let { out += it }
    }
    return out.distinct()
}

/** Most ClipData items a share intent is scanned for streams. */
private const val MAX_STREAM_URIS_READ = 64

/**
 * Receives text and files shared into the app (ACTION_SEND,
 * ACTION_SEND_MULTIPLE, ACTION_PROCESS_TEXT) and gets them into the
 * site's composer.
 *
 *  - Text is copied to the clipboard, then the composer is focused and the
 *    keyboard opened so the user can paste. Words shared beside files are
 *    copied the same way, so neither half of the share is dropped.
 *  - Files (one, or several at once) are copied to the cache dir and then
 *    attached automatically by feeding them to the composer as one HTML5
 *    drop (base64 "drop injection"). The cached copies are also kept as
 *    [pendingShareFileUris], a fallback for the site's own "+ → Files"
 *    flow, which the file chooser answers without showing the system
 *    picker: all of them to a multi-file input, one at a time to a
 *    single-file input, and any too large to inject stay for that flow
 *    even after the rest attach by themselves.
 *
 * The fallback is a transaction: it is only handed to the MAIN WebView's
 * chooser and only within [SHARE_ATTACH_WINDOW_MS] of [pendingShareReceivedAt]
 * (refreshed while a single-file input works through the queue). A stale
 * share can therefore never attach to a much later picker, and a popup
 * can never consume it.
 */
class ShareHandler(private val activity: MainActivity) {

    /** Cached copies of the shared files. Cleared in MainActivity.onStop. */
    @Volatile var pendingShareFileUris: List<Uri> = emptyList()

    /** elapsedRealtime when [pendingShareFileUris] was set or last handed from. */
    @Volatile var pendingShareReceivedAt = 0L

    /** Shared files are waiting for the page to finish loading. */
    @Volatile var pendingAutoAttach = false

    /** Shared text is waiting for the page to finish loading. */
    @Volatile var pendingAutoFocusText = false

    /** One copied file ready to drop into the composer, or manual-only. */
    private class ReadyFile(
        val uri: Uri,
        val name: String,
        val mime: String,
        /** Base64 payload, or null when the file is manual-attach only. */
        val b64: String?,
    )

    /** Files held as base64 until they are dropped into the composer. */
    @Volatile private var pendingInjectFiles: List<ReadyFile> = emptyList()

    /** Manual-fallback Uris the running drop sequence is attaching. */
    @Volatile private var injectingUris: List<Uri> = emptyList()

    /**
     * When a file was last injected. The site re-opens its file input after a
     * programmatic attach, and answering that with the pending file would
     * attach it twice and trip the site's attachment limit.
     */
    @Volatile var lastFileInjectionAt = 0L

    /**
     * Forgets everything a share left pending: the manual-attach Uris, the queued
     * pipelines and the base64 payloads (up to about 67 MB of text per share).
     * Runs when the activity is destroyed and when the attach window is seen expired.
     * onStop clears only the Uris, so a quick switch away and back during a cold-start
     * share still attaches.
     */
    fun clearPending() {
        pendingShareFileUris = emptyList()
        pendingShareReceivedAt = 0L
        pendingAutoAttach = false
        pendingAutoFocusText = false
        pendingInjectFiles = emptyList()
        injectingUris = emptyList()
    }

    /** Drops only the manual-attach fallback (MainActivity.onStop). */
    fun forgetManualFiles() {
        pendingShareFileUris = emptyList()
    }

    /** True while shared copies wait for the "+ → Files" fallback. */
    fun hasManualFiles(): Boolean = pendingShareFileUris.isNotEmpty()

    /**
     * Hands the waiting copies to the page's file input: all of them
     * when it takes several, the first alone when it takes one (the
     * rest stay queued for the next press, with the attach window
     * refreshed so working through them cannot expire mid-queue).
     */
    fun consumeManualFiles(multiple: Boolean): List<Uri> {
        val files = pendingShareFileUris
        if (files.isEmpty()) return emptyList()
        val hand = if (multiple) files else files.take(1)
        pendingShareFileUris = files.drop(hand.size)
        if (pendingShareFileUris.isNotEmpty()) {
            pendingShareReceivedAt = SystemClock.elapsedRealtime()
        }
        return hand
    }

    /** Handles an incoming share intent (SEND, SEND_MULTIPLE, PROCESS_TEXT). */
    fun handleShareIntent(intent: Intent?) {
        val action = intent?.action ?: return
        // A launcher tap (ACTION_MAIN) is not a share. Arming the focus-guard bypass for it
        // would let the keyboard open by itself in an existing chat.
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE &&
            action != Intent.ACTION_PROCESS_TEXT
        ) return
        Log.i(TAG, "handleShareIntent: action=$action, type=${intent.type}")
        markShareActive()

        var text: String? = null
        var fileUris: List<Uri> = emptyList()
        var fileMime: String? = null
        when (action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                // Another app's extras can throw on read; a share that cannot
                // be read must say so below, not crash the app.
                text = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }
                    .getOrNull()?.takeIf { it.isNotEmpty() }
                // One stream, a list of them, or ClipData Uris: all read
                // the same way, so a sender using any spelling arrives.
                fileUris = intent.streamUri()?.let { listOf(it) }
                    ?: intent.streamUris()
                fileMime = intent.type
                // Words with no file are a text share whatever the type
                // says (some senders share plain words with no type at
                // all; those used to fall into the file branch and
                // vanish). Words beside files travel with them below.
                if (fileUris.isEmpty()) fileMime = null
            }
            Intent.ACTION_PROCESS_TEXT ->
                text = runCatching {
                    intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        when {
            fileUris.isNotEmpty() -> handleSharedFiles(fileUris, fileMime, text)
            text != null -> handleSharedText(text)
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
     * Copies the shared files into the cache dir on a worker thread, then
     * queues the automatic attach. One file or several, the bounds are on
     * the whole share: at most [MAX_SHARED_FILES] files, at most
     * [MAX_SHARED_FILE_BYTES] copied in total, and at most
     * [MAX_INJECT_BYTES] held as base64 for the automatic drop — a share
     * of ten large photos must not fill the cache or the heap on a
     * low-end phone. Files past the inject bound are not dropped: the
     * user attaches those through "+ \u2192 Files" and the chooser hands
     * them over. One unreadable or oversized file does not stop the
     * rest; what could not be taken is counted and said out loud.
     * Words shared beside the files are copied for Paste first, so they
     * survive even if every file fails.
     */
    private fun handleSharedFiles(fileUris: List<Uri>, mime: String?, sharedText: String?) {
        Log.i(TAG, "handleSharedFiles: ${fileUris.size} file(s) ($mime)")
        if (sharedText != null) activity.copyShareToClipboard(sharedText)
        val taken = fileUris.take(MAX_SHARED_FILES)
        val skipped = fileUris.size - taken.size
        val started = runCatching { thread(name = "share-file-copy") {
            val ready = mutableListOf<ReadyFile>()
            var unreadable = 0
            var tooLarge = 0
            var copiedBytes = 0L
            var injectBytes = 0L
            for (fileUri in taken) {
                try {
                    val remaining = MAX_SHARED_FILE_BYTES - copiedBytes
                    if (remaining <= 0) {
                        tooLarge++
                        continue
                    }
                    val result = copyToCache(fileUri, mime, remaining)
                    val copy = result.file
                    if (copy == null) {
                        if (result.tooLarge) tooLarge++ else unreadable++
                        continue
                    }
                    copiedBytes += copy.length()
                    val sharedUri = FileProvider.getUriForFile(
                        activity, "${activity.packageName}.fileprovider", copy
                    )
                    // The base64 bound is on the share as a whole: each
                    // payload is about 4/3 the file, held until the drop.
                    val b64 = if (copy.length() < MAX_INJECT_BYTES &&
                        injectBytes + copy.length() <= MAX_INJECT_BYTES
                    ) {
                        injectBytes += copy.length()
                        Base64.encodeToString(copy.readBytes(), Base64.NO_WRAP)
                    } else {
                        null
                    }
                    ready += ReadyFile(sharedUri, copy.name, resolveMime(fileUri, mime, copy.name), b64)
                } catch (e: Throwable) {
                    // One file's failure (provider died, copy vanished)
                    // must not lose the files already copied beside it.
                    runCatching { Log.e(TAG, "shared file copy failed", e) }
                    unreadable++
                }
            }
            activity.runOnUiThread {
                onSharedFilesReady(ready, unreadable, tooLarge, skipped)
            }
        } }
        if (started.isFailure) {
            runCatching { Log.e(TAG, "share copy thread would not start", started.exceptionOrNull()) }
            runCatching {
                activity.longToast(activity.getString(R.string.share_file_unreadable))
            }
        }
    }

    /**
     * The MIME type to hand the page for one shared file. The intent's
     * type is often a wildcard on a multi-file share (image-any, any-any),
     * which a File must not carry, so the provider's own type for the
     * Uri wins, then a concrete intent type, then the copy's extension.
     */
    private fun resolveMime(fileUri: Uri, intentMime: String?, copyName: String): String {
        val fromProvider = runCatching { activity.contentResolver.getType(fileUri) }.getOrNull()
        for (candidate in listOf(fromProvider, intentMime)) {
            if (candidate != null && '/' in candidate && !candidate.endsWith("/*")) {
                return candidate
            }
        }
        val ext = MimeTypeMap.getFileExtensionFromUrl("file://x/$copyName")
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    /** Runs on the UI thread once the copies are ready. */
    private fun onSharedFilesReady(
        ready: List<ReadyFile>,
        unreadable: Int,
        tooLarge: Int,
        skipped: Int,
    ) {
        if (ready.isEmpty()) {
            val message = if (tooLarge > 0 && unreadable == 0) {
                R.string.share_file_too_large_incoming
            } else {
                R.string.share_file_unreadable
            }
            activity.longToast(activity.getString(message))
            return
        }
        pendingShareFileUris = ready.map { it.uri } // manual "+ \u2192 Files" fallback
        pendingShareReceivedAt = SystemClock.elapsedRealtime()
        val injectable = ready.filter { it.b64 != null }
        pendingInjectFiles = injectable
        if (injectable.isNotEmpty()) {
            // Pressing Center on "+" now would cancel the automatic injection.
            val wait = if (ready.size == 1) {
                R.string.share_file_wait
            } else {
                R.string.share_files_wait
            }
            activity.longToast(activity.getString(wait))
        }
        val failed = unreadable + tooLarge
        if (failed > 0) {
            activity.longToast(activity.getString(R.string.share_files_some_failed, failed))
        }
        if (skipped > 0) {
            activity.longToast(
                activity.getString(R.string.share_files_too_many, MAX_SHARED_FILES)
            )
        }
        if (activity.initialLoadComplete && activity.webViewOrNull != null) {
            if (injectable.isNotEmpty()) waitForComposerReady(25_000, ::runFileDropSequence)
        } else {
            pendingAutoAttach = true
        }
        activity.webViewOrNull?.postDelayed({
            if (hasManualFiles() && !activity.isFinishing) {
                activity.longToast(activity.getString(R.string.share_attach_manual))
            }
        }, 25_000)
    }

    /**
     * Copies [uri] into the cache dir under a sanitized name. The copy is
     * bounded at [maxBytes] (the share's remaining allowance): a provider can hand over a file
     * far larger than the phone can hold (or a stream that never ends),
     * and an unbounded copy would fill the cache before anyone could
     * attach anything. A declared size past the bound is refused before
     * a byte is copied; the stream itself is counted as it lands, since
     * a provider can understate its size. Either way the partial copy is
     * removed and the refusal is reported apart from an unreadable file.
     * The copy's name is reserved, never truncated into, so a same-name
     * share cannot overwrite or delete a copy still waiting to attach.
     */
    private fun copyToCache(uri: Uri, mime: String?, maxBytes: Long): CopyResult {
        var name = "shared_file_${System.currentTimeMillis()}"
        val (originalName, declaredSize) = displayNameAndSizeOf(uri)
        if (declaredSize > maxBytes) return CopyResult(null, tooLarge = true)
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
                        if (total > maxBytes) {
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
            // Without base64 payloads (files too large) only the manual "+ → Files" path remains.
            if (pendingInjectFiles.isNotEmpty()) waitForComposerReady(25_000, ::runFileDropSequence)
        }
        if (pendingAutoFocusText) {
            pendingAutoFocusText = false
            waitForComposerReady(25_000, ::settleComposerAfterAutoAttach)
        }
    }

    /**
     * Polls the page until the SPA has really loaded, then runs [action].
     *
     * Ready means the composer exists and the page has had no DOM mutation
     * for 2 s and no fetch/XHR start for 1.5 s (trackers installed at
     * document start in `window.__webgptLoad`; each poll pings the tracker
     * so its whole-document observer runs only while a reader is waiting,
     * not for the whole session). [maxMs] is a safety net: when it passes,
     * [action] runs anyway.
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
     * Feeds the pending shared files into the site's composer in one
     * drop. Each base64 payload is pushed into the page in chunks, then
     * Files are built in JavaScript and handed together to the
     * composer's `<input type=file>`, which runs the site's own attach
     * handler. Synthetic drag events are used only when the page has no
     * file input.
     */
    fun runFileDropSequence() {
        val webView = activity.webViewOrNull ?: return
        val files = pendingInjectFiles
        if (activity.isFinishing || files.isEmpty()) return
        pendingInjectFiles = emptyList() // consumed
        injectingUris = files.map { it.uri }

        webView.evaluateJavascript("window.__webgptFiles=[];", null)
        for (file in files) {
            val b64 = file.b64 ?: continue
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
            webView.evaluateJavascript(
                "(function(){window.__webgptFiles.push({name:${JSONObject.quote(file.name)}," +
                    "type:${JSONObject.quote(file.mime)},b64:window.__webgptFileB64});" +
                    "window.__webgptFileB64='';})();",
                null,
            )
        }

        // Mark the injection before dispatching: a file chooser that opens during or
        // right after it is the site re-triggering, not the user (see FileChooser).
        lastFileInjectionAt = SystemClock.elapsedRealtime()
        webView.evaluateJavascript(fileDropScript(), null)

        // The SPA can run a late hydration pass that steals focus, so re-assert
        // focus and the keyboard several times after the drop lands.
        for (delayMs in longArrayOf(500, 1500, 2500)) {
            webView.postDelayed({ settleComposerAfterAutoAttach() }, delayMs)
        }
        for (delayMs in longArrayOf(800, 2000)) {
            webView.postDelayed({ showKeyboardForComposer() }, delayMs)
        }
    }

    private fun fileDropScript(): String = """
        (function () {
          try {
            window.__webgptShareActiveUntil = Date.now() + 6000;
            var shared = window.__webgptFiles || [];
            window.__webgptFiles = null;
            window.__webgptFileB64 = null;
            var AB = window.${WebAppBridge.NAME};
            if (!shared.length) { if (AB && AB.onFileDropResult) AB.onFileDropResult(false, 'no data'); return; }
            var dt = new DataTransfer();
            var n = 0;
            for (var f = 0; f < shared.length; f++) {
              var bin = atob(shared[f].b64 || '');
              var bytes = new Uint8Array(bin.length);
              for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
              n += bin.length;
              dt.items.add(new File([bytes], shared[f].name, {type: shared[f].type}));
            }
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

    /** Bridge callback: the page accepted or rejected the injected files. */
    fun handleFileDropResult(ok: Boolean, detail: String?) {
        Log.i(TAG, "drop result: ${if (ok) "ok" else "failed"} $detail")
        val injected = injectingUris
        injectingUris = emptyList()
        if (ok) {
            // Attached: those copies leave the manual fallback so they
            // cannot hijack a later chooser. Copies too large to inject
            // stay queued there, and the user is pointed at them.
            pendingShareFileUris = pendingShareFileUris.filterNot { it in injected }
            if (hasManualFiles()) {
                pendingShareReceivedAt = SystemClock.elapsedRealtime()
                activity.longToast(activity.getString(R.string.share_attach_manual))
            }
        } else if (hasManualFiles()) {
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

        /** Most files taken from one share; the rest are said out loud. */
        private const val MAX_SHARED_FILES = 10

        /** Largest total copied into the cache per share; past this refused whole. */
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
              var L = window.__webgptLoad;
              if (!L) return el;
              // Keep the tracker's observer on while this poll
              // waits; it turns itself off once the polls stop.
              // The old site's splash/chips markers do not exist
              // on muse.ai, so quiet is the only ready signal.
              if (L.ping) L.ping();
              var now = Date.now();
              var domAge = now - L.lastMut, netAge = now - L.lastStart;
              return (el && domAge > 2000 && netAge > 1500)
                ? 'ready|' + domAge + '|' + netAge : 'wait|' + domAge + '|' + netAge;
            })();
        """.trimIndent()

        /** How long after a share the file chooser may hand over the pending file. */
        const val SHARE_ATTACH_WINDOW_MS = 60_000L
    }
}
