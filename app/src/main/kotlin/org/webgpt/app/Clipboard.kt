package org.webgpt.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import android.widget.Toast

private const val TAG = SiteConfig.LOG_TAG

/**
 * Puts [text] on the clipboard without any feedback of its own.
 *
 * @return true if the clipboard accepted it.
 */
internal fun Context.copyText(text: String): Boolean = try {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (clipboard == null) {
        false
    } else {
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        true
    }
} catch (t: Throwable) {
    Log.e(TAG, "copyText failed", t)
    false
}

/**
 * Plain text currently on the clipboard, or null when it is empty or holds
 * nothing with text in it. The keypad menu's Paste row reads through
 * here: a keypad phone has no long-press paste to fall back on.
 *
 * Every item is looked at, not just the first: another app can put several
 * pieces on the clipboard at once (a picture or a link first, the words
 * after it), and reading only item zero reported that clipboard as empty.
 * One unreadable item — a link whose provider has gone away, say — must
 * not lose the readable ones behind it either, so each item fails alone.
 */
internal fun Context.clipboardText(): String? = try {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip
    if (clip == null) {
        null
    } else {
        var found: String? = null
        for (index in 0 until clip.itemCount) {
            val text = try {
                clip.getItemAt(index).coerceToText(this)?.toString()
            } catch (t: Throwable) {
                Log.e(TAG, "clipboard item $index unreadable", t)
                null
            }
            if (!text.isNullOrEmpty()) {
                found = text
                break
            }
        }
        found
    }
} catch (t: Throwable) {
    Log.e(TAG, "clipboardText failed", t)
    null
}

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
    Log.i(TAG, "Text copied to clipboard")
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(this, getString(R.string.clipboard_copied, getString(R.string.app_name)), Toast.LENGTH_LONG).show()
    }
}
