package org.webgpt.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject

/**
 * The app's single SharedPreferences file.
 *
 * Opening that file sits outside the fail-soft reads below, and it is
 * asked for on paths that must not die: Application.onCreate, the
 * package-manager proxy inside Chromium's calls, the welcome check,
 * Settings, the provider picker (which opens it in its adapter's
 * constructor) and every keypad-menu toggle. If the store cannot be
 * opened at all, this hands back a session-only in-memory stand-in
 * instead of throwing into whichever of those asked first: every
 * choice reads as its default (so the WebView optimize flags stay
 * off), choices made during the session still work and agree with
 * each other, and only remembering them across restarts is lost.
 * Once the stand-in is in use it stays for the life of the process,
 * so a store that flickers open and shut cannot split the session's
 * choices between two places.
 */
internal val Context.appPrefs: SharedPreferences
    get() {
        if (MemoryPrefs.engaged) return MemoryPrefs
        return try {
            getSharedPreferences(App.PREFS_NAME, Context.MODE_PRIVATE)
        } catch (t: Throwable) {
            Log.e(SiteConfig.LOG_TAG, "Preferences cannot be opened; using session-only choices", t)
            MemoryPrefs.engaged = true
            MemoryPrefs
        }
    }

/**
 * Session-only [SharedPreferences] stand-in for when the real store
 * cannot be opened. Same contract the callers rely on: a value stored
 * under the wrong type throws [ClassCastException] on read (the
 * fail-soft reads below turn that into the default), putting null
 * removes the key, and listeners hear about committed changes.
 * Nothing here reaches disk, by design.
 */
private object MemoryPrefs : SharedPreferences {

    @Volatile
    var engaged: Boolean = false

    private val values = HashMap<String, Any>()
    private val listeners =
        mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    @Synchronized
    override fun getAll(): Map<String, *> = HashMap(values)

    @Synchronized
    override fun getString(key: String, defValue: String?): String? {
        val stored = values[key] ?: return defValue
        return stored as? String ?: throw wrongType(key, stored, "String")
    }

    @Synchronized
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? {
        val stored = values[key] ?: return defValues
        val set = stored as? Set<*> ?: throw wrongType(key, stored, "Set")
        return set.filterIsInstance<String>().toHashSet()
    }

    @Synchronized
    override fun getInt(key: String, defValue: Int): Int {
        val stored = values[key] ?: return defValue
        return stored as? Int ?: throw wrongType(key, stored, "Int")
    }

    @Synchronized
    override fun getLong(key: String, defValue: Long): Long {
        val stored = values[key] ?: return defValue
        return stored as? Long ?: throw wrongType(key, stored, "Long")
    }

    @Synchronized
    override fun getFloat(key: String, defValue: Float): Float {
        val stored = values[key] ?: return defValue
        return stored as? Float ?: throw wrongType(key, stored, "Float")
    }

    @Synchronized
    override fun getBoolean(key: String, defValue: Boolean): Boolean {
        val stored = values[key] ?: return defValue
        return stored as? Boolean ?: throw wrongType(key, stored, "Boolean")
    }

    @Synchronized
    override fun contains(key: String): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = MemoryEditor()

    @Synchronized
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners.add(listener)
    }

    @Synchronized
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners.remove(listener)
    }

    private fun wrongType(key: String, stored: Any, wanted: String): ClassCastException =
        ClassCastException("$key holds ${stored.javaClass.name}, not $wanted")

    /** Applies [changes] (null value removes) and tells listeners. */
    private fun applyChanges(clearFirst: Boolean, changes: Map<String, Any?>) {
        val changedKeys: List<String?>
        val toNotify: List<SharedPreferences.OnSharedPreferenceChangeListener>
        synchronized(this) {
            changedKeys = buildList {
                if (clearFirst && values.isNotEmpty()) {
                    addAll(values.keys)
                    values.clear()
                }
                for ((key, value) in changes) {
                    if (value == null) {
                        if (values.remove(key) != null) add(key)
                    } else if (values.put(key, value) != value) {
                        add(key)
                    }
                }
            }
            toNotify = listeners.toList()
        }
        // Outside the lock: a listener that reads prefs back must not
        // deadlock against the write that woke it.
        for (listener in toNotify) {
            for (key in changedKeys) {
                try {
                    listener.onSharedPreferenceChanged(this, key)
                } catch (t: Throwable) {
                    // One listener's failure must not break the write.
                }
            }
        }
    }

    private class MemoryEditor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private var clearFirst = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { changes[key] = value }

        override fun putStringSet(
            key: String,
            values: Set<String>?,
        ): SharedPreferences.Editor =
            apply { changes[key] = values?.let { HashSet(it) } }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor =
            apply { changes[key] = value }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor =
            apply { changes[key] = value }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor =
            apply { changes[key] = value }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
            apply { changes[key] = value }

        override fun remove(key: String): SharedPreferences.Editor =
            apply { changes[key] = null }

        override fun clear(): SharedPreferences.Editor =
            apply { clearFirst = true }

        override fun commit(): Boolean {
            applyChanges(clearFirst, changes)
            return true
        }

        override fun apply() {
            applyChanges(clearFirst, changes)
        }
    }
}

