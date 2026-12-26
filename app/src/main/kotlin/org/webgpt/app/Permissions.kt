package org.webgpt.app

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * True if the runtime permission is currently granted.
 *
 * Fail-soft: the check itself can throw (a blank name is rejected, and a
 * dying package service can fail the ask), and every caller sits on a
 * must-not-die path (voice/camera, downloads, the file picker). A failed
 * check answers "not granted", so the caller asks for the permission or
 * says it was denied instead of the app closing.
 */
internal fun Context.hasPermission(permission: String): Boolean {
    if (permission.isBlank()) return false
    return try {
        ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }
}

/** Request codes for activity results and runtime permission prompts. */
internal object RequestCodes {
    const val FILE_CHOOSER = 1001
    const val CAMERA_FOR_CHOOSER = 1002
    const val MEDIA_FOR_WEB = 1003
    const val STORAGE_FOR_DOWNLOAD = 1004
}
