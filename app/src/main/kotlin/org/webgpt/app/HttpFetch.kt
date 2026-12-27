package org.webgpt.app

import android.util.Base64
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * Opens [url] for a native download or image fetch, following
 * redirects by hand, and returns the final response for the
 * caller to judge (callers accept a whole-body status only,
 * see [isWholeBodyStatus]).
 *
 * HttpURLConnection's own redirect following stops at a protocol
 * change, and the callers used to accept any 2xx or 3xx answer —
 * so an http-to-https upgrade (or any other redirect it would not
 * follow) saved the redirect page itself as the downloaded file
 * or image. Following by hand also fixes the cookie leak in the
 * automatic path: it resends the Cookie header to whatever host
 * the redirect names, handing the Muse session cookies to a
 * storage or CDN host that never asked for them. Here [cookies]
 * go only to the host they were read for; a redirect elsewhere
 * travels without them, as a browser would send it.
 *
 * A redirect that must not be followed — past the hop cap, to a
 * non-web scheme, or an https-to-http downgrade — is returned
 * as the 3xx response it is, so the caller's status check
 * refuses it out loud instead of saving its body.
 */
internal fun openHttpFollowingRedirects(
    url: String,
    userAgent: String,
    cookies: String?,
    accept: String,
    referer: String? = SiteConfig.HOME_URL,
): HttpURLConnection {
    val clean = url.trim()
    val scheme = clean.substringBefore(':', "").lowercase(Locale.ROOT)
    require(scheme == "http" || scheme == "https") {
        "unsupported link (${scheme.ifEmpty { "no scheme" }})"
    }
    var current = URL(clean)
    val cookieHost = current.host.lowercase(Locale.ROOT)
    var redirects = 0
    while (true) {
        val connection = (current.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", userAgent)
            if (!cookies.isNullOrEmpty() &&
                current.host.lowercase(Locale.ROOT) == cookieHost
            ) {
                setRequestProperty("Cookie", cookies)
            }
            // Page downloads name the page they came from; a fetch
            // that is not the page's (the update checker's, say)
            // passes no referer rather than claiming to be Muse.
            if (!referer.isNullOrEmpty()) {
                setRequestProperty("Referer", referer)
            }
            setRequestProperty("Accept", accept)
            // Byte-exact payloads: no transparent gzip around a binary
            // file. A server may still encode anyway; the body is read
            // through [decodedBodyStream], which undoes that instead of
            // saving the encoded bytes under the file's own name.
            setRequestProperty("Accept-Encoding", "identity")
        }
        val code = connection.responseCode
        val location = connection.getHeaderField("Location")?.trim()
        if (code !in REDIRECT_CODES || location.isNullOrEmpty() ||
            redirects >= MAX_REDIRECTS
        ) {
            return connection
        }
        val next = try {
            URL(current, location)
        } catch (t: Throwable) {
            return connection
        }
        if (next.protocol != "http" && next.protocol != "https") {
            return connection
        }
        // Never let a redirect talk an https fetch down to plain
        // http; the caller refuses the 3xx instead.
        if (current.protocol == "https" && next.protocol == "http") {
            return connection
        }
        connection.disconnect()
        current = next
        redirects++
    }
}

/**
 * Whether [code] answers a GET with the whole representation.
 *
 * Only 200 and 203 do. The rest of the 2xx family describes
 * something else: 201 and 202 are status answers about a
 * request, 204 and 205 carry no body at all (callers word
 * those as empty), 206 is one range of the file, and 226 is a
 * delta against a copy the phone does not hold. Accepting any
 * 2xx saved those bodies under the file's own name — worst,
 * a 206 slice, whose Content-Length honestly matches the
 * slice, so the truncation check passed and a piece of the
 * file was reported as the whole download, image or update.
 */
internal fun isWholeBodyStatus(code: Int): Boolean =
    code == 200 || code == 203

/**
 * Whether the response declares itself one range of a larger
 * body. A Content-Range header belongs on a 206; beside a
 * whole-body status it means the bytes are a piece wearing a
 * whole answer's clothes, and Content-Length will match the
 * piece, so no length check downstream can catch it.
 */