/**
 * Preference reads that fall back to the default when the stored value
 * cannot be read. SharedPreferences getters throw ClassCastException
 * when the stored value has the wrong type, and the read itself can
 * fail on a damaged or half-migrated prefs file; these keys are read
 * on paths that must not die over one bad value: Application.onCreate
 * (the WebView optimize switch), the package-manager proxy, the
 * WebView provider pick, Settings, the welcome check and every
 * keypad-menu toggle. A bad prefs file should cost that one choice
 * its default, not the launch; picking the choice again writes the
 * right type over the bad value. Reads stay side-effect free, so
 * nothing here deletes or rewrites the stored value.
 */
internal fun SharedPreferences.prefBoolean(key: String, default: Boolean): Boolean {
    SessionOverrides.get(key)?.let { return it as? Boolean ?: default }
    return try { getBoolean(key, default) } catch (t: Throwable) { default }
}

internal fun SharedPreferences.prefInt(key: String, default: Int): Int {
    SessionOverrides.get(key)?.let { return it as? Int ?: default }
    return try { getInt(key, default) } catch (t: Throwable) { default }
}

internal fun SharedPreferences.prefString(key: String, default: String?): String? {
    SessionOverrides.get(key)?.let { return it as? String ?: default }
    return try { getString(key, default) } catch (t: Throwable) { default }
}

/**
 * Choices whose save failed, kept for this session only.
 *
 * The reads above fail soft, but the writes behind them did not: a
 * store that throws on edit/put/apply (a dying prefs service, a
 * half-migrated file) would close the app on the very menu pick or
 * Settings switch meant to change that choice. Worse, catching the
 * throw alone would leave the session disagreeing with itself: the
 * pick is applied at once (text size, desktop form, images,
 * screen-on), yet the next read would hand back the old value, so
 * the menu row would flip back and the next toggle would undo
 * nothing. So a failed save is remembered here and the fail-soft
 * reads answer with it until the process ends; a later save that
 * lands clears it. Only remembering across restarts is lost, and
 * picking the choice again retries the save. Keys are the app's
 * single prefs file's keys, so no file qualifier is needed.
 */
private object SessionOverrides {
    private val values = HashMap<String, Any>()

    @Synchronized
    fun get(key: String): Any? = values[key]

    @Synchronized
    fun put(key: String, value: Any) {
        values[key] = value
    }

    @Synchronized
    fun clear(key: String) {
        values.remove(key)
    }
}

/**
 * Saves one choice without throwing. Returns true when the store
 * took it; on failure the choice is kept for this session (see
 * [SessionOverrides]) and false says it may not survive a restart.
 * Callers still apply the pick at once either way.
 */
internal fun SharedPreferences.prefPutBoolean(key: String, value: Boolean): Boolean =
    prefPut(key, value) { edit().putBoolean(key, value).apply() }

internal fun SharedPreferences.prefPutInt(key: String, value: Int): Boolean =
    prefPut(key, value) { edit().putInt(key, value).apply() }

internal fun SharedPreferences.prefPutString(key: String, value: String): Boolean =
    prefPut(key, value) { edit().putString(key, value).apply() }

