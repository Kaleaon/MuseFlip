package org.webgpt.app

import android.content.ContentValues
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Writes new files into the public Download folder: through MediaStore on
 * Android 10 and later, as plain files below that. Every save in the app goes
 * through here (file downloads, blob exports, images).
 *
 * A save that fails partway must not leave a broken file behind: callers
 * hand the [Target] back to [discard] on any failure, which removes the
 * partial entry. Saving under a name already in the folder never replaces
 * the older file either: MediaStore numbers its entry, and the plain-file
 * path below Android 10 (the Schok) picks a numbered name itself, where
 * opening the file directly would silently overwrite the earlier save.
 * [Target.displayName] is the name actually used, for the saved toast.
 */
internal class DownloadFolder(private val activity: MainActivity) {

    /**
     * Where a file is written. [legacyFile] is set below Android 10 only,
     * [item] on Android 10 and later only; [displayName] may differ from
     * the requested name when the folder already held it.
     */
    class Target(
        val stream: OutputStream,
        val legacyFile: File?,
        val displayName: String,
        val item: Uri?,
    )

    /** Opens an output stream for a new file. [mime] is left out of the entry when it is null. */
    fun open(displayName: String, mime: String?): Target {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                if (mime != null) put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val resolver = activity.contentResolver
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val item = resolver.insert(collection, values)
                ?: throw IOException("Failed to create download entry")
            val stream = try {
                resolver.openOutputStream(item)
                    ?: throw IOException("Failed to open output stream")
            } catch (e: Exception) {
                // The entry exists even though nothing can be written to
                // it; remove it instead of leaving an empty download.
                runCatching { resolver.delete(item, null, null) }
                throw e
            }
            return Target(stream, null, storedName(item) ?: displayName, item)
        }
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = uniqueFile(dir, displayName)
        val stream = try {
            FileOutputStream(file)
        } catch (e: Exception) {
            // The name was free a moment ago, so an empty file here is
            // this save's own stub, never an earlier download.
            runCatching { file.delete() }
            throw e
        }
        return Target(stream, file, file.name, null)
    }

    /** Removes a partial save after a failure. Safe on a closed stream. */
    fun discard(target: Target) {
        runCatching { target.stream.close() }
        val removed = runCatching {
            when {
                target.item != null ->
                    activity.contentResolver.delete(target.item, null, null) > 0
                target.legacyFile != null -> target.legacyFile.delete()
                else -> false
            }
        }.getOrDefault(false)
        if (!removed) {
            Log.w(SiteConfig.LOG_TAG, "partial download not removed: ${target.displayName}")
        }
    }

    /** The name MediaStore actually stored, which numbers name clashes. */
    private fun storedName(item: Uri): String? = runCatching {
        activity.contentResolver.query(
            item,
            arrayOf(MediaStore.Downloads.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotEmpty() } else null
        }
    }.getOrNull()

    /** [displayName] in [dir], numbered "name (1).ext" style until free. */
    private fun uniqueFile(dir: File, displayName: String): File {
        val first = File(dir, displayName)
        if (!first.exists()) return first
        val dot = displayName.lastIndexOf('.')
        val base = if (dot > 0) displayName.substring(0, dot) else displayName
        val extension = if (dot > 0) displayName.substring(dot) else ""
        var number = 1
        while (true) {
            val candidate = File(dir, "$base ($number)$extension")
            if (!candidate.exists()) return candidate
            number++
        }
    }

    /** Below Android 10 the file bypasses MediaStore, so tell the media scanner about it. */
    fun scanLegacy(file: File?, mime: String) {
        if (file == null) return
        runCatching {
            MediaScannerConnection.scanFile(activity, arrayOf(file.absolutePath), arrayOf(mime), null)
        }.onFailure { Log.w(SiteConfig.LOG_TAG, "MediaScanner failed", it) }
    }
}
