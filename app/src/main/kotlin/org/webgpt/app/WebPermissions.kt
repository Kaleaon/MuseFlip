package org.webgpt.app

import android.Manifest
import android.util.Log
import android.webkit.PermissionRequest
import android.widget.Toast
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
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            try {
                if (!NavigationPolicy.isSiteHost(request.origin?.host)) {
                    request.denyQuietly()
                    return@runOnUiThread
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
                    ActivityCompat.requestPermissions(activity, missing.toTypedArray(), RequestCodes.MEDIA_FOR_WEB)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "onPermissionRequest failed", t)
            }
        }
    }

    fun onRequestPermissionsResult(requestCode: Int) {
        if (requestCode != RequestCodes.MEDIA_FOR_WEB) return
        val request = pending ?: return
        pending = null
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
        val granted = request.resources.filter { resource ->
            androidPermissionFor(resource)?.let(activity::hasPermission) == true
        }
        try {
            if (granted.isEmpty()) request.deny() else request.grant(granted.toTypedArray())
        } catch (t: Throwable) {
            Log.e(TAG, "grantWebPermissionRequest failed", t)
            return
        }
        // A no at the Android dialog otherwise looks like a dead
        // voice or camera button: the page is told no and nothing
        // on screen says why, or how to allow it later. Name what
        // stayed off. A request for something MuseFlip never
        // shares (protected media id, MIDI) is explained the same
        // way instead of failing silently.
        val deniedMedia = request.resources.filter { resource ->
            androidPermissionFor(resource) != null && resource !in granted
        }
        if (explainDenial && deniedMedia.isNotEmpty()) {
            val what = when {
                deniedMedia.size > 1 -> activity.getString(R.string.media_microphone_and_camera)
                deniedMedia.single() == PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    activity.getString(R.string.media_microphone)
                else -> activity.getString(R.string.media_camera)
            }
            Toast.makeText(
                activity,
                activity.getString(R.string.media_permission_denied, what),
                Toast.LENGTH_LONG,
            ).show()
        } else if (granted.isEmpty() && request.resources.none { androidPermissionFor(it) != null }) {
            Toast.makeText(activity, R.string.media_permission_unsupported, Toast.LENGTH_LONG).show()
        }
    }

    private fun androidPermissionFor(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        else -> null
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