private fun SharedPreferences.prefPut(key: String, value: Any, write: () -> Unit): Boolean {
    return try {
        write()
        SessionOverrides.clear(key)
        true
    } catch (t: Throwable) {
        Log.e(SiteConfig.LOG_TAG, "Preference $key could not be saved; keeping it for this session", t)
        SessionOverrides.put(key, value)
        false
    }
}

/**
 * Persisted page text size (WebSettings.textZoom percent), stepped from
 * the keypad menu. Page zoom scales the whole layout and pushes lines
 * off a 480-wide screen; text zoom reflows the words instead, which is
 * what reading a long chat on the Schok actually wants. The choice is
 * remembered across restarts and applied to the main page and every
 * popup (sign-in pages included), so it never resets mid-sign-in.
 */
internal object TextSize {
    private const val PREF_KEY = "keypad_text_zoom_percent"
    const val DEFAULT = 100

    /** Offered sizes, smallest to largest; 100 is the page's own size. */
    val STEPS = listOf(70, 85, 100, 115, 130, 150, 175, 200)

    /** The saved size, snapped to the nearest offered step. */
    fun current(context: Context): Int {
        val saved = context.appPrefs.prefInt(PREF_KEY, DEFAULT)
        return STEPS.minByOrNull { kotlin.math.abs(it - saved) } ?: DEFAULT
    }

    /**
     * Steps one size up ([larger]) or down and saves it.
     * @return the new percent, or null when already at that end.
     */
    fun step(context: Context, larger: Boolean): Int? {
        val index = STEPS.indexOf(current(context))
        val next = if (larger) index + 1 else index - 1
        if (next !in STEPS.indices) return null
        val percent = STEPS[next]
        context.appPrefs.prefPutInt(PREF_KEY, percent)
        return percent
    }

    /** Back to the page's own size in one press, however far it was stepped. */
    fun reset(context: Context): Int {
        context.appPrefs.prefPutInt(PREF_KEY, DEFAULT)
        return DEFAULT
    }
}

/**
 * Persisted Desktop site choice from the keypad menu. Off (the mobile
 * user agent) is the default and what sign-in was built around; on asks
 * sites for their desktop layout, the escape hatch when a mobile page
 * hides a control or a sign-in hop misbehaves. Remembered across
 * restarts so a page that only works as desktop keeps working, and read
 * back by the main WebView and every popup so the whole sign-in chain
 * presents one consistent browser.
 */
internal object SiteMode {
    private const val PREF_KEY = "keypad_desktop_site"

    fun isDesktop(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, false)

    /** The user agent the saved choice asks for. */
    fun userAgent(context: Context): String =
        if (isDesktop(context)) SiteConfig.DESKTOP_USER_AGENT
        else SiteConfig.USER_AGENT

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val desktop = !isDesktop(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, desktop)
        return desktop
    }
}

/**
 * Persisted page-images choice from the keypad menu. On is the default;
 * off stops the WebView fetching page images, which saves data and load
 * time on a slow connection and keeps long chats to their words. It is
 * remembered across restarts and read back by the main WebView and every
 * popup. Turning it back on loads the images the page deferred, with no
 * reload, so a draft or a half-finished sign-in is never thrown away;
 * turning it off leaves images already on screen until the next page.
 * Sign-in checks sometimes need an image, so the menu toast says to turn
 * images back on if one will not show.
 */
internal object PageImages {
    private const val PREF_KEY = "keypad_page_images"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }
}

/**
 * Persisted dark-pages choice from the keypad menu. Off is the
 * default, so pages keep the colours they chose; on asks the
 * WebView to darken page colours itself (force dark), for reading
 * a bright page at night on a phone whose own dark mode the page
 * may not follow. Remembered across restarts and applied to the
 * main page and every popup. Not every WebView provider can do
 * it: applyTo says whether this one can, so the menu can say so
 * instead of flipping a choice that changes nothing.
 */
