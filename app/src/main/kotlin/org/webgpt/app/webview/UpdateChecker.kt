package org.webgpt.app.webview

import org.webgpt.app.SiteConfig
import org.webgpt.app.declaredBodyLength
import org.webgpt.app.decodedBodyStream
import org.webgpt.app.declaresPartialBody
import org.webgpt.app.isWholeBodyStatus
import org.webgpt.app.openHttpFollowingRedirects
import org.webgpt.app.retryWait
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Self-update against GitHub releases (Joe, Dec 24, 2026: check for a newer
 * build, show it, download it, verify it, ask before installing — D-pad
 * friendly, standing requirement for all his apps).
 *
 * Flow: [checkForUpdates] reads the latest stable release of
 * [SiteConfig.RELEASES_REPO]; if it is newer and carries an
 * `app-release.apk` asset, [downloadAndVerify] downloads that asset into the
 * app's external files `updates/` dir and verifies it BEFORE any install
 * prompt: package name must equal the installed app's, versionCode must be
 * higher, the signing certificate must match the installed app's signer, and
 * the SHA-256 must match the release asset digest when GitHub provides one.
 * Only then does the caller ask the user and hand the file to the system
 * package installer (which re-checks the signature itself).
 *
 * Until a persistent release signing key + release channel exist (Joe's open
 * calls), there may be no releases at all — the check then honestly reports
 * "no releases" / up to date instead of inventing an update. Debug-signed CI
 * artifacts are not releases and are never offered here.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val REPO_API = "https://api.github.com/repos/${SiteConfig.RELEASES_REPO}/releases"
    private const val USER_AGENT = SiteConfig.UPDATER_USER_AGENT
    private const val APK_ASSET = "app-release.apk"
    private const val UPDATES_DIR = "updates"

    /** The releases list is a few KB; anything near this is not GitHub answering. */
    private const val MAX_RELEASES_BYTES = 1_000_000L

    /**
     * Hard ceiling for an update download, known size or not. The app itself
     * is a few MB; without a ceiling a wrong or hostile asset URL could fill
     * the phone before the size check at the end ever ran.
     */
    private const val MAX_APK_BYTES = 200L * 1024 * 1024

    /** One stable GitHub release, as much of it as the update flow needs. */
    data class ReleaseInfo(
        val version: String,
        val pageUrl: String,
        val apkUrl: String?,
        val apkName: String?,
        val apkSize: Long,
        val apkDigest: String?,
        val updateAvailable: Boolean
    )

    fun interface Callback {
        /** [info] null + [errorMessage] non-null when the check itself failed. */
        fun onResult(info: ReleaseInfo?, errorMessage: String?)
    }

    /**
     * Fetches the GitHub releases and compares the latest stable tag with
     * [currentVersion]. [cb] is invoked on a worker thread.
     */
    @JvmStatic
    fun checkForUpdates(currentVersion: String, cb: Callback) {
        // The answer is delivered exactly once and a callback that throws
        // (its dialog could not open, say) must not kill the worker or get
        // a second answer out of an error path.
        fun deliver(info: ReleaseInfo?, errorMessage: String?) {
            try {
                cb.onResult(info, errorMessage)
            } catch (t: Throwable) {
                Log.e(TAG, "update check callback failed", t)
            }
        }
        try {
            thread(name = "update-check") {
                try {
                    val releases = JSONArray(downloadText(REPO_API))
                    if (releases.length() == 0) {
                        deliver(null, "No releases found yet")
                        return@thread
                    }
                    val latest = (0 until releases.length())
                        .mapNotNull { releases.optJSONObject(it) }
                        .firstOrNull {
                            !it.optBoolean("prerelease", false) &&
                                !it.optBoolean("draft", false)
                        }
                    if (latest == null) {
                        // Only pre-releases exist: report "no update" rather
                        // than nudging users onto them.
                        deliver(
                            ReleaseInfo(currentVersion, "", null, null, 0L, null, false),
                            null
                        )
                        return@thread
                    }
                    val latestVersion = normalizeVersion(latest.optString("tag_name", ""))
                    var apkUrl: String? = null
                    var apkName: String? = null
                    var apkSize = 0L
                    var apkDigest: String? = null
                    val assets = latest.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            if (asset.optString("name", "") != APK_ASSET) continue
                            apkUrl = asset.optString("browser_download_url", "")
                                .ifEmpty { null }
                            apkName = asset.optString("name", APK_ASSET)
                            apkSize = asset.optLong("size", 0L)
                            apkDigest = asset.optString("digest", "").ifEmpty { null }
                            break
                        }
                    }
                    deliver(
                        ReleaseInfo(
                            version = latestVersion,
                            pageUrl = latest.optString("html_url", ""),
                            apkUrl = apkUrl,
                            apkName = apkName,
                            apkSize = apkSize,
                            apkDigest = apkDigest,
                            updateAvailable = compareVersions(latestVersion, currentVersion) > 0
                        ), null
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "checkForUpdates failed", t)
                    deliver(null, t.message ?: "network error")
                }
            }
        } catch (t: Throwable) {
            // The worker could not even start; the caller is still owed an
            // answer instead of a button that says checking forever.
            Log.e(TAG, "update check could not start", t)
            deliver(null, t.message ?: "network error")
        }
    }

    /**
     * Downloads [info]'s APK (reusing an already-downloaded, still-valid copy
     * of the same version) and verifies it. [onStatus] and [onDone] run on a
     * worker thread; [onDone] gets the verified file, or null + a plain
     * reason. Nothing is installed here — the caller asks the user first.
     */
    @JvmStatic
    fun downloadAndVerify(
        context: Context,
        info: ReleaseInfo,
        onStatus: (String) -> Unit,
        onDone: (File?, String?) -> Unit
    ) {
        // Status and the final answer are delivered through guards: a
        // status line that cannot show must not abort a good download,
        // and a final callback that throws must not be answered twice
        // out of the error path below.
        fun status(message: String) {
            try {
                onStatus(message)
            } catch (t: Throwable) {
                Log.e(TAG, "update status callback failed", t)
            }
        }
        fun done(file: File?, errorMessage: String?) {
            try {
                onDone(file, errorMessage)
            } catch (t: Throwable) {
                Log.e(TAG, "update download callback failed", t)
            }
        }
        try {
            thread(name = "update-download") {
                var part: File? = null
                try {
                    val url = info.apkUrl
                        ?: throw IllegalStateException("release has no APK asset")
                    require(url.startsWith("https://")) { "update URL is not HTTPS" }
                    require(info.apkSize <= MAX_APK_BYTES) {
                        "update is too large to download"
                    }
                    val dir = updatesDir(context)
                    val safeName = (info.apkName ?: APK_ASSET)
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .ifEmpty { APK_ASSET }
                    val dest = File(dir, safeName)

                    // Reuse a pending download of this exact version if it verifies.
                    if (dest.isFile && dest.length() > 0 &&
                        (info.apkSize <= 0L || dest.length() == info.apkSize)
                    ) {
                        val problem = verifyApk(context, dest, info)
                        if (problem == null) {
                            status("Update already downloaded and verified")
                            done(dest, null)
                            return@thread
                        }
                        Log.w(TAG, "pending update failed verification, re-downloading: $problem")
                        dest.delete()
                    }

                    status("Downloading v${info.version}…")
                    val partFile = File(dir, "$safeName.part")
                    part = partFile
                    downloadToFile(
                        url, partFile,
                        if (info.apkSize > 0L) info.apkSize else MAX_APK_BYTES
                    )
                    if (info.apkSize > 0L && partFile.length() != info.apkSize) {
                        val got = partFile.length()
                        throw IllegalStateException(
                            "download incomplete ($got of ${info.apkSize} bytes)"
                        )
                    }
                    if (dest.exists()) dest.delete()
                    check(partFile.renameTo(dest)) {
                        "could not store the downloaded update"
                    }
                    part = null

                    status("Verifying download…")
                    val problem = verifyApk(context, dest, info)
                    if (problem != null) {
                        dest.delete()
                        done(null, problem)
                        return@thread
                    }
                    done(dest, null)
                } catch (t: Throwable) {
                    // A failed or oversized download leaves no partial file
                    // behind to fill the phone or be mistaken for an update.
                    try {
                        part?.delete()
                    } catch (ignored: Throwable) {
                        Log.w(TAG, "partial update could not be removed", ignored)
                    }
                    Log.e(TAG, "downloadAndVerify failed", t)
                    done(null, t.message ?: "download failed")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "update download could not start", t)
            done(null, t.message ?: "download failed")
        }
    }

    /**
     * Returns null when [file] is a safe update for the installed app, else a
     * plain-language reason it must not be offered for install.
     */
    @JvmStatic
    fun verifyApk(context: Context, file: File, info: ReleaseInfo? = null): String? =
        try {
            verifyApkChecked(context, file, info)
        } catch (t: Throwable) {
            // An unreadable file, a package service that dies mid-ask, or a
            // signer that cannot be read is a reason not to offer the
            // install, never a crash out of the check that exists to say no.
            Log.e(TAG, "verifyApk failed", t)
            "download could not be checked"
        }

    private fun verifyApkChecked(context: Context, file: File, info: ReleaseInfo?): String? {
        // Digest first when GitHub published one ("sha256:<hex>").
        val digest = info?.apkDigest
        if (digest != null && digest.startsWith("sha256:", ignoreCase = true)) {
            val expected = digest.substringAfter(':').trim().lowercase()
            val actual = sha256Hex(file)
            if (actual != expected) return "download does not match the release checksum"
        }
        val pm = context.packageManager
        val archive = archiveInfo(pm, file)
            ?: return "downloaded file is not a readable app package"
        if (archive.packageName != context.packageName) {
            return "download is a different app (${archive.packageName})"
        }
        if (info != null &&
            normalizeVersion(archive.versionName) != normalizeVersion(info.version)
        ) {
            return "download version ${archive.versionName} is not v${info.version}"
        }
        val installed = try {
            installedInfo(pm, context.packageName)
        } catch (t: Throwable) {
            return "could not read the installed app"
        }
        if (versionCodeOf(archive) <= versionCodeOf(installed)) {
            return "download is not newer than the installed version"
        }
        val archiveSigners = signerDigests(archive)
        val installedSigners = signerDigests(installed)
        if (archiveSigners.isEmpty() || installedSigners.isEmpty() ||
            archiveSigners.intersect(installedSigners).isEmpty()
        ) {
            return "download is signed with a different key than the installed app"
        }
        return null
    }

    /**
     * A previously downloaded update APK awaiting install, if any. Never
     * deleted here. Asked on the Settings open path, so a storage answer
     * that throws reads as "nothing waiting" instead of closing Settings.
     */
    @JvmStatic
    fun pendingUpdateApk(context: Context): File? =
        try {
            updatesDir(context).listFiles { f ->
                f.isFile && f.length() > 0 && f.name.endsWith(".apk")
            }?.maxByOrNull { it.lastModified() }
        } catch (t: Throwable) {
            Log.e(TAG, "pending update check failed", t)
            null
        }

    private fun updatesDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, UPDATES_DIR)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("update folder could not be opened")
        }
        return dir
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            // Schok is SDK 27: the pre-28 signature path.
            PackageManager.GET_SIGNATURES
        }

    private fun archiveInfo(pm: PackageManager, file: File): PackageInfo? {
        val info = pm.getPackageArchiveInfo(file.absolutePath, signatureFlags()) ?: return null
        // Old Android versions only populate signatures once the archive path
        // is set as the source dir.
        info.applicationInfo?.let {
            it.sourceDir = file.absolutePath
            it.publicSourceDir = file.absolutePath
        }
        return info
    }

    private fun installedInfo(pm: PackageManager, packageName: String): PackageInfo =
        pm.getPackageInfo(packageName, signatureFlags())

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signerDigests(info: PackageInfo): Set<String> {
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        return certs.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                // A zero-byte read would spin this worker for
                // good; the file is unreadable, so say so.
                if (read == 0) throw java.io.IOException("update file could not be read")
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun downloadText(url: String): String {
        val conn = open(url, "application/vnd.github+json")
        try {
            // Whole-body statuses only: a 206 slice of the
            // release list, or a status body, is not the list.
            check(isWholeBodyStatus(conn.responseCode) && !conn.declaresPartialBody()) {
                httpFailureWording(conn, "update check failed")
            }
            // A declared size past the cap is refused before the
            // body is read; beside a content encoding the header
            // counts encoded bytes and is not read at all, and
            // the counting below caps the decoded stream instead.
            val expected = conn.declaredBodyLength()
            check(expected == null || expected <= MAX_RELEASES_BYTES) {
                "release list too large"
            }
            var total = 0L
            val bytes = conn.decodedBodyStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    // A zero-byte read with more promised would
                    // spin this worker for good; call it a stall.
                    if (read == 0) throw java.io.IOException("update check stalled")
                    total += read
                    check(total <= MAX_RELEASES_BYTES) { "release list too large" }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            // A connection that drops mid-list can end the stream
            // cleanly; without the declared-length check the short
            // body reaches the JSON parser as a mystery instead of
            // the incomplete answer it is. An empty body is no
            // list either.
            check(total > 0L) { "update check arrived empty" }
            check(expected == null || total == expected) {
                "update check incomplete ($total of $expected bytes)"
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadToFile(url: String, dest: File, maxBytes: Long) {
        val conn = open(url, "application/octet-stream")
        try {
            // Whole-body statuses only: a 206 slice of the APK
            // is not the update, however well its length matches.
            check(isWholeBodyStatus(conn.responseCode) && !conn.declaresPartialBody()) {
                httpFailureWording(conn, "download failed")
            }
            // A declared size past the ceiling is refused before
            // the partial file is opened; beside a content
            // encoding the header counts encoded bytes and is
            // not read at all, and the counting below caps the
            // decoded stream instead.
            val expected = conn.declaredBodyLength()
            check(expected == null || expected <= maxBytes) {
                "download is larger than expected"
            }
            var total = 0L
            conn.decodedBodyStream().use { input ->
                dest.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        // A zero-byte read with more promised would
                        // spin this worker for good; call it a stall
                        // and the partial file is removed upstream.
                        if (read == 0) throw java.io.IOException("download stalled")
                        total += read
                        check(total <= maxBytes) { "download is larger than expected" }
                        output.write(buffer, 0, read)
                    }
                }
            }
            // A connection that drops mid-APK can end the stream
            // cleanly. The release size catches that when GitHub
            // declared one; the response's own declared length
            // catches it when it did not, instead of leaving the
            // short file for the package check to puzzle over.
            // An empty body is not an update either.
            check(total > 0L) { "download arrived empty" }
            check(expected == null || total == expected) {
                "download incomplete ($total of $expected bytes)"
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * A refused update fetch in words: the status, and — when
     * the server named a wait (GitHub's rate limit answers 403
     * or 429 with a reset time) — how long to wait before
     * checking again, instead of a bare code that invites an
     * immediate second press into the same limit.
     */
    private fun httpFailureWording(conn: HttpURLConnection, what: String): String {
        val wait = conn.retryWait()
        return if (wait != null) {
            "$what (HTTP ${conn.responseCode}) — wait about ${wait.english} and try again"
        } else {
            "$what (HTTP ${conn.responseCode})"
        }
    }

    /**
     * Opens an update fetch through the shared redirect-following
     * path, not HttpURLConnection's automatic following: a release
     * asset redirects to a storage host, and that hop gets the
     * same rules as a page download — hop cap, no https-to-http
     * downgrade, no non-web scheme, a refused redirect returned
     * as the 3xx for the caller's status check to refuse out
     * loud. No cookies and no referer travel: this fetch is not
     * the page's, and GitHub is not owed either.
     */
    private fun open(url: String, accept: String): HttpURLConnection =
        openHttpFollowingRedirects(url, USER_AGENT, null, accept, referer = null)

    /** "v6.18-release" -> "6.18", "v6.18" -> "6.18", "6.18" -> "6.18". */
    @JvmStatic
    fun normalizeVersion(tag: String?): String {
        var t = tag.orEmpty().trim()
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1)
        val dash = t.indexOf('-')
        if (dash > 0) t = t.substring(0, dash)
        return t.trim()
    }

    /** Compares dotted version numbers component by component. Missing components count as 0. */
    @JvmStatic
    fun compareVersions(a: String, b: String): Int {
        val left = normalizeVersion(a).split('.')
        val right = normalizeVersion(b).split('.')
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrNull(i)?.let(::leadingNumber) ?: 0
            val r = right.getOrNull(i)?.let(::leadingNumber) ?: 0
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    /** "18rc1" -> 18, "x" -> 0. */
    private fun leadingNumber(s: String): Int = s.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
}
