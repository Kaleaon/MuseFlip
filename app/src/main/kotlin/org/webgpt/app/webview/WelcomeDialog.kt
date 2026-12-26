package org.webgpt.app.webview

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.util.Log
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.webgpt.app.R
import org.webgpt.app.SiteConfig
import org.webgpt.app.appPrefs
import org.webgpt.app.prefBoolean
import org.webgpt.app.prefPutBoolean
import org.webgpt.app.buttonsByNumber
import org.webgpt.app.scrollableDialogMessage

/**
 * First-launch welcome dialog.
 *
 * Teaches the keypad controls (softkeys, D-pad, Call key, image actions)
 * and that Settings lives in the menu. Shown once: after the user presses
 * Center on "Understood" the preference
 * `welcome_shown` is set and the dialog never appears again.
 *
 * Call [showIfNeeded] from MainActivity.onCreate() after the WebView switcher
 * pre-launch checks pass.
 */
object WelcomeDialog {

    private const val PREF_KEY = "welcome_shown"

    /** True if the welcome dialog has never been shown to this user. */
    @JvmStatic
    fun needsToShow(context: Context): Boolean = !context.appPrefs.prefBoolean(PREF_KEY, false)

    /**
     * Shows the dialog if it has not been shown yet. It is non-cancelable: the
     * user must press Center on "Understood", which marks it as shown.
     */
    @JvmStatic
    fun showIfNeeded(activity: Activity) {
        if (!needsToShow(activity)) return
        // A finishing/destroyed activity has no window to attach to:
        // showing would throw BadTokenException out of onCreate and
        // close the app on its first launch. Leave the preference
        // unset so the welcome is tried again next launch instead.
        if (activity.isFinishing || activity.isDestroyed) return
        // Taller than a 480x800 screen: D-pad-scrollable body, focus on
        // the text so Up/Down reads it; Down past the last line lands
        // on Understood, Center dismisses.
        try {
            val body = scrollableDialogMessage(
                activity,
                activity.getString(R.string.welcome_body),
            )
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.welcome_title)
                .setView(body)
                .setCancelable(false)
                .setPositiveButton(R.string.understood) { dialog, _ ->
                    // Marking it shown must not trap the user in a
                    // non-cancelable dialog: prefPutBoolean keeps
                    // the mark for this session when the save
                    // fails, so the welcome does not reappear until
                    // a later launch retries it.
                    activity.appPrefs.prefPutBoolean(PREF_KEY, true)
                    try {
                        dialog.dismiss()
                    } catch (t: Throwable) {
                        Log.w(SiteConfig.LOG_TAG, "welcome dialog could not dismiss", t)
                    }
                }
                .show()
                // 1 is Understood, matching its label, so finishing
                // the welcome does not mean scrolling to the end
                // first. Right softkey must NOT cancel here (see
                // buttonsByNumber): this dialog is non-cancelable on
                // purpose, and cancel would skip marking it shown.
                .buttonsByNumber(
                    DialogInterface.BUTTON_POSITIVE,
                    rightSoftkeyCancels = false,
                )
            body.post { body.requestFocus() }
        } catch (t: Throwable) {
            // The window went away between the check above and show(),
            // or the dialog could not be built at all. The chat behind
            // it is the point of the app; carry on to it and retry the
            // welcome next launch (the preference is still unset).
            Log.w(SiteConfig.LOG_TAG, "welcome dialog could not show", t)
        }
    }
}