internal object DarkPages {
    private const val PREF_KEY = "keypad_dark_pages"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, false)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Whether this phone's WebView provider can darken pages. */
    fun isSupported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)
    } catch (t: Throwable) {
        false
    }

    /**
     * Applies the saved choice to one view's settings.
     * @return false when the provider cannot darken pages, so
     * nothing was changed.
     */
    fun applyTo(context: Context, settings: WebSettings): Boolean {
        if (!isSupported()) return false
        return try {
            WebSettingsCompat.setForceDark(
                settings,
                if (isEnabled(context)) {
                    WebSettingsCompat.FORCE_DARK_ON
                } else {
                    WebSettingsCompat.FORCE_DARK_OFF
                },
            )
            true
        } catch (t: Throwable) {
            Log.e(SiteConfig.LOG_TAG, "Dark pages could not be applied", t)
            false
        }
    }
}

/**
 * Persisted fit-page-to-width choice from the keypad menu. On is
 * the default and what MuseFlip has always done: the wide viewport
 * plus overview mode scale a page to the small screen whole, so
 * nothing hides off the side. Off is the escape hatch for a page
 * that shrinks to unreadable under that scaling: it lays out at
 * the screen's own width instead, which can mean sideways room to
 * cover, so the menu toast says how to switch back. Remembered
 * across restarts and applied to the main page and every popup;
 * a page already loaded keeps the layout it loaded with until it
 * reloads or the next page opens, so toggling never throws away
 * a draft or a half-finished sign-in.
 */
internal object FitWidth {
    private const val PREF_KEY = "keypad_fit_width"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Applies the saved choice to one view's settings. */
    fun applyTo(context: Context, settings: WebSettings) {
        val enabled = isEnabled(context)
        settings.useWideViewPort = enabled
        settings.loadWithOverviewMode = enabled
    }
}

/**
 * Persisted autoplay-media choice from the keypad menu. On is
 * the default and what MuseFlip has always done: sound and video
 * may start by themselves, so a voice reply needs no touch
 * gesture this phone cannot make. Off asks the WebView to wait
 * for a press before media plays, for a quiet room or a metered
 * connection. Remembered across restarts and applied to the main
 * page and every popup; media already playing keeps playing
 * until it is paused, so toggling never cuts a reply off
 * mid-sentence.
 */
internal object AutoplayMedia {
    private const val PREF_KEY = "keypad_autoplay_media"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Applies the saved choice to one view's settings. */
    fun applyTo(context: Context, settings: WebSettings) {
        settings.mediaPlaybackRequiresUserGesture = !isEnabled(context)
    }
}

/**
 * Persisted pop-up-windows choice from the keypad menu. On is
 * the default and what MuseFlip has always done: a page may
 * open a window by itself, which sign-in and share flows rely
 * on when the window follows a wait rather than a press. Off
 * asks the WebView to let a page open a window only off a
 * press, for a page that keeps throwing windows up unasked.
 * Remembered across restarts and applied to the main page and
 * every popup; a window already open stays open until it is
 * closed, so toggling never drops a half-finished sign-in.
 */
internal object PopupWindows {
    private const val PREF_KEY = "keypad_popup_windows"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Applies the saved choice to one view's settings. */
    fun applyTo(context: Context, settings: WebSettings) {
        settings.javaScriptCanOpenWindowsAutomatically =
            isEnabled(context)
    }
}

/**
 * Persisted scroll-bars choice from the keypad menu. On is
 * the default and what MuseFlip has always done: the bar at
 * the edge of the page shows how far through a long reply
 * the reader is. Off hides that bar so the page gets the
 * full width of this small screen instead; Reading position
 * in the menu still says how far through the page the
 * reader is, so hiding the bar loses no information, only
 * the constant reminder. Remembered across restarts and
 * applied to the main page and every popup; it takes hold
 * at once with no reload, so toggling never throws away a
 * draft or a half-finished sign-in.
 */
internal object ScrollBars {
    private const val PREF_KEY = "keypad_scroll_bars"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Applies the saved choice to one view itself. */
    fun applyTo(context: Context, view: WebView) {
        val enabled = isEnabled(context)
        view.isVerticalScrollBarEnabled = enabled
        view.isHorizontalScrollBarEnabled = enabled
    }
}

/**
 * Persisted edge-glow choice from the keypad menu. On is the
 * default and what MuseFlip has always done: pushing past the
 * top or bottom of a page lights the edge, so the reader knows
 * the page ended rather than the keypress going missing. Off
 * stills that glow for a reader who finds it a distraction on
 * a small screen; the page itself stops at the same place
 * either way. Remembered across restarts and applied to the
 * main page and every popup; it takes hold at once with no
 * reload, so toggling never throws away a draft or a
 * half-finished sign-in.
 */
