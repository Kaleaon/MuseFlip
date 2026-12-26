package org.webgpt.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * Answers the site's file-input requests (onShowFileChooser) for the main
 * WebView and for popups: a pending shared file, or the system picker with an
 * optional camera entry.
 *
 * What the page asked for is honoured: the accept types narrow the picker
 * (and keep the camera entry out when a photo would not fit), a single-file
 * input gets a single pick, and a save request gets a create-document
 * picker instead of an open one. Before this, every request got the same
 * any-file, multi-pick, camera-always chooser, so a photo-only or
 * document-only input could be handed a file the page then rejected, and
 * the camera permission was asked even for a pick no photo could satisfy.
 */
internal class FileChooser(private val activity: MainActivity) {

    /** One page request, normalised from [WebChromeClient.FileChooserParams]. */
    private class Request(
        /** Concrete MIME types the page accepts; empty means anything. */
        val acceptTypes: List<String>,
        val multiple: Boolean,
        val save: Boolean,
        val title: CharSequence?,
        val filenameHint: String?,
    ) {
        /** A camera photo is a JPEG, so the camera only fits an image-accepting page. */
        val cameraFits: Boolean
            get() = !save &&
                (acceptTypes.isEmpty() || acceptTypes.any { it.startsWith("image/") })
    }

    private var callback: ValueCallback<Array<Uri>>? = null
    private var pendingRequest: Request? = null
    private var pendingCameraUri: Uri? = null
    private var pendingCameraFile: File? = null

    /** The system picker is waiting for the camera permission prompt. */
    private var waitingForCameraPermission = false

    /** Returns true: the request is always taken, even if it ends up cancelled. */
    fun open(
        source: WebView,
        newCallback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams?,
    ): Boolean {
        callback?.onReceiveValue(null)
        callback = newCallback
        val request = requestFrom(params)
        pendingRequest = request

        if (!request.save && source === activity.webViewOrNull && handOverSharedFiles(request.multiple)) return true
        // A popup's chooser (an OAuth page, or a popup-embedded input) deliberately skips the
        // pending share: the file was shared to the main composer, and only the main WebView's
        // attach flow may consume it. A save request skips it too: the page is asking where
        // to put a file, not for one to attach.

        // CAMERA is declared in the manifest, so Android requires the runtime permission to be
        // held before a capture intent starts, or the camera app fails silently. Ask first and
        // show the chooser from the permission result — but only when a photo could actually
        // satisfy this request.
        if (request.cameraFits && !activity.hasPermission(Manifest.permission.CAMERA)) {
            waitingForCameraPermission = true
            try {
                ActivityCompat.requestPermissions(
                    activity, arrayOf(Manifest.permission.CAMERA), RequestCodes.CAMERA_FOR_CHOOSER
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Camera permission request failed", t)
                waitingForCameraPermission = false
                launch(includeCamera = false)
            }
        } else {
            launch(includeCamera = request.cameraFits)
        }
        return true
    }

    private fun requestFrom(params: WebChromeClient.FileChooserParams?): Request {
        if (params == null) return Request(emptyList(), multiple = true, save = false, null, null)
        val mode = runCatching { params.mode }.getOrDefault(
            WebChromeClient.FileChooserParams.MODE_OPEN
        )
        return Request(
            acceptTypes = normalizeAccept(runCatching { params.acceptTypes }.getOrNull()),
            multiple = mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE,
            save = mode == WebChromeClient.FileChooserParams.MODE_SAVE,
            title = runCatching { params.title }.getOrNull()?.takeIf { it.isNotBlank() },
            // getFilenameHint arrived in API 26; the Schok (27) has it, older
            // phones the app still installs on must not be asked for it.
            filenameHint = if (Build.VERSION.SDK_INT >= 26) {
                runCatching { params.filenameHint }.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                null
            },
        )
    }

    /**
     * The page's accept list as concrete MIME types. Entries may be MIME
     * types, bare extensions (".pdf") or a comma-joined mix; anything that
     * maps to no known type is dropped, and a list that ends up empty — or
     * that contains the any-file wildcard — means anything goes.
     */
    private fun normalizeAccept(raw: Array<String>?): List<String> {
        val out = linkedSetOf<String>()
        raw?.forEach { entry ->
            entry.split(',').forEach { part ->
                val token = part.trim().lowercase().substringBefore(';').trim()
                when {
                    token.isEmpty() -> Unit
                    token.contains('/') -> out.add(token)
                    else -> MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(token.removePrefix("."))
                        ?.let { out.add(it.lowercase()) }
                }
            }
        }
        return if ("*/*" in out) emptyList() else out.toList()
    }

    /**
     * Gives the pending shared files to the page, but only to the main
     * WebView's attach flow and only inside the share transaction window.
     * A multi-file input gets them all at once; a single-file input gets
     * the first and the rest stay queued for the next press.
     *
     * @return true if this call answered the chooser request.
     */
    private fun handOverSharedFiles(multiple: Boolean): Boolean {
        val share = activity.share
        if (share.hasManualFiles() &&
            SystemClock.elapsedRealtime() - share.pendingShareReceivedAt > ShareHandler.SHARE_ATTACH_WINDOW_MS
        ) {
            // The transaction is over. Drop the files so they can never hijack this or a later
            // picker, and fall through to the system chooser so the user can still pick manually.
            Log.i(TAG, "pending shared files expired (attach window closed)")
            share.clearPending()
        }
        if (!share.hasManualFiles()) return false

        if (SystemClock.elapsedRealtime() - share.lastFileInjectionAt < RETRIGGER_IGNORE_MS) {
            Log.i(TAG, "ignoring site re-trigger after injection")
            finish(null)
            return true
        }

        val files = share.consumeManualFiles(multiple)
        if (files.isEmpty()) return false
        Log.i(TAG, "onShowFileChooser: returning ${files.size} pending shared file(s)")
        finish(files.toTypedArray())
        // The site only commits a pending attachment while the composer is focused shortly after
        // the file lands. Unattended, it drops the file about a second later. Focus the composer
        // several times inside that window.
        SETTLE_DELAYS_MS.forEach { delay ->
            activity.webView.postDelayed(share::settleComposerAfterAutoAttach, delay)
        }
        return true
    }

    private fun launch(includeCamera: Boolean) {
        val request = pendingRequest
            ?: Request(emptyList(), multiple = true, save = false, null, null)
        val contentIntent = Intent(
            if (request.save) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_GET_CONTENT
        ).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            when (request.acceptTypes.size) {
                0 -> type = "*/*"
                1 -> type = request.acceptTypes[0]
                else -> {
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, request.acceptTypes.toTypedArray())
                }
            }
            if (request.multiple && !request.save) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            if (request.save && request.filenameHint != null) {
                putExtra(Intent.EXTRA_TITLE, request.filenameHint)
            }
        }
        val cameraIntent = if (includeCamera && request.cameraFits) createCameraIntent() else null

