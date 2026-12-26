package org.webgpt.app

import android.content.Context
import android.net.Uri
import android.widget.Toast
import java.util.Locale

/**
 * Decides where a navigation goes: inside the app, to the system browser, or nowhere.
 *
 * The allowlist itself lives in [SiteConfig.ALLOWED_HOSTS]. This file holds the
 * rules for the sign-in chain, which are the same for any site that logs in through Google.
 */
object NavigationPolicy {

    enum class Decision {
        /** Let the WebView load the URL itself. */
        LOAD,

        /** Hand the URL to the system browser or another app. */
        OPEN_EXTERNALLY,

        /** Drop the navigation. */
        BLOCK,
    }

    /**
     * Second sign-in hop, confirmed on a device: after accounts.youtube.com,
     * Google sets the session cookie on its country domain, accounts.google.<suffix>.
     * The suffix depends on the account's country, so the hop is checked against
     * Google's own list (https://www.google.com/supported_domains, fetched
     * 2026-10-18, without ".com", which [isAllowedHost] already covers). It is an
     * exact "accounts.google." + suffix match, never a pattern.
     */
    private val GOOGLE_COUNTRY_SUFFIXES: Set<String> = (
        "ad ae al am as at az ba be bf bg bi bj bs bt by ca cat cd cf cg ch " +
            "ci cl cm cn co.ao co.bw co.ck co.cr co.id co.il co.in co.jp co.ke " +
            "co.kr co.ls co.ma co.mz co.nz co.th co.tz co.ug co.uk co.uz co.ve " +
            "co.vi co.za co.zm co.zw com.af com.ag com.ar com.au com.bd com.bh " +
            "com.bn com.bo com.br com.bz com.co com.cu com.cy com.do com.ec " +
            "com.eg com.et com.fj com.gh com.gi com.gt com.hk com.jm com.kh " +
            "com.kw com.lb com.ly com.mm com.mt com.mx com.my com.na com.ng " +
            "com.ni com.np com.om com.pa com.pe com.pg com.ph com.pk com.pr " +
            "com.py com.qa com.sa com.sb com.sg com.sl com.sv com.tj com.tr " +
            "com.tw com.ua com.uy com.vc com.vn cv cz de dj dk dm dz ee es fi " +
            "fm fr ga ge gg gl gm gr gy hn hr ht hu ie im iq is it je jo kg ki " +
            "kz la li lk lt lu lv md me mg mk ml mn mu mv mw ne nl no nr nu pl " +
            "pn ps pt ro rs ru rw sc se sh si sk sm sn so sr st td tg tl tm tn " +
            "to tt vu ws"
        ).split(" ").toSet()

    private const val GOOGLE_ACCOUNTS_PREFIX = "accounts.google."

    /**
     * True for exactly the listed domain or any subdomain of it ("muse.ai",
     * "accounts.google.com"), never for look-alikes such as "evilmuse.ai".
     */
    fun isAllowedHost(host: String?): Boolean =
        host != null && SiteConfig.ALLOWED_HOSTS.any { hostIs(host, it) }

    /** True for the site's own hosts only (not the sign-in hosts of [SiteConfig.ALLOWED_HOSTS]). */
    fun isSiteHost(host: String?): Boolean =
        host != null && SiteConfig.SITE_HOSTS.any { hostIs(host, it) }

    /**
     * True when a popup page has landed back on the site after signing in: the
     * site's own host (or a subdomain) and not one of its /auth/ pages.
     */
    fun isLoginFinishedUrl(url: String): Boolean {
        val uri = parse(url) ?: return false
        val host = uri.safeHost() ?: return false
        if (!uri.isHttps() || !hostIs(host, SiteConfig.HOME_HOST)) return false
        // Only the path says whether this is still a sign-in page. The old
        // whole-URL "/auth/" search also matched a query or fragment that
        // merely mentioned it (a finished login then never closed its
        // popup), and missed a bare "/auth" with no trailing slash (the
        // popup closed mid-sign-in).
        val path = try {
            uri.path
        } catch (t: Throwable) {
            null
        } ?: return true
        return path != "/auth" && !path.startsWith("/auth/")
    }

    private fun hostIs(host: String, domain: String): Boolean {
        // A trailing dot is the same host ("muse.ai." resolves exactly
        // like "muse.ai"), so a sign-in hop spelled that way must not
        // bounce to the browser or lose the camera/mic grant. Empty labels
        // ("..muse.ai", ".muse.ai") are not real hosts and never match.
        val h = host.lowercase(Locale.ROOT).removeSuffix(".")
        if (h.isEmpty() || h.startsWith(".") || h.contains("..")) return false
        return h == domain || h.endsWith(".$domain")
    }

    private fun parse(url: String?): Uri? {
        if (url == null) return null
        return try {
            Uri.parse(url)
        } catch (t: Throwable) {
            null
        }
    }

    // Uri getters re-parse lazily and can throw on a malformed authority;
    // a navigation decision must answer, never crash the page load.
    private fun Uri.safeHost(): String? = try {
        host
    } catch (t: Throwable) {
        null
    }

    private fun Uri.safeScheme(): String? = try {
        scheme
    } catch (t: Throwable) {
        null
    }

    private fun Uri.isHttps(): Boolean = "https".equals(safeScheme(), ignoreCase = true)

    /** True for the pages that mark a popup as a sign-in popup. */
    fun isLoginChainUrl(url: String?): Boolean {
        val uri = parse(url) ?: return false
        val host = uri.safeHost() ?: return false
        return uri.isHttps() && SiteConfig.SIGN_IN_CHAIN_HOSTS.any { hostIs(host, it) }
    }