internal fun HttpURLConnection.declaresPartialBody(): Boolean =
    !getHeaderField("Content-Range").isNullOrBlank()

/**
 * The response body with any content encoding undone, ready to save.
 *
 * The fetch asks for identity encoding, but a server (or a CDN in
 * front of it) may gzip anyway. Because the request named an
 * encoding itself, HttpURLConnection does no transparent decoding,
 * so reading the raw stream would save gzip bytes as the .pdf or
 * .png and report success. Gzip is undone here — a layer or two of
 * it, since the header may list it twice — and any other encoding
 * (brotli, deflate) is refused out loud: saving bytes this app
 * cannot decode under the file's own name is worse than failing
 * the download with a reason. Callers count and cap the decoded
 * bytes, so an encoding that expands without end still meets the
 * same size ceiling as a plain body.
 */
internal fun HttpURLConnection.decodedBodyStream(): InputStream {
    val encodings = contentEncodingTokens()
    if (encodings.isEmpty()) return inputStream
    if (encodings.size > MAX_ENCODING_LAYERS || encodings.any { it != "gzip" }) {
        throw IOException(
            "unsupported content encoding: " +
                encodings.joinToString(", ").take(MAX_ENCODING_NAME_CHARS)
        )
    }
    var stream: InputStream = inputStream
    repeat(encodings.size) { stream = GZIPInputStream(stream) }
    return stream
}

/** The first bytes of a body, with [stream] rewound to deliver them again. */
internal class PeekedBody(
    val stream: InputStream,
    val prefix: ByteArray,
    val prefixLength: Int,
)

/**
 * Reads the first bytes of this body and rewinds, so the caller can
 * judge what actually arrived before opening a file for it and
 * still copy the whole body from [PeekedBody.stream]. A stream
 * answering a read with zero bytes stalls the worker for good, as
 * in the copy loops, so that is refused here too.
 */
internal fun InputStream.peekBodyPrefix(): PeekedBody {
    val buffered = BufferedInputStream(this, BODY_PREFIX_BYTES * 2)
    buffered.mark(BODY_PREFIX_BYTES * 2)
    val prefix = ByteArray(BODY_PREFIX_BYTES)
    var length = 0
    while (length < prefix.size) {
        val read = buffered.read(prefix, length, prefix.size - length)
        if (read < 0) break
        if (read == 0) throw IOException("download stalled")
        length += read
    }
    buffered.reset()
    return PeekedBody(buffered, prefix, length)
}

/**
 * Whether a body opening as a web page ([looksLikeWebPage])
 * should be refused under [declaredMime]. An expired or
 * signed-out link often answers 200 with a sign-in page, and
 * not only under a generic binary type or no type at all: a
 * storage host or proxy can dress that page in the file's own
 * type — application/pdf, image/png — and a check that trusts
 * a specific label saves the page under the file's or
 * picture's name. Only types whose honest bytes can open
 * like a page are exempt, in the body below.
 */
internal fun webPageCheckApplies(
    declaredMime: String?,
    htmlNamed: Boolean = false,
): Boolean {
    // A download that is itself a page may open like one.
    if (htmlNamed) return false
    val type = declaredMime ?: return true
    // Words can legitimately open with a tag (a text file
    // quoting markup), and an XML body — an SVG picture, an
    // XHTML page — can carry page tags of its own. Those
    // declared types are taken at their word.
    if (type.startsWith("text/") || type == "image/svg+xml" ||
        type == "application/xml" || type.endsWith("+xml")
    ) {
        return false
    }
    // Everything else — no type, the generic binary type, or a
    // specific binary or picture type such as application/pdf
    // or image/png — cannot honestly open as a web page. A
    // sign-in page wearing that type is still a sign-in page,
    // so the bytes decide instead of the label.
    return true
}

/**
 * Whether the first bytes of a body are a web page, whatever
 * type the server claimed. Only a page's own opening counts —
 * a doctype or an html/head/body tag at the start, past a
 * byte-order mark and blank space, or after an XML
 * declaration or a comment — so a text file that merely
 * mentions a tag further in, an SVG, or a JSON answer is not
 * mistaken for one.
 */
