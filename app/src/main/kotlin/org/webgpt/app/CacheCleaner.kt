package org.webgpt.app

import android.content.Context
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * Deletes cache files the app created for camera captures and shared content
 * once they are older than [CacheFiles.MAX_AGE_MS]. Runs on a worker thread.
 *
 * Every step fails alone: one unreadable entry, one folder that will not
 * list, or a thread that will not start must not stop the rest of the
 * sweep. On a phone with little storage, a sweep that quietly gives up
 * at the first stuck file lets temporary copies pile up for good.
 */
internal object CacheCleaner {

    private const val TAG = SiteConfig.LOG_TAG

    /** Deepest folder nesting the sweep will follow inside an aged folder. */
    private const val MAX_DEPTH = 8

    /** The cache folder for files shared into or out of the app, created on demand. */
    fun sharedFilesDir(context: Context): File {
        // cacheDir itself can be unreadable (or null) on a dying
        // storage mount; that must fail the one share, whose caller
        // already answers a copy it cannot reserve, not the app.
        // The bare relative folder names a place nothing can be
        // reserved in, so the share fails soft instead of here.
        val cacheDir = runCatching { context.cacheDir }.getOrNull()
        if (cacheDir == null) {
            logWarn("cache folder unreadable; shared files folder unavailable")
            return File(CacheFiles.SHARED_DIR)
        }
        val dir = File(cacheDir, CacheFiles.SHARED_DIR)
        runCatching {
            // A plain file sitting where the folder belongs (a leftover
            // from a half-finished write) would make every later share
            // fail: mkdirs cannot replace it and no file can be reserved
            // inside it. The name is this app's own, inside its own
            // cache, so clear it and make the folder properly.
            if (dir.exists() && !dir.isDirectory) dir.delete()
            if (!dir.isDirectory) dir.mkdirs()
        }.onFailure { logWarn("shared files folder not ready", it) }
        return dir
    }

    fun sweep(context: Context) {
        val cacheDir = runCatching { context.cacheDir }.getOrNull() ?: return
        runCatching {
            thread(name = "cache-sweep") {
                val now = System.currentTimeMillis()
                // Each folder on its own: trouble listing the cache root
                // must not skip the shared folder, or the other way round.
                runCatching { sweepFolder(cacheDir, inSharedDir = false, now = now) }
                    .onFailure { logWarn("cache sweep failed", it) }
                runCatching {
                    sweepFolder(File(cacheDir, CacheFiles.SHARED_DIR), inSharedDir = true, now = now)
                }.onFailure { logWarn("shared cache sweep failed", it) }
            }
        }.onFailure { logWarn("cache sweep did not start", it) }
    }

    private fun sweepFolder(folder: File, inSharedDir: Boolean, now: Long) {
        val files = runCatching { folder.listFiles() }.getOrNull() ?: return
        for (file in files) {
            // One entry that throws (gone mid-listing, unreadable, a
            // name the filesystem chokes on) is skipped, never fatal
            // to the entries after it.
            runCatching { sweepEntry(file, inSharedDir, now, depth = 0) }
                .onFailure { logWarn("cache sweep skipped ${file.name}", it) }
        }
    }

    private fun sweepEntry(file: File, inSharedDir: Boolean, now: Long, depth: Int) {
        if (!CacheFiles.shouldSweep(inSharedDir, file.name, now - file.lastModified())) return
        if (file.isDirectory && !isLinkElsewhere(file)) {
            // An aged folder the app owns (everything in the shared
            // folder, its own prefixed names in the root): clear the
            // aged contents first, since delete() alone only takes an
            // empty folder and a stranded tree would stay forever.
            // Contents are judged by age alone, whatever they are
            // named; a fresh file inside keeps its folder for now.
            // A link to a folder elsewhere is never followed: deleting
            // through it would reach outside the cache.
            if (depth < MAX_DEPTH) {
                val children = runCatching { file.listFiles() }.getOrNull().orEmpty()
                for (child in children) {
                    runCatching { sweepEntry(child, inSharedDir = true, now = now, depth = depth + 1) }
                        .onFailure { logWarn("cache sweep skipped ${child.name}", it) }
                }
            }
            if (!runCatching { file.listFiles() }.getOrNull().isNullOrEmpty()) return
        }
        if (file.exists() && !file.delete()) {
            logWarn("cache sweep could not delete ${file.name}")
        }
    }

    /**
     * True when [file] is a link whose real home is not its parent
     * folder, so following it would leave the cache. Comparing the
     * canonical parent with the folder it was listed from keeps this
     * honest even where the cache path itself goes through a link.
     */
    /**
     * A log line that cannot take the sweep (or a share) down with
     * it: several of these sit in failure handlers, where a throw
     * would skip the folder still waiting its turn.
     */
    private fun logWarn(message: String, error: Throwable? = null) {
        runCatching {
            if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
        }
    }

    private fun isLinkElsewhere(file: File): Boolean = runCatching {
        val parent = file.absoluteFile.parentFile ?: return@runCatching true
        file.canonicalFile.parentFile != parent.canonicalFile
    }.getOrDefault(true)
}
