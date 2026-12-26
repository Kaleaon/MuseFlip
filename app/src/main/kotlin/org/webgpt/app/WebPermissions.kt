package org.webgpt.app

import android.Manifest
import android.util.Log
import android.webkit.PermissionRequest
import androidx.core.app.ActivityCompat

/**
 * Handles the site's camera and microphone requests:
 *  - only for allowlisted origins,
 *  - the missing Android permission is requested at runtime,
 *  - only what the user actually approved is granted.
 */
internal class WebPermissions(private val activity: MainActivity) {

    private var pending: PermissionRequest? = null

    fun handle(request: PermissionRequest) {
        // Posting to the UI thread can itself fail while the activity
        // is being torn down; the page still gets its no.
        try {
            activity.runOnUiThread { handleOnUi(request) }
        } catch (t: Throwable) {
            request.denyQuietly()
        }
    }

    private fun handleOnUi(request: PermissionRequest) {
        // Every request must be answered exactly once: a request
        // left hanging leaves the page's voice or camera button
        // dead with no word, even when the app is on its way out.
        if (activity.isFinishing || activity.isDestroyed) {
            request.denyQuietly()
            return
        }
        try {
            if (!NavigationPolicy.isSiteHost(request.origin?.host)) {
                request.denyQuietly()
                return
            }
            val missing = request.resources
                .mapNotNull(::androidPermissionFor)
                .filterNot(activity::hasPermission)
                .distinct()
            if (missing.isEmpty()) {
                grant(request)
            } else {
                pending?.denyQuietly()
                pending = request
                try {
                    ActivityCompat.requestPermissions(activity, missing.toTypedArray(), RequestCodes.MEDIA_FOR_WEB)
                } catch (t: Throwable) {
                    // The Android dialog never opened, so no
                    // result will ever arrive for this request:
                    // drop the pending copy before the outer
                    // catch answers the page and says so.
                    if (pending === request) pending = null
                    throw t
                }
            }
        } catch (t: Throwable) {
            logError("onPermissionRequest failed", t)
            if (pending === request) pending = null
            request.denyQuietly()
            if (!activity.isFinishing && !activity.isDestroyed) {
                activity.longToast(R.string.media_permission_failed)
            }
        }
    }

    fun onRequestPermissionsResult(requestCode: Int) {
        if (requestCode != RequestCodes.MEDIA_FOR_WEB) return
        val request = pending ?: return
        pending = null
        // The dialog answered after the app started closing: turn
        // the page down instead of granting a dead request.
        if (activity.isFinishing || activity.isDestroyed) {
            request.denyQuietly()
            return
        }
        grant(request, explainDenial = true)
    }

    /**
     * The page withdrew its request (it navigated away, or its
     * WebView went) while the Android permission dialog was up.
     * Drop the pending copy so the dialog's answer is not later
     * granted to a dead request, and say nothing: the page that
     * wanted the camera or microphone is no longer asking.
     */
    fun cancelled(request: PermissionRequest) {
        if (pending === request) pending = null
    }

    private fun grant(request: PermissionRequest, explainDenial: Boolean = false) {
        // Reading what was asked for can itself fail on a request
        // whose page already went; that path arrives here from the
        // Android dialog's answer with no outer guard, so answer
        // the page no instead of closing over a dead request.
        val resources = try {
            request.resources
        } catch (t: Throwable) {
            logError("reading permission request failed", t)
            request.denyQuietly()
            return
        }
        val granted = resources.filter { resource ->
            androidPermissionFor(resource)?.let(activity::hasPermission) == true
        }
        try {
            if (granted.isEmpty()) request.deny() else request.grant(granted.toTypedArray())
        } catch (t: Throwable) {
            logError("grantWebPermissionRequest failed", t)
            return
        }
        // A no at the Android dialog otherwise looks like a dead
        // voice or camera button: the page is told no and nothing
        // on screen says why, or how to allow it later. Name what
        // stayed off. A request for something MuseFlip never
        // shares (protected media id, MIDI) is explained the same
        // way instead of failing silently.
        val deniedMedia = resources.filter { resource ->
            androidPermissionFor(resource) != null && resource !in granted
        }
        if (explainDenial && deniedMedia.isNotEmpty()) {
            // Reading the words is guarded like the toast itself: the
            // page has already been answered, so a wording failure
            // must not close the app over a settled request.
            val what = runCatching {
                when {
                    deniedMedia.size > 1 ->
                        activity.getString(R.string.media_microphone_and_camera)
                    deniedMedia.single() == PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        activity.getString(R.string.media_microphone)
                    else -> activity.getString(R.string.media_camera)
                }
            }.getOrNull()
            if (what != null) activity.longToast(R.string.media_permission_denied, what)
        } else if (resources.any { androidPermissionFor(it) == null }) {
            // Something in the ask is never shared. When nothing
            // was granted that is the whole story; when the
            // microphone or camera was granted beside it, say the
            // rest was turned down instead of leaving that part
            // silently missing. An ask for nothing at all gets no
            // toast: there is nothing to explain.
            val message = if (granted.isEmpty()) {
                R.string.media_permission_unsupported
            } else {
                R.string.media_permission_partly_unsupported
            }
            activity.longToast(message)
        }
    }

    private fun androidPermissionFor(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        else -> null
    }

    /** A log line must never take the answer to the page down with it. */
    private fun logError(message: String, t: Throwable) {
        runCatching { Log.e(TAG, message, t) }
    }

    private fun PermissionRequest.denyQuietly() {
        try {
            deny()
        } catch (ignored: Throwable) {
            // The request may already be answered or its WebView gone.
        }
    }

    private companion object {
        const val TAG = SiteConfig.LOG_TAG
    }
}
