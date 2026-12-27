package org.webgpt.app

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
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

/** Bare encoding tokens from the header, identity (no encoding) dropped. */
private fun HttpURLConnection.contentEncodingTokens(): List<String> =
    getHeaderField("Content-Encoding")
        ?.split(',')
        ?.map { it.trim().lowercase(Locale.ROOT) }
        ?.filter { it.isNotEmpty() && it != "identity" }
        .orEmpty()

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_ENCODING_LAYERS = 3
private const val MAX_ENCODING_NAME_CHARS = 64
private const val MAX_REDIRECTS = 5
private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 60_000
