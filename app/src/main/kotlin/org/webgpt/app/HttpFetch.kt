package org.webgpt.app

import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Opens [url] for a native download or image fetch, following
 * redirects by hand, and returns the final response for the
 * caller to judge (callers accept 2xx only).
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
 * as the 3xx response it is, so the caller's 2xx check refuses
 * it out loud instead of saving its body.
 */
internal fun openHttpFollowingRedirects(
    url: String,
    userAgent: String,
    cookies: String?,
    accept: String,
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
            setRequestProperty("Referer", SiteConfig.HOME_URL)
            setRequestProperty("Accept", accept)
            // Byte-exact payloads: no transparent gzip around a binary file.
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

private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_REDIRECTS = 5
private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 60_000