    /** True for an https URL on a [SiteConfig.LOGIN_HOP_HOSTS] host or on accounts.google.<country>. */
    private fun isLoginHopUrl(uri: Uri): Boolean {
        val host = uri.safeHost() ?: return false
        if (!uri.isHttps()) return false
        if (SiteConfig.LOGIN_HOP_HOSTS.any { hostIs(host, it) }) return true
        val h = host.lowercase(Locale.ROOT).removeSuffix(".")
        return h.startsWith(GOOGLE_ACCOUNTS_PREFIX) &&
            h.removePrefix(GOOGLE_ACCOUNTS_PREFIX) in GOOGLE_COUNTRY_SUFFIXES
    }

    /**
     * True if the page a WebView is on right now belongs to the sign-in chain
     * (accounts.google.com, meta.com, facebook.com or a login hop host). A navigation
     * started from such a page is part of the login. One started from a chat page
     * is a link the user tapped.
     */
    fun isSignInContextUrl(url: String?): Boolean {
        val uri = parse(url) ?: return false
        return isLoginChainUrl(url) || isLoginHopUrl(uri)
    }

    /**
     * Main-frame host policy. Only Muse, Meta/Facebook and Google's sign-in entry
     * point load from anywhere. The rest of the allowlist (google.com, gemini,
     * googleusercontent.com, gstatic.com) loads in the app only while a sign-in
     * is in progress: the login chain hops through those hosts, but a link the
     * user taps in a chat goes to the browser. Iframes keep the full allowlist
     * (see [decideFrame]) so embedded Google widgets work.
     */
    private fun isMainFrameHostAllowed(uri: Uri, signInContext: Boolean): Boolean {
        val host = uri.safeHost() ?: return false
        if (SiteConfig.MAIN_FRAME_HOSTS.any { hostIs(host, it) } || isLoginHopUrl(uri)) return true
        return signInContext && isAllowedHost(host)
    }

    /**
     * Policy for the main frame and for popups.
     *
     * blob:, data:, about: and javascript: load in place, as in the original
     * release. Blocking them would break any site feature that navigates to
     * generated content. Only file: and content: are blocked, which keeps local
     * files out of reach of the page.
     */
    fun decideMainFrame(url: String?, signInContext: Boolean): Decision {
        val uri = parse(url) ?: return Decision.LOAD
        return when (uri.safeScheme()?.lowercase(Locale.ROOT)) {
            "http", "https" ->
                if (uri.safeHost() != null && !isMainFrameHostAllowed(uri, signInContext)) {
                    Decision.OPEN_EXTERNALLY
                } else {
                    Decision.LOAD
                }
            "mailto", "tel", "sms", "geo", "intent", "market" -> Decision.OPEN_EXTERNALLY
            "file", "content" -> Decision.BLOCK
            else -> Decision.LOAD
        }
    }

    /**
     * Policy for iframes: the full allowlist plus the login hops. URLs without a
     * host (blob:, data:) must load. Blocking them broke embedded iframe
     * panels upstream (the panel app's URL has no host), and Muse may
     * embed the same way.
     *
     * A non-allowlisted iframe navigation is BLOCKed silently, never handed
     * to the system browser: an embedded frame (tracker, widget, captcha)
     * must not hijack the phone's browser — or, on a phone with no
     * browser, spam "no browser available" toasts and strand the user
     * (Joe, Dec 24, 2026). Only a main-frame navigation the user can see
     * may open externally.
     */
    fun decideFrame(url: String?): Decision {
        val uri = parse(url) ?: return Decision.LOAD
        // Scheme first: the host check below waves through every hostless
        // URL, which used to include file:/content: (local files the main
        // frame already blocks) and intent:/market:/mailto: and friends
        // (an embedded frame launching another app). Only the generated-
        // content schemes a frame legitimately navigates to — blob:,
        // data:, about:, javascript: — keep the hostless pass.
        when (uri.safeScheme()?.lowercase(Locale.ROOT)) {
            "file", "content", "intent", "market", "mailto", "tel", "sms", "geo" ->
                return Decision.BLOCK
        }
        val host = uri.safeHost() ?: return Decision.LOAD
        return if (!isAllowedHost(host) && !isLoginHopUrl(uri)) Decision.BLOCK else Decision.LOAD
    }
}

/**
 * Carries out [this] decision for [url].
 *
 * @return the value for shouldOverrideUrlLoading: true if the WebView must not load the URL.
 */
internal fun NavigationPolicy.Decision.apply(context: Context, url: String): Boolean = when (this) {
    NavigationPolicy.Decision.LOAD -> false
    NavigationPolicy.Decision.OPEN_EXTERNALLY -> {
        if (context.openInBrowser(url, showToastIfMissing = false)) {
            true
        } else {
            // No browser/handler on this phone (Joe, Dec 24, 2026): never
            // strand the user on a dead page or crash. An http/https link
            // — including a sign-in hop to a host not yet allowlisted —
            // loads here in the WebView instead, where the D-pad layer
            // still drives it; other schemes have nowhere safe to go.
            val scheme = try {
                Uri.parse(url).scheme?.lowercase(Locale.ROOT)
            } catch (t: Throwable) {
                null
            }
            if (scheme == "http" || scheme == "https") {
                toast(context, R.string.no_browser_opening_here)
                false
            } else {
                toast(context, R.string.no_browser_available)
                true
            }
        }
    }
    NavigationPolicy.Decision.BLOCK -> true
}

private fun toast(context: Context, messageRes: Int) {
    try {
        Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
    } catch (t: Throwable) {
        // A failed toast must not crash navigation handling.
    }
}