internal fun looksLikeWebPage(prefix: ByteArray, length: Int): Boolean {
    var start = 0
    if (length >= 3 &&
        prefix[0] == 0xEF.toByte() && prefix[1] == 0xBB.toByte() &&
        prefix[2] == 0xBF.toByte()
    ) {
        start = 3
    }
    while (start < length && prefix[start].isPageBlank()) start++
    if (matchesAscii(prefix, start, length, "<!--") ||
        matchesAscii(prefix, start, length, "<?xml")
    ) {
        // A comment or XML declaration can precede the page itself;
        // the page tag then sits somewhere in the prefix, not at
        // its start.
        return WEB_PAGE_TAGS.any { tag ->
            (start until length).any { matchesTag(prefix, it, length, tag) }
        }
    }
    if (matchesTag(prefix, start, length, "<!doctype html")) return true
    return WEB_PAGE_TAGS.any { matchesTag(prefix, start, length, it) }
}

private val WEB_PAGE_TAGS = listOf("<html", "<head", "<body")

private fun Byte.isPageBlank(): Boolean =
    this == ' '.code.toByte() || this == '\t'.code.toByte() ||
        this == '\r'.code.toByte() || this == '\n'.code.toByte() ||
        this == 0x0C.toByte()

/** [word] at [at] in [prefix], ASCII case-insensitively. */
private fun matchesAscii(prefix: ByteArray, at: Int, length: Int, word: String): Boolean {
    if (at + word.length > length) return false
    for (i in word.indices) {
        val byte = prefix[at + i].toInt() and 0xFF
        val lowered = if (byte in 'A'.code..'Z'.code) byte + 32 else byte
        if (lowered != word[i].code) return false
    }
    return true
}

/**
 * [tag] at [at], ended like a tag: blank space, a slash, the
 * closing bracket, or the end of the prefix. A longer name that
 * merely starts the same way ("<header", "<bodyguard") is a
 * different element, not the page opening.
 */
private fun matchesTag(prefix: ByteArray, at: Int, length: Int, tag: String): Boolean {
    if (!matchesAscii(prefix, at, length, tag)) return false
    val after = at + tag.length
    if (after >= length) return true
    val byte = prefix[after]
    return byte.isPageBlank() || byte == '>'.code.toByte() ||
        byte == '/'.code.toByte()
}

private const val BODY_PREFIX_BYTES = 512

/**
 * The declared body length, or null when it cannot be trusted as
 * the length of what [decodedBodyStream] will produce. Content-
 * Length counts the encoded bytes, so beside a content encoding
 * it would make every honest download look truncated (or, past
 * the size cap, refuse one that would have decoded small); the
 * callers' counting and caps still guard the decoded stream.
 */
internal fun HttpURLConnection.declaredBodyLength(): Long? {
    if (contentEncodingTokens().isNotEmpty()) return null
    return getHeaderField("Content-Length")
        ?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
}

/**
 * The server's own checksum for the body, checked while it is
 * copied, or a check that always passes when none was named.
 *
 * Length alone cannot catch a body that arrived the right size
 * but with wrong bytes in it — a proxy or storage host serving a
 * stale or damaged copy of exactly the declared length passes
 * every counting check and is saved as the real download or
 * picture. A server that names a digest has said what the bytes
 * must hash to, so they are held to it: Repr-Digest covers the
 * representation data this app saves, and Content-Digest covers
 * the content as sent, which is the same bytes only when no
 * content encoding wraps them (beside gzip it would hash the
 * encoded stream, so it is not read there). Only sha-256 and
 * sha-512 count; a weaker or malformed value names no check,
 * as a junk Retry-After names no wait, instead of failing a
 * download over a header this app cannot use. Contradictory
 * values for one algorithm are kept both, so they fail: at
 * most one of them can be the body that arrived.
 */
