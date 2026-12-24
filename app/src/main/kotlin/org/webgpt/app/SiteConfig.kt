package org.webgpt.app

import android.webkit.WebView

/**
 * Everything that ties the app to one website. Porting the app to another
 * site (WebMini, WebGLM, ...) starts here.
 */
object SiteConfig {

    /** The site's own host. Offline text, "sign-in finished" rule and the site host list build on it. */
    const val HOME_HOST = "muse.ai"

    const val HOME_URL = "https://$HOME_HOST/"

    /** Tag of every log line the app writes. */
    const val LOG_TAG = "MuseFlipApp"

    /** Name prefix of images saved into Download. */
    const val IMAGE_FILE_PREFIX = "muse_image_"

    /** GitHub repository whose releases the Settings update check reads. */
    const val RELEASES_REPO = "Kaleaon/MuseFlip"
    const val UPDATER_USER_AGENT = "MuseFlip-Android-Updater/1.0"

    /**
     * Desktop-class Chrome token on a Pixel 8. The default WebView user agent
     * contains "wv", which makes the site treat the app as an embedded browser.
     */
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * Desktop Chrome token for the menu's Desktop site toggle: some pages
     * (or a broken mobile layout / sign-in hop) only work, or only offer
     * a control, in their desktop form. No "Mobile" token, so sites serve
     * the desktop layout; zoom and Larger text make it readable at 480 wide.
     */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /**
     * Sent with every top-level load. An empty X-Requested-With stops the
     * WebView from announcing the app package, which makes Muse show its
     * "install the app" banner.
     */
    val EXTRA_HEADERS: Map<String, String> = mapOf("X-Requested-With" to "")

    /**
     * Domains that load inside the app (each one plus all of its subdomains).
     * Everything else opens in the system browser.
     *
     * Muse's exact sign-in chain is not yet verified on device: meta.com and
     * facebook.com cover Meta/Facebook sign-in hops, and the Google entries
     * cover a "Continue with Google" chain (accounts.google.com plus the
     * picker/consent hops through google.com/googleusercontent.com/gstatic.com).
     * If a hop still bounces to the external browser on the Schok, add that
     * exact host here from device evidence — do not widen to bare auth
     * providers (e.g. *.auth0.com hosts arbitrary third-party tenants).
     */
    val ALLOWED_HOSTS: List<String> = listOf(
        "muse.ai",
        "meta.com",
        "facebook.com",
        "accounts.google.com",
        "google.com",
        "googleusercontent.com",
        "gstatic.com",
    )

    /**
     * The site's own hosts (each with its subdomains). Only these may be granted
     * the camera and microphone: voice mode and photo capture run on them, and
     * Google's sign-in pages never ask.
     */
    val SITE_HOSTS: List<String> = listOf("muse.ai")

    /** Hosts that load in the app from anywhere in the main frame. */
    val MAIN_FRAME_HOSTS: List<String> = listOf("muse.ai", "meta.com", "facebook.com", "accounts.google.com")

    /** Pages that mark a popup, or a navigation context, as "signing in". */
    val SIGN_IN_CHAIN_HOSTS: List<String> = listOf("accounts.google.com", "meta.com", "facebook.com")

    /**
     * Extra https hosts that may load during sign-in although they are not in
     * [ALLOWED_HOSTS]. accounts.youtube.com is Google's session-sync hop. It was
     * confirmed on a device: it was the host sent to the browser right after 2-step
     * verification, which opened Google's consent page there (HTTP 400) and left the
     * popup stuck.
     *
     * Kept apart from [ALLOWED_HOSTS] on purpose: the bridge gate, the camera and
     * microphone origin check and popup trust revocation must still treat these
     * hosts as foreign.
     */
    val LOGIN_HOP_HOSTS: List<String> = listOf("accounts.youtube.com")

    /**
     * Where the prompt box can be, first match wins. Used by every script the app
     * builds in Kotlin. The injected page scripts keep their own, stricter copies
     * (see WEBSITE_SPECIFICS.md, "The page contract").
     */
    val COMPOSER_SELECTORS: List<String> = listOf(
        "div[contenteditable=\"true\"][role=\"textbox\"]",
        "[contenteditable=\"true\"][aria-label*=\"message\" i]",
        "[role=\"textbox\"][aria-label*=\"message\" i]",
        "div[contenteditable=\"true\"]",
        "textarea[placeholder]",
        "textarea",
    )

    /** A JavaScript expression that evaluates to the composer element, or null. */
    fun composerLookupJs(): String =
        COMPOSER_SELECTORS.joinToString(" || ", "(", ")") { "document.querySelector('$it')" }
}

/** Loads [url] with [SiteConfig.EXTRA_HEADERS]. */
internal fun WebView.loadSiteUrl(url: String) = loadUrl(url, SiteConfig.EXTRA_HEADERS)