internal object EdgeGlow {
    private const val PREF_KEY = "keypad_edge_glow"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, true)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }

    /** Applies the saved choice to one view itself. */
    fun applyTo(context: Context, view: WebView) {
        view.overScrollMode = if (isEnabled(context)) {
            View.OVER_SCROLL_ALWAYS
        } else {
            View.OVER_SCROLL_NEVER
        }
    }
}

/**
 * Persisted keep-screen-on choice from the keypad menu. Off is the
 * default, so the phone's own screen timeout rules; on holds the
 * window awake (FLAG_KEEP_SCREEN_ON, no permission needed) while
 * MuseFlip is on screen, for reading a long reply or waiting on
 * voice without the display sleeping mid-thought on a phone with no
 * touch to wake it with a tap. Remembered across restarts, and only
 * ever applies to this app's window — leaving MuseFlip lets the
 * screen sleep as usual, so it cannot drain the battery in a pocket
 * beyond the app being left open in front.
 */
internal object KeepScreenOn {
    private const val PREF_KEY = "keypad_keep_screen_on"

    fun isEnabled(context: Context): Boolean =
        context.appPrefs.prefBoolean(PREF_KEY, false)

    /** Flips and saves the choice; returns the new state. */
    fun toggle(context: Context): Boolean {
        val enabled = !isEnabled(context)
        context.appPrefs.prefPutBoolean(PREF_KEY, enabled)
        return enabled
    }
}

/**
 * Pages the user saved from the keypad menu (bookmarks), newest first.
 * Finding a chat again means walking the site's own list with the D-pad,
 * which is slow on a keypad phone; a saved page is one menu row and one
 * Center press. Stored as a JSON array in the app prefs; a corrupt or
 * hand-edited value reads as empty instead of crashing the menu.
 */
internal object SavedPages {
    private const val PREF_KEY = "keypad_saved_pages"
    private const val MAX_PAGES = 50

    data class Page(val title: String, val url: String)

    fun list(context: Context): List<Page> {
        val raw = context.appPrefs.prefString(PREF_KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val url = item.optString("url").trim()
                if (url.isEmpty()) null
                else Page(item.optString("title").trim(), url)
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun contains(context: Context, url: String): Boolean =
        list(context).any { it.url == url }

    /** Saves [page] at the front; re-saving a page refreshes its title. */
    fun add(context: Context, page: Page) {
        val pages = listOf(page) + list(context).filter { it.url != page.url }
        store(context, pages.take(MAX_PAGES))
    }

    /** @return false when no saved page had that address any more. */
    fun remove(context: Context, url: String): Boolean {
        val pages = list(context)
        if (pages.none { it.url == url }) return false
        store(context, pages.filter { it.url != url })
        return true
    }

    /**
     * Renames the saved page at [url] in place, keeping its spot in the
     * list (unlike re-saving, which moves it to the front). An empty
     * title is allowed: the list then shows the address instead.
     * @return false when no saved page had that address any more.
     */
    fun rename(context: Context, url: String, title: String): Boolean {
        val pages = list(context)
        if (pages.none { it.url == url }) return false
        store(
            context,
            pages.map { if (it.url == url) it.copy(title = title) else it },
        )
        return true
    }

    private fun store(context: Context, pages: List<Page>) {
        // Building the JSON is part of the save: if it cannot be
        // built, the list on disk stays as it was instead of the
        // menu pick that saved/renamed/removed a page closing the
        // app. A store write that throws keeps the new list for
        // this session via prefPutString, so Saved pages still
        // agrees with the pick until MuseFlip closes.
        val raw = try {
            val array = JSONArray()
            pages.forEach { page ->
                array.put(JSONObject().put("title", page.title).put("url", page.url))
            }
            array.toString()
        } catch (t: Throwable) {
            Log.e(SiteConfig.LOG_TAG, "Saved pages could not be written", t)
            return
        }
        context.appPrefs.prefPutString(PREF_KEY, raw)
    }
}
