package org.webgpt.app

import android.util.Log
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import java.net.URLDecoder
import java.util.Locale

/** File-name helpers shared by downloads and shared files. */
object FileNames {

    private const val TAG = SiteConfig.LOG_TAG
    /** Generic type used when nothing better is known. */
    const val DEFAULT_MIME = "application/octet-stream"

    private const val MAX_NAME_LENGTH = 200

    /**
     * The same cap in UTF-8 bytes: 200 CJK or emoji characters are far more
     * than a folder entry holds (255 bytes), and the save paths add a
     * clash number on top, so the byte length is capped too.
     */
    private const val MAX_NAME_BYTES = 200

    /** Longest suffix still treated as an extension worth keeping whole. */
    private const val MAX_EXTENSION_LENGTH = 16

    /**
     * Characters a phone folder cannot hold: path separators, the FAT set,
     * and control characters. A site or a sharing app can put any of them
     * in a name; left in, the save fails instead of landing cleaned up.
     */
    private val UNSAFE_NAME_CHARS = Regex("[\\u0000-\\u001F\\u007F/:*?\"<>|\\\\]")

    /** RFC 5987 form: filename*=UTF-8''informe%202026.pdf (language tag allowed). */
    private val DISPOSITION_EXTENDED = Regex(
        "filename\\*=\\s*(?:[^';\\s]+)?'[^']*'([^;]+)",
        RegexOption.IGNORE_CASE,
    )

    /** Plain quoted form: filename="a;b.pdf" (a quoted semicolon is part of the name). */
    private val DISPOSITION_QUOTED = Regex(
        "filename=\\s*\"([^\"]+)\"",
        RegexOption.IGNORE_CASE,
    )

    /** Plain form: filename=x.pdf (trailing parameters allowed). */
    private val DISPOSITION_PLAIN = Regex(
        "filename=\\s*(?:UTF-8'')?([^\";]+)",
        RegexOption.IGNORE_CASE,
    )

