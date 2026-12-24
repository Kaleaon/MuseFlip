package org.webgpt.app

import android.content.Context
import android.content.SharedPreferences

/** The app's single SharedPreferences file. */
internal val Context.appPrefs: SharedPreferences
    get() = getSharedPreferences(App.PREFS_NAME, Context.MODE_PRIVATE)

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
        val saved = context.appPrefs.getInt(PREF_KEY, DEFAULT)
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
        context.appPrefs.edit().putInt(PREF_KEY, percent).apply()
        return percent
    }
}