internal class BodyDigestCheck private constructor(
    private val checks: List<Pair<MessageDigest, ByteArray>>,
) {
    private var verdict: Boolean? = null

    /** Whether the server named a usable digest at all. */
    val named: Boolean get() = checks.isNotEmpty()

    fun update(buffer: ByteArray, offset: Int, length: Int) {
        for ((digest, _) in checks) digest.update(buffer, offset, length)
    }

    /** True when every named digest matches the bytes fed in. */
    fun matches(): Boolean {
        verdict?.let { return it }
        val result = checks.all { (digest, expected) ->
            MessageDigest.isEqual(digest.digest(), expected)
        }
        verdict = result
        return result
    }

    companion object {
        internal fun of(connection: HttpURLConnection): BodyDigestCheck {
            val named = ArrayList<Pair<String, ByteArray>>()
            named += parseDigestHeaders(connection.headerValues("Repr-Digest"))
            if (connection.contentEncodingTokens().isEmpty()) {
                named += parseDigestHeaders(connection.headerValues("Content-Digest"))
            }
            val checks = named
                .distinctBy { (algorithm, expected) ->
                    algorithm + ":" + expected.joinToString(",")
                }
                .map { (algorithm, expected) ->
                    MessageDigest.getInstance(algorithm) to expected
                }
            return BodyDigestCheck(checks)
        }
    }
}

/** Every value of [name], however the server capitalised it. */
private fun HttpURLConnection.headerValues(name: String): List<String> =
    runCatching {
        headerFields.entries
            .filter { it.key != null && it.key.equals(name, ignoreCase = true) }
            .flatMap { it.value.orEmpty() }
    }.getOrDefault(emptyList())

/**
 * Usable digests from structured-field dictionary values such as
 * sha-256=:base64:, sha-512=:base64: — parameters after a
 * semicolon are not part of the value. Anything else (another
 * algorithm, a value not wrapped in colons, base64 that does
 * not decode to that algorithm's length) is passed over.
 */
internal fun parseDigestHeaders(values: List<String>): List<Pair<String, ByteArray>> {
    val found = ArrayList<Pair<String, ByteArray>>()
    for (value in values) {
        if (value.length > MAX_DIGEST_HEADER_CHARS) continue
        for (entry in value.split(',')) {
            if (found.size >= MAX_DIGEST_ENTRIES) return found
            val pair = entry.substringBefore(';')
            val equals = pair.indexOf('=')
            if (equals < 0) continue
            val (algorithm, length) = when (
                pair.substring(0, equals).trim().lowercase(Locale.ROOT)
            ) {
                "sha-256" -> "SHA-256" to 32
                "sha-512" -> "SHA-512" to 64
                else -> continue
            }
            val encoded = pair.substring(equals + 1).trim()
            if (encoded.length < 2 || !encoded.startsWith(":") ||
                !encoded.endsWith(":")
            ) {
                continue
            }
            val decoded = runCatching {
                Base64.decode(encoded.substring(1, encoded.length - 1), Base64.DEFAULT)
            }.getOrNull() ?: continue
            if (decoded.size == length) found += algorithm to decoded
        }
    }
    return found
}

private const val MAX_DIGEST_HEADER_CHARS = 4096
private const val MAX_DIGEST_ENTRIES = 8

/**
 * How long a refused fetch should wait before trying again, in
 * the coarsest unit that does not understate it, or null when
 * the server named no wait.
 *
 * A 429 or 503 that carries Retry-After is the server saying
 * exactly when a retry stands a chance; reporting only the
 * status code leaves the person pressing again at once, which
 * earns the same refusal and can lengthen the limit. GitHub
 * answers a spent rate limit with 403 or 429 and an
 * X-RateLimit-Reset epoch instead, so that header is read for
 * those two codes when Retry-After is absent. Any other code
 * keeps the plain failure wording: a wait beside a 404 would
 * promise a retry that cannot help.
 */
internal class RetryWait(val quantity: Int, val pluralsRes: Int, val english: String)

