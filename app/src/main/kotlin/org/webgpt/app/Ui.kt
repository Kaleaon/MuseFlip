package org.webgpt.app

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.res.Configuration
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** True while the system is in night mode. */
internal val Context.isDarkMode: Boolean
    get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

internal fun Context.longToast(message: CharSequence) {
    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}

/**
 * Keypad phones have no touch to fall back on: every native dialog must land
 * D-pad focus somewhere deterministic instead of hoping the framework picks a
 * button. Posted, because the dialog window attaches after show() returns.
 */
internal fun AlertDialog.focusPositiveButton() {
    getButton(DialogInterface.BUTTON_POSITIVE)?.let { button ->
        button.post { button.requestFocus() }
    }
}

/** Same, for setItems dialogs: focus the list with the first row selected. */
internal fun AlertDialog.focusFirstListItem() {
    val list = listView ?: return
    list.post {
        list.requestFocus()
        list.setSelection(0)
    }
}

/**
 * Page JS dialogs (alert/confirm/prompt). Without these overrides the page's
 * call simply never answers, which reads as a hang on a keypad phone. Each
 * dialog lands focus on its primary control; Back cancels the JS call.
 */
internal fun showJsAlert(activity: Activity, message: String?, result: JsResult): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancel()
        return true
    }
    MaterialAlertDialogBuilder(activity)
        .setMessage(message ?: "")
        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
        .setOnCancelListener { result.cancel() }
        .show()
        .focusPositiveButton()
    return true
}

internal fun showJsConfirm(activity: Activity, message: String?, result: JsResult): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancel()
        return true
    }
    MaterialAlertDialogBuilder(activity)
        .setMessage(message ?: "")
        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
        .setOnCancelListener { result.cancel() }
        .show()
        .focusPositiveButton()
    return true
}

internal fun showJsPrompt(
    activity: Activity,
    message: String?,
    defaultValue: String?,
    result: JsPromptResult,
): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancel()
        return true
    }
    val input = EditText(activity).apply {
        setText(defaultValue ?: "")
        setSelection(text.length)
        setSingleLine(true)
    }
    MaterialAlertDialogBuilder(activity)
        .setMessage(message ?: "")
        .setView(input)
        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
        .setOnCancelListener { result.cancel() }
        .show()
    // Typing is the point of a prompt: focus the field, not the button.
    input.post { input.requestFocus() }
    return true
}
