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
 * That pick claims the name by creating the empty file atomically, not by
 * checking whether it exists first: saves run on their own threads (a
 * download, a blob export, an image), and two same-named saves that both
 * saw the name free would open one file between them and write over each
 * other, both reporting success. An exists check would also walk through
 * a dangling link of that name and truncate whatever it points at; the
 * atomic create refuses the name instead and numbers past it.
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

    /**
     * Opens an output stream for a new file. [mime] is left out of the entry
     * when it is null. The name is sanitized here as well as by callers, so
     * no future caller can hand in a path, a blank, or a bare "." and have
     * the save land outside the folder or on top of the folder itself.
     */
    fun open(displayName: String, mime: String?): Target {
        val safeName = FileNames.sanitize(displayName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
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
            } catch (e: Throwable) {
                // The entry exists even though nothing can be written to
                // it; remove it instead of leaving an empty download.
                runCatching { resolver.delete(item, null, null) }
                throw e
            }
            return Target(stream, null, storedName(item) ?: safeName, item)
        }
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.isDirectory) dir.mkdirs()
        if (!dir.isDirectory) {
            // Missing folder that could not be made (storage gone, permission
            // taken back between the check and this thread), or a plain file
            // sitting where the folder belongs. Say so plainly instead of
            // failing inside the stream open with a bare path error.
            throw IOException("Download folder is not available")
        }
        val file = claimFile(dir, safeName)
        val stream = try {
            FileOutputStream(file)
        } catch (e: Throwable) {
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
            // Discard is the failure path itself; a log line that
            // cannot be written must not turn it into a new failure.
            runCatching {
                Log.w(SiteConfig.LOG_TAG, "partial download not removed: ${target.displayName}")
            }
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

    /**
     * Claims [displayName] in [dir] by creating it empty, numbering
     * "name (1).ext" style past every name already taken. The create is the
     * claim: it succeeds for exactly one saver, so a same-named save on
     * another thread numbers past instead of sharing the file. Numbering is
     * bounded — a folder already holding a thousand of the name fails the
     * save with a reason instead of walking names without end. A create
     * that throws (permission, storage gone) is not a taken name and
     * propagates as the failure it is.
     */
    private fun claimFile(dir: File, displayName: String): File {
        val first = File(dir, displayName)
        if (first.createNewFile()) return first
        val dot = displayName.lastIndexOf('.')
        val base = if (dot > 0) displayName.substring(0, dot) else displayName
        val extension = if (dot > 0) displayName.substring(dot) else ""
        for (number in 1..MAX_NUMBERED) {
            val candidate = File(dir, "$base ($number)$extension")
            if (candidate.createNewFile()) return candidate
        }
        throw IOException("Download folder already holds $MAX_NUMBERED files named $displayName")
    }

    /** Below Android 10 the file bypasses MediaStore, so tell the media scanner about it. */
    fun scanLegacy(file: File?, mime: String) {
        if (file == null) return
        runCatching {
            MediaScannerConnection.scanFile(activity, arrayOf(file.absolutePath), arrayOf(mime), null)
        }.onFailure {
            runCatching { Log.w(SiteConfig.LOG_TAG, "MediaScanner failed", it) }
        }
    }

    private companion object {
        /** Numbered names tried past a taken one before the save gives up. */
        const val MAX_NUMBERED = 999
    }
}