internal fun HttpURLConnection.retryWait(nowMillis: Long = System.currentTimeMillis()): RetryWait? {
    val code = responseCode
    val seconds = when (code) {
        429, 503 -> parseRetryAfterSeconds(getHeaderField("Retry-After"), nowMillis)
            ?: if (code == 429) {
                parseRateLimitResetSeconds(getHeaderField("X-RateLimit-Reset"), nowMillis)
            } else {
                null
            }
        403 -> parseRateLimitResetSeconds(getHeaderField("X-RateLimit-Reset"), nowMillis)
        else -> null
    } ?: return null
    return retryWaitForSeconds(seconds)
}

/**
 * Seconds named by a Retry-After header: a plain count, or an
 * HTTP-date the wait runs until. Zero, a past date, and
 * anything unparseable name no wait at all, so the caller
 * keeps its plain wording instead of inventing one.
 */
internal fun parseRetryAfterSeconds(header: String?, nowMillis: Long): Long? {
    val value = header?.trim().orEmpty()
    if (value.isEmpty()) return null
    if (value.all { it.isDigit() }) {
        // A count past nine digits is not a wait anyone can
        // act on, and reading it risks overflow for nothing.
        if (value.length > MAX_RETRY_DIGITS) return null
        return value.toLongOrNull()?.takeIf { it > 0 }
    }
    for (pattern in HTTP_DATE_PATTERNS) {
        val parsed = try {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
                isLenient = false
            }.parse(value)
        } catch (t: Throwable) {
            null
        } ?: continue
        val waitMillis = parsed.time - nowMillis
        if (waitMillis <= 0) return null
        return (waitMillis + 999) / 1000
    }
    return null
}

/** Seconds until an X-RateLimit-Reset epoch, or null if none is ahead. */
internal fun parseRateLimitResetSeconds(header: String?, nowMillis: Long): Long? {
    val value = header?.trim().orEmpty()
    // An epoch in seconds is ten digits for centuries yet;
    // past that the header is not a reset time anyone sent.
    if (value.isEmpty() || value.length > MAX_RESET_DIGITS ||
        !value.all { it.isDigit() }
    ) {
        return null
    }
    val resetMillis = (value.toLongOrNull() ?: return null) * 1000
    val waitMillis = resetMillis - nowMillis
    if (waitMillis <= 0) return null
    return (waitMillis + 999) / 1000
}

/** [seconds] rounded up to whole minutes, hours or days past a minute. */
internal fun retryWaitForSeconds(seconds: Long): RetryWait = when {
    seconds < 60 -> RetryWait(
        seconds.toInt(), R.plurals.retry_wait_seconds,
        if (seconds == 1L) "1 second" else "$seconds seconds",
    )
    seconds < 3600 -> {
        val minutes = ((seconds + 59) / 60).toInt()
        RetryWait(
            minutes, R.plurals.retry_wait_minutes,
            if (minutes == 1) "1 minute" else "$minutes minutes",
        )
    }
    seconds < 86_400 -> {
        val hours = ((seconds + 3599) / 3600).toInt()
        RetryWait(
            hours, R.plurals.retry_wait_hours,
            if (hours == 1) "1 hour" else "$hours hours",
        )
    }
    else -> {
        val days = ((seconds + 86_399) / 86_400).toInt()
        RetryWait(
            days, R.plurals.retry_wait_days,
            if (days == 1) "1 day" else "$days days",
        )
    }
}

/** Bare encoding tokens from the header, identity (no encoding) dropped. */
private fun HttpURLConnection.contentEncodingTokens(): List<String> =
    getHeaderField("Content-Encoding")
        ?.split(',')
        ?.map { it.trim().lowercase(Locale.ROOT) }
        ?.filter { it.isNotEmpty() && it != "identity" }
        .orEmpty()

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_RETRY_DIGITS = 9
private const val MAX_RESET_DIGITS = 10
private val HTTP_DATE_PATTERNS = listOf(
    "EEE, dd MMM yyyy HH:mm:ss zzz",
    "EEEE, dd-MMM-yy HH:mm:ss zzz",
    "EEE MMM d HH:mm:ss yyyy",
)
private const val MAX_ENCODING_LAYERS = 3
private const val MAX_ENCODING_NAME_CHARS = 64
private const val MAX_REDIRECTS = 5
private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 60_000
