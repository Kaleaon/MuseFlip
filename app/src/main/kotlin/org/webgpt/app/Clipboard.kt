package org.webgpt.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import android.widget.Toast

private const val TAG = SiteConfig.LOG_TAG

/**
 * The most text one copy or paste may carry. Far longer than any message
 * or reply, well under what the clipboard service itself can be handed in
 * one piece: past that, handing the text over can fail deep in the system
 * or leave the phone copying a sender-sized string around (into the page
 * as a quoted script literal, on Paste) for no message anyone will send.
 */
private const val MAX_CLIPBOARD_CHARS = 200_000

/** The most clipboard pieces one read looks through for words. */
private const val MAX_CLIPBOARD_ITEMS = 64

/**
 * Puts [text] on the clipboard without any feedback of its own.
 *
 * Text past [MAX_CLIPBOARD_CHARS] is refused whole, never cut down to fit:
 * Cut deletes the original only when this answers true, so a quietly
 * shortened copy would lose the rest of the draft for good. Refusing
 * leaves the clipboard — and the draft — exactly as they were, and the
 * caller's copy-failed message says so.
 *
 * @return true if the clipboard accepted it.
 */
internal fun Context.copyText(text: String): Boolean {
    if (text.length > MAX_CLIPBOARD_CHARS) {
        runCatching { Log.w(TAG, "copyText refused ${text.length} chars") }
        return false
    }
    return try {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            false
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
            true
        }
    } catch (t: Throwable) {
        runCatching { Log.e(TAG, "copyText failed", t) }
        false
    }
}

/** What one clipboard read found: usable [text], or only pieces too long. */
internal class ClipboardRead(val text: String?, val tooLong: Boolean)

/**
 * Plain text currently on the clipboard. The keypad menu's Paste row reads
 * through here: a keypad phone has no long-press paste to fall back on.
 *
 * Every item is looked at, not just the first: another app can put several
 * pieces on the clipboard at once (a picture or a link first, the words
 * after it), and reading only item zero reported that clipboard as empty.
 * One unreadable item — a link whose provider has gone away, say — must
 * not lose the readable ones behind it either, so each item fails alone.
 *
 * A piece past [MAX_CLIPBOARD_CHARS] is passed over the same way, without
 * copying it first, and remembered: when nothing usable turns up, Paste
 * can say the clipboard holds something too long instead of calling it
 * empty. The scan itself stops after [MAX_CLIPBOARD_ITEMS] pieces, so a
 * clipboard stuffed with pieces cannot keep the menu row busy.
 */
internal fun Context.readClipboard(): ClipboardRead = try {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip
    if (clip == null) {
        ClipboardRead(null, tooLong = false)
    } else {
        var found: String? = null
        var tooLong = false
        val items = clip.itemCount.coerceAtMost(MAX_CLIPBOARD_ITEMS)
        for (index in 0 until items) {
            val piece = try {
                val item = clip.getItemAt(index)
                // Plain words are read as they sit; only a link or other
                // piece with no words of its own is asked to become text.
                item.text ?: item.coerceToText(this)
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "clipboard item $index unreadable", t) }
                null
            }
            when {
                piece.isNullOrEmpty() -> Unit
                piece.length > MAX_CLIPBOARD_CHARS -> tooLong = true
                else -> {
                    found = piece.toString()
                    break
                }
            }
        }
        ClipboardRead(found, tooLong && found == null)
    }
} catch (t: Throwable) {
    runCatching { Log.e(TAG, "readClipboard failed", t) }
    ClipboardRead(null, tooLong = false)
}

/**
 * The clipboard's usable text, or null when it is empty, unreadable, or
 * holds only pieces too long to carry. Callers that must tell those apart
 * (Paste) read through [readClipboard] instead.
 */
internal fun Context.clipboardText(): String? = readClipboard().text

/**
 * Copies shared text so the user can paste it into the prompt box. Android 13+
 * shows its own "Copied" overlay, so the success toast is only needed below
 * that. Failure is always said out loud: the clipboard still holds whatever
 * was copied before, and staying silent would leave the user pasting that
 * stale text believing it is what they just shared.
 */
internal fun Context.copyShareToClipboard(text: String) {
    if (!copyText(text)) {
        try {
            Toast.makeText(this, R.string.clipboard_share_copy_failed, Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            // Even the toast must not crash the caller (dead window token etc.).
        }
        return
    }
    runCatching { Log.i(TAG, "Text copied to clipboard") }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        runCatching { longToast(R.string.clipboard_copied, getString(R.string.app_name)) }
    }
}