        val chooser = Intent.createChooser(
            contentIntent,
            request.title ?: activity.getString(
                if (request.save) R.string.save_file else R.string.select_file
            ),
        )
        if (cameraIntent != null) {
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
        }
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(chooser, RequestCodes.FILE_CHOOSER)
        } catch (t: Throwable) {
            // No picker/camera app (or it died launching): answer the page
            // with "cancelled" and say so, instead of silently hanging the
            // attach button on a keypad phone with no other feedback.
            Log.e(TAG, "File chooser failed", t)
            forgetCameraFile(delete = true)
            activity.longToast(activity.getString(R.string.file_picker_unavailable))
            finish(null)
        }
    }

    private fun createCameraIntent(): Intent? = try {
        // A previous capture file that never became an attachment is an
        // empty placeholder; do not leave one behind per attach attempt.
        forgetCameraFile(delete = pendingCameraFile?.length() == 0L)
        val file = File(activity.cacheDir, "camera_capture_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        pendingCameraUri = uri
        pendingCameraFile = file
        Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            // Some camera apps re-read the capture for EXIF rotation or thumbnails and crash
            // on a missing read grant, so both are granted.
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    } catch (e: Exception) {
        Log.e(TAG, "Camera setup failed", e)
        forgetCameraFile(delete = true)
        null
    }

    /** @return true if the result belonged to the file chooser. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != RequestCodes.FILE_CHOOSER) return false
        if (callback == null) return true
        val request = pendingRequest

        if (resultCode != Activity.RESULT_OK) {
            forgetCameraFile(delete = true)
            finish(null)
            return true
        }

        val clip = data?.clipData
        val picked: List<Uri> = when {
            clip != null -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            data?.data != null -> listOf(data.data!!)
            else -> emptyList()
        }
        // No data means the camera app wrote into our output file.
        val captured = if (picked.isEmpty()) {
            pendingCameraUri?.takeIf {
                pendingCameraFile?.length().let { size -> size != null && size > 0 }
            }?.also { Log.i(TAG, "Camera capture result: $it") }
        } else {
            null
        }
        val all = if (captured != null) listOf(captured) else picked
        // A single-file page gets one file even if the picker let several
        // through, and an empty pick is a cancellation, not an empty attach.
        val results = all.take(if (request?.multiple == true) all.size else 1)
            .takeIf { it.isNotEmpty() }?.toTypedArray()
        if (results == null && pendingCameraFile != null && picked.isEmpty()) {
            activity.longToast(activity.getString(R.string.camera_no_photo))
        }
        // The capture file survives only when it is the attachment; picking
        // an existing file instead used to leave the empty placeholder in
        // the cache until the 48-hour sweep.
        forgetCameraFile(delete = captured == null)
        finish(results)
        return true
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != RequestCodes.CAMERA_FOR_CHOOSER || !waitingForCameraPermission) return
        waitingForCameraPermission = false
        // Show the chooser either way, with the camera entry only if the permission was granted.
        val granted = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (callback != null) {
            launch(includeCamera = granted)
        } else {
            pendingRequest = null
        }
    }

    /** Drops the pending callback without answering it (activity teardown). */
    fun release() {
        callback = null
        pendingRequest = null
        waitingForCameraPermission = false
        // An unwritten capture placeholder is litter; a written photo is
        // left for the cache sweep rather than deleted under the page.
        if (pendingCameraFile?.length() == 0L) forgetCameraFile(delete = true)
    }

    private fun finish(results: Array<Uri>?) {
        callback?.onReceiveValue(results)
        callback = null
        pendingRequest = null
    }

    private fun forgetCameraFile(delete: Boolean) {
        if (delete) pendingCameraFile?.takeIf { it.exists() }?.delete()
        pendingCameraUri = null
        pendingCameraFile = null
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG

        /** The site re-opens its file input right after a programmatic attach; that must not attach twice. */
        const val RETRIGGER_IGNORE_MS = 4000L

        val SETTLE_DELAYS_MS = longArrayOf(200, 500, 900, 1400)
    }
}