    /** Extensions recognised when a name is nothing but ".ext". */
    private val KNOWN_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk", "zip",
        "md", "txt", "html", "htm", "csv", "json", "png", "jpg", "jpeg",
        "webp", "gif", "svg", "avif", "bmp", "mp3", "ogg", "wav", "mp4",
        "webm", "mov", "epub", "ics", "vcf",
    )

    /** A MIME type shape worth handing to MediaStore or an intent. */
    private val MIME_SHAPE = Regex("[a-z0-9!#$&^_.+\\-]+/[a-z0-9!#$&^_.+\\-]+")

    /** MimeTypeMap misses some of these (docx, md) on a number of devices. */
    private val MIME_EXTENSIONS = mapOf(
        "application/pdf" to "pdf",
        "application/msword" to "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "text/markdown" to "md",
        "text/x-markdown" to "md",
        "text/plain" to "txt",
        "text/html" to "html",
        "text/csv" to "csv",
        "application/json" to "json",
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/svg+xml" to "svg",
        "image/avif" to "avif",
        "image/bmp" to "bmp",
        "audio/mpeg" to "mp3",
        "audio/ogg" to "ogg",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "video/mp4" to "mp4",
        "video/webm" to "webm",
    )

    /**
     * Makes a site- or provider-supplied name safe to save under: unsafe
     * characters become underscores, a leading dot (a hidden file, or a
     * bare "." / "..") and trailing dots and spaces go, and the length is
     * capped in characters and UTF-8 bytes, keeping a plausible extension
     * whole. An over-long suffix after the last dot is not an extension:
     * keeping it whole used to ask for a negative-length stem and crash
     * the save outright.
     */
    fun sanitize(name: String): String {
        var n = dropUnpairedSurrogates(name.replace(UNSAFE_NAME_CHARS, "_"))
            .trim()
            .trimEnd('.', ' ')
        if (n.isEmpty()) return "download"
        // A bare known extension (".pdf") keeps its type under a plain
        // stem; any other leading dot is a hidden-file marker and goes.
        if (n.startsWith(".") && n.substring(1).lowercase(Locale.ROOT) in KNOWN_EXTENSIONS) {
            return "download$n"
        }
        n = n.trimStart('.').trim().trimEnd('.', ' ')
        if (n.isEmpty()) return "download"

        val dot = n.lastIndexOf('.')
        val extension = if (dot > 0 && isExtension(n.substring(dot + 1))) {
            n.substring(dot)
        } else {
            ""
        }
        var stem = if (extension.isEmpty()) n else n.substring(0, dot)
        stem = stem.trimEnd('.', ' ')
        if (stem.isEmpty()) stem = "download"

        val stemCharLimit = MAX_NAME_LENGTH - extension.length
        if (stem.length > stemCharLimit) stem = stem.substring(0, stemCharLimit)
        stem = dropDanglingHighSurrogate(stem).trimEnd('.', ' ')
        val stemByteLimit = MAX_NAME_BYTES - extension.toByteArray(Charsets.UTF_8).size
        while (stem.isNotEmpty() && stem.toByteArray(Charsets.UTF_8).size > stemByteLimit) {
            stem = dropLastCodePoint(stem)
        }
        stem = stem.trimEnd('.', ' ')
        if (stem.isEmpty()) stem = "download"
        return stem + extension
    }

    /** Sanitizes a provider-supplied display name for use inside the cache directory. */
    fun sanitizeShared(name: String): String {
        if (name.trim().trim('.', ' ').isEmpty()) return "shared_file"
        return sanitize(name)
    }

    private fun isExtension(suffix: String): Boolean =
        suffix.length in 1..MAX_EXTENSION_LENGTH && suffix.all { it.isLetterOrDigit() }

    /** A provider name can carry half an emoji; a lone half cannot be saved. */
    private fun dropUnpairedSurrogates(text: String): String {
        if (text.none { it.isSurrogate() }) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                    out.append(c).append(text[i + 1])
                    i += 2
                }
                c.isSurrogate() -> {
                    out.append('_')
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun dropDanglingHighSurrogate(text: String): String =
        if (text.isNotEmpty() && text.last().isHighSurrogate()) text.dropLast(1) else text

    private fun dropLastCodePoint(text: String): String =
        if (text.length >= 2 && text.last().isLowSurrogate() && text[text.length - 2].isHighSurrogate()) {
            text.dropLast(2)
        } else {
            text.dropLast(1)
        }

    /**
     * The file name from a Content-Disposition header, or null if it has none.
     * RFC 5987 filename* wins over the plain token. Both are percent-decoded,
     * and '+' is kept literal (URLDecoder would turn it into a space). A
     * filename* that will not decode falls back to the plain token instead
     * of losing the name entirely.
     */
    fun fromDisposition(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrEmpty()) return null
        DISPOSITION_EXTENDED.find(contentDisposition)?.let { match ->
            decode(match.groupValues[1].trim().trim('"'))?.let { return it }
            Log.w(TAG, "filename* would not decode; trying the plain filename")
        }
        val plain = DISPOSITION_QUOTED.find(contentDisposition)
            ?: DISPOSITION_PLAIN.find(contentDisposition)
        plain?.let { match ->
            val name = match.groupValues[1].trim()
            if (name.isEmpty()) return null
            if (!name.contains('%')) return name
            return decode(name) ?: name
        }
        return null
    }

    private fun decode(value: String): String? =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrNull()

    /** Best file name for a download: Content-Disposition first, then the URL and MIME type. */
    fun fromDownload(url: String?, contentDisposition: String?, mimeType: String?): String {
        val fromHeader = fromDisposition(contentDisposition)?.let(::sanitize)
        if (!fromHeader.isNullOrEmpty()) return fromHeader
        return sanitize(URLUtil.guessFileName(url, contentDisposition, mimeType))
    }

    /** The MIME type in the header of a data URL ("data:image/png;base64,..."), or [DEFAULT_MIME]. */
    fun mimeOfDataUrl(dataUrl: String): String {
        val trimmed = dataUrl.trimStart()
        if (!trimmed.startsWith("data:", ignoreCase = true)) return DEFAULT_MIME
        val comma = trimmed.indexOf(',').takeIf { it >= 0 } ?: trimmed.length
        val mime = trimmed.substring("data:".length, comma)
            .substringBefore(';')
            .trim()
            .lowercase(Locale.ROOT)
            .replace(" ", "")
        return if (MIME_SHAPE.matches(mime)) mime else DEFAULT_MIME
    }

    /** File extension (without the dot) for [mime], or null if unknown. */
    fun extensionForMime(mime: String?): String? {
        if (mime == null) return null
        val type = mime.substringBefore(';').trim().lowercase(Locale.ROOT).replace(" ", "")
        if (!MIME_SHAPE.matches(type)) return null
        val extension = MIME_EXTENSIONS[type]
            ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        return extension?.trim()?.trimStart('.')?.takeIf { isExtension(it) }
    }
}
