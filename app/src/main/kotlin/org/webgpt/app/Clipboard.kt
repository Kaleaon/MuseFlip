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
    clipboard?.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text)) != null
} catch (e: Exception) {
    Log.e(TAG, "copyText failed", e)
    false
}

/**
 * Plain text currently on the clipboard, or null when it is empty or holds
 * something that is not text. The keypad menu's Paste row reads through
 * here: a keypad phone has no long-press paste to fall back on.
 */
internal fun Context.clipboardText(): String? = try {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip
    if (clip == null || clip.itemCount == 0) {
        null
    } else {
        clip.getItemAt(0).coerceToText(this)?.toString()?.takeIf { it.isNotEmpty() }
    }
} catch (e: Exception) {
    Log.e(TAG, "clipboardText failed", e)
    null
}

/**
 * Copies shared text so the user can paste it into the prompt box. Android 13+
 * shows its own "Copied" overlay, so the toast is only needed below that.
 */
internal fun Context.copyShareToClipboard(text: String) {
    if (!copyText(text)) return
    Log.i(TAG, "Text copied to clipboard")
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(this, getString(R.string.clipboard_copied, getString(R.string.app_name)), Toast.LENGTH_LONG).show()
    }
}
