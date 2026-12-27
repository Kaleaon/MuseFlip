package org.webgpt.app

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.IdRes
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import org.webgpt.app.webview.UpdateChecker
import org.webgpt.app.webview.WebViewManagerDialog
import java.io.File

class SettingsActivity : Activity() {

    private lateinit var checkUpdateButton: Button
    private lateinit var updateStatus: TextView

    // Set while the user is off in Android's "install unknown apps" screen;
    // on return we re-ask about installing the already-verified download.
    private var pendingInstall: File? = null
    private var awaitingInstallPermission = false

    // True while an update check or download is running. The button
    // itself is never disabled to show it: a disabled button cannot
    // hold D-pad focus, so disabling the very control Center was just
    // pressed on dropped focus off the chain entirely, number 4 could
    // not land on it either, and re-enabling afterwards restored
    // nothing — the walk had to be found again from wherever focus
    // fell. Keeping it enabled and guarding re-entry here leaves the
    // five-control chain intact throughout; pressing it again while
    // busy explains instead of starting a second check/download.
    private var updateBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppTheme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val webViewManagerButton = findViewById<Button>(R.id.webview_manager_button)
        webViewManagerButton.setOnClickListener { showWebViewManager() }
        // Keypad-first (Schok, no touch): land D-pad focus on the first
        // control so Up/Down + Center work immediately. The root
        // ScrollView is focusable=false in activity_settings.xml, so
        // focus can never escape onto it (where arrows only scroll and
        // Center does nothing); the explicit nextFocusUp/Down chain
        // then walks manager -> switches -> update -> apply in visual
        // order, and stays put at either end.
        webViewManagerButton.post { webViewManagerButton.requestFocus() }

        // Persists immediately; takes effect after "Apply & restart".
        bindPrefSwitch(R.id.webview_optimize_switch, App.PREF_WEBVIEW_OPTIMIZE, "Optimize WebView")
        // Off by default. MainActivity re-reads it whenever the loading screen
        // appears, so it applies on the next page load without a restart.
        bindPrefSwitch(R.id.loading_progress_switch, App.PREF_LOADING_PROGRESS, "Loading progress bar")

        checkUpdateButton = findViewById(R.id.check_update_button)
        updateStatus = findViewById(R.id.update_status)
        checkUpdateButton.setText(R.string.check_for_updates)
        checkUpdateButton.setOnClickListener { checkForUpdates() }

        findViewById<TextView>(R.id.about_version).text = appVersion
        // Actual installed package, not a layout literal — stays truthful
        // if the applicationId ever changes (Joe decision still open).
        findViewById<TextView>(R.id.about_package).text = packageName

        // The toggles persist on their own. This button restarts the process so
        // changes that need a fresh start (the optimize hook) take effect.
        findViewById<Button>(R.id.apply_button).setOnClickListener { restartApp() }

        // A verified update downloaded earlier stays put until installed or
        // superseded — never silently deleted on opening Settings.
        if (UpdateChecker.pendingUpdateApk(this) != null) {
            updateStatus.setText(R.string.update_pending)
        }
    }

    override fun onResume() {
        super.onResume()
        val file = pendingInstall
        if (awaitingInstallPermission && file != null && canInstallPackages()) {
            awaitingInstallPermission = false
            askInstall(file)
        }
    }

    /**
     * RIGHT softkey is Back everywhere else in the app — the page, the
     * menu lists, and (via Ui.cancelOnRightSoftkey) the dialogs this
     * screen opens — but the Settings screen itself ignored it, so the
     * key the rest of the app teaches as Back did nothing here and only
     * the hardware Back key returned to the chat. Give it the same
     * exit: finish, exactly as Back does. Dialogs opened from here
     * still get the key first (their own window), so this only fires
     * on the bare Settings screen. The matching key-up is consumed too,
     * so no half press leaks to the chat underneath. Escape gets the
     * same exit, mirroring the right softkey as it does on the page
     * and in dialogs.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A modified Center, Enter or Space must not work the
        // focused control through the framework -- Apply and
        // restart included. Dialogs from here guard themselves.
        if (modifiedActivationKey(currentFocus, event.keyCode, event)) {
            return true
        }
        if ((event.keyCode == KeyEvent.KEYCODE_SOFT_RIGHT ||
                event.keyCode == KeyEvent.KEYCODE_ESCAPE) &&
            event.isPlainKey
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                finish()
            }
            return true
        }
        // The side volume keys walk these five controls like D-pad
        // Up/Down, repeats counting, the same habit they have on
        // the page, in lists and in dialog text — here they still
        // adjusted a volume nothing was using. While voice or
        // read-aloud sounds they stay volume keys (audioPlaying,
        // inside volumeFocusStep). Dialogs opened from here have
        // their own window and answer the keys there instead.
        if (volumeFocusStep(
                currentFocus,
                findViewById(R.id.webview_manager_button),
                event.keyCode, event,
            )
        ) {
            return true
        }
        // The menu lists taught number keys as direct picks, but this
        // screen — five controls, no text field for digits to type
        // into — left 1-5 dead, so reaching Apply meant walking the
        // whole chain from the top. Here the numbers jump focus to a
        // control in visual order instead of activating it: landing
        // on Apply & restart by accident must not restart anything,
        // Center is still the press that works the control. Dialogs
        // opened from here have their own window and never see this.
        // Number-pad 1-5 jump the same way (see numberKeyIndex).
        val numberIndex = numberKeyIndex(event.keyCode)
        if (numberIndex != null && numberIndex < 5 && event.isPlainKey) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val ids = intArrayOf(
                    R.id.webview_manager_button,
                    R.id.webview_optimize_switch,
                    R.id.loading_progress_switch,
                    R.id.check_update_button,
                    R.id.apply_button,
                )
                // Every control stays focusable, Check for updates
                // included while a check/download runs (updateBusy
                // guards the press, not the focus), so a number
                // always lands where it says.
                findViewById<View>(ids[numberIndex])
                    ?.requestFocus()
            }
            return true
        }
        // Home and End jump to the ends of a list on a keyboard, and
        // Page Up / Page Down page through it; this screen is five
        // controls, so both pairs land on the first or last control
        // instead of scrolling the page under a focus that stays
        // behind (the root ScrollView would happily scroll the
        // focused control off screen and leave Center working a
        // control the user cannot see). Plain keys only: a modified
        // Home or Page key belongs to the system or a keyboard
        // macro, handed back untouched. Landing on Apply still
        // does not press it — Center remains the working press.
        if ((event.keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                event.keyCode == KeyEvent.KEYCODE_MOVE_END ||
                event.keyCode == KeyEvent.KEYCODE_PAGE_UP ||
                event.keyCode == KeyEvent.KEYCODE_PAGE_DOWN) &&
            !event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && !event.isShiftPressed
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val target = if (event.keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                    event.keyCode == KeyEvent.KEYCODE_PAGE_UP
                ) {
                    R.id.webview_manager_button
                } else {
                    R.id.apply_button
                }
                findViewById<View>(target)?.requestFocus()
            }
            return true
        }
        // A focused switch answers Left/Right directionally — Left
        // off, Right on — the way the page highlight steps, instead
        // of leaving the direction to whatever the widget does with
        // a sideways press. Setting the state it already has is a
        // no-op, so leaning on the key cannot flip it back. Plain
        // keys only: a modified Left or Right is a keyboard chord,
        // and letting it through turned the switch off or on.
        val focused = currentFocus
        if (focused is MaterialSwitch &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) &&
            event.isPlainKey
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                focused.isChecked = event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            }
            return true
        }
        // Left softkey, a keyboard Menu key and F10 open the menu
        // on the chat screen; here there is no menu to open, so
        // answer with where it lives instead of leaving the keys
        // the rest of the app teaches as Menu dead on this screen.
        // Plain keys only, as in dialogs: a modified Menu or F10
        // belongs to a keyboard macro, handed back untouched.
        if ((event.keyCode == KeyEvent.KEYCODE_SOFT_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_MENU ||
                event.keyCode == KeyEvent.KEYCODE_F10) &&
            !event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && !event.isShiftPressed
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                longToast(R.string.settings_menu_on_chat)
            }
            return true
        }
        // Call is the voice toggle on the chat screen, and a
        // headset button and the Assist / Voice Assist keys are
        // Call by another name there (and answer the same way in
        // dialogs); here there is no voice to toggle, so answer
        // with where voice lives instead of letting any of those
        // presses fall through unhandled. Plain keys only, as
        // with the menu keys above.
        if ((event.keyCode == KeyEvent.KEYCODE_CALL ||
                event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK ||
                event.keyCode == KeyEvent.KEYCODE_ASSIST ||
                event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) &&
            !event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && !event.isShiftPressed
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                longToast(R.string.settings_voice_on_chat)
            }
            return true
        }
        // The rest of the page shortcut keys — Search, Camera,
        // Bookmark, Info, Guide, Explorer, Envelope, Zoom In and
        // Zoom Out, the other function keys, and the media and
        // channel keys — work on the chat screen and answer
        // behind a dialog, but were dead on this screen, one
        // screen after the page taught them. Answer with where
        // they live instead of opening find, attach or help
        // from Settings. The Settings key itself is already
        // here, so it says so. Media and channel keys stay the
        // music or voice session's while sound is playing, as
        // the volume keys do. Plain keys only, as above.
        val mediaKey = event.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD ||
            event.keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD ||
            event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
            event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
        if ((event.keyCode == KeyEvent.KEYCODE_SEARCH ||
                event.keyCode == KeyEvent.KEYCODE_CAMERA ||
                event.keyCode == KeyEvent.KEYCODE_SETTINGS ||
                event.keyCode == KeyEvent.KEYCODE_BOOKMARK ||
                event.keyCode == KeyEvent.KEYCODE_INFO ||
                event.keyCode == KeyEvent.KEYCODE_GUIDE ||
                event.keyCode == KeyEvent.KEYCODE_EXPLORER ||
                event.keyCode == KeyEvent.KEYCODE_ENVELOPE ||
                event.keyCode == KeyEvent.KEYCODE_ZOOM_IN ||
                event.keyCode == KeyEvent.KEYCODE_ZOOM_OUT ||
                event.keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ||
                mediaKey) &&
            !event.isCtrlPressed && !event.isAltPressed &&
            !event.isMetaPressed && !event.isShiftPressed &&
            !(mediaKey && audioPlaying())
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                longToast(
                    if (event.keyCode == KeyEvent.KEYCODE_SETTINGS) {
                        R.string.settings_already_here
                    } else {
                        R.string.settings_page_keys_on_chat
                    }
                )
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showWebViewManager() {
        // Building the manager scans providers and inflates the
        // picker, and showing it needs a live window; either throwing
        // here would close Settings (and the app behind it) on the
        // very press meant to fix a broken WebView. Say so and stay.
        try {
            lateinit var dialog: WebViewManagerDialog
            dialog = WebViewManagerDialog(this, DialogInterface.OnDismissListener {
                if (dialog.changedWebView()) {
                    try {
                        Toast.makeText(this, R.string.webview_restart_required, Toast.LENGTH_LONG).show()
                    } catch (t: Throwable) {
                        // The restart below is the point; the word is not.
                    }
                    restartApp()
                }
            })
            dialog.show()
        } catch (t: Throwable) {
            Log.e(TAG, "WebView manager failed to open", t)
            try {
                Toast.makeText(this, R.string.webview_manager_failed, Toast.LENGTH_LONG).show()
            } catch (ignored: Throwable) {
                // Even the word must not crash Settings.
            }
        }
    }

    private fun bindPrefSwitch(@IdRes id: Int, key: String, label: String) {
        findViewById<MaterialSwitch>(id).apply {
            isChecked = appPrefs.prefBoolean(key, false)
            setOnCheckedChangeListener { _, checked ->
                // A save that throws keeps the switch's choice for
                // this session (prefPutBoolean) instead of closing
                // Settings on the press; it may not be remembered
                // next time, and flipping it again retries.
                appPrefs.prefPutBoolean(key, checked)
                Log.i(TAG, "$label -> $checked")
            }
        }
    }

    // ---- Self-update: check -> show -> download -> verify -> ask -> install.
    // Every dialog lands D-pad focus on its main action so Center works
    // without touch; nothing downloads or installs without a keypress.

    private fun checkForUpdates() {
        if (updateBusy) {
            longToast(R.string.update_busy)
            return
        }
        updateBusy = true
        updateStatus.setText(R.string.update_checking)
        UpdateChecker.checkForUpdates(appVersion) { info, errorMessage ->
            runOnUiThread { showUpdateResult(info, errorMessage) }
        }
    }

    private fun showUpdateResult(info: UpdateChecker.ReleaseInfo?, errorMessage: String?) {
        updateBusy = false
        when {
            errorMessage != null || info == null ->
                updateStatus.text = getString(
                    R.string.update_check_failed, errorMessage ?: "unknown error"
                )
            !info.updateAvailable ->
                updateStatus.text = getString(R.string.update_up_to_date) + " (v$appVersion)"
            info.apkUrl == null -> {
                // Newer release but no APK asset to self-update with: the
                // release page is the honest fallback.
                updateStatus.text = getString(R.string.update_available, info.version)
                val shown = showFocusedDialog(
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.update_available_title)
                        .setMessage(
                            getString(R.string.update_no_apk_body, info.version)
                        )
                        .setPositiveButton(R.string.update_open_page_first) { _, _ ->
                            if (info.pageUrl.isNotEmpty()) openInBrowser(info.pageUrl)
                        }
                        .setNegativeButton(R.string.update_later_second, null),
                    DialogInterface.BUTTON_POSITIVE,
                    DialogInterface.BUTTON_NEGATIVE,
                )
                if (!shown) updateStatus.setText(R.string.update_dialog_failed)
            }
            else -> {
                updateStatus.text = getString(R.string.update_available, info.version)
                val sizeText = if (info.apkSize > 0) {
                    " (${info.apkSize / 1024} KB)"
                } else {
                    ""
                }
                val shown = showFocusedDialog(
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.update_available_title)
                        .setMessage(
                            getString(R.string.update_download_body, info.version, sizeText)
                        )
                        .setPositiveButton(R.string.update_download_first) { _, _ ->
                            downloadUpdate(info)
                        }
                        .setNeutralButton(R.string.update_open_page_second) { _, _ ->
                            if (info.pageUrl.isNotEmpty()) openInBrowser(info.pageUrl)
                        }
                        .setNegativeButton(R.string.update_later_third, null),
                    DialogInterface.BUTTON_POSITIVE,
                    DialogInterface.BUTTON_NEUTRAL,
                    DialogInterface.BUTTON_NEGATIVE,
                )
                if (!shown) updateStatus.setText(R.string.update_dialog_failed)
            }
        }
    }

    private fun downloadUpdate(info: UpdateChecker.ReleaseInfo) {
        if (updateBusy) {
            longToast(R.string.update_busy)
            return
        }
        updateBusy = true
        updateStatus.text = getString(R.string.update_downloading, info.version)
        UpdateChecker.downloadAndVerify(
            this, info,
            onStatus = { status -> runOnUiThread { updateStatus.text = status } },
            onDone = { file, problem ->
                runOnUiThread {
                    updateBusy = false
                    if (file == null) {
                        updateStatus.text = getString(
                            R.string.update_verify_failed,
                            problem ?: "download failed"
                        )
                    } else {
                        updateStatus.text = getString(
                            R.string.update_ready, info.version
                        )
                        askInstall(file)
                    }
                }
            }
        )
    }

    private fun askInstall(file: File) {
        pendingInstall = file
        val shown = showFocusedDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_ready_title)
                .setMessage(R.string.update_install_body)
                .setPositiveButton(R.string.update_install_first) { _, _ ->
                    installUpdate(file)
                }
                .setNegativeButton(R.string.update_later_second) { _, _ ->
                    updateStatus.setText(R.string.update_pending)
                },
            DialogInterface.BUTTON_POSITIVE,
            DialogInterface.BUTTON_NEGATIVE,
        )
        // The verified file stays pending either way; the status
        // line is where a prompt that could not open is said.
        if (!shown) updateStatus.setText(R.string.update_dialog_failed)
    }

    private fun installUpdate(file: File) {
        if (!canInstallPackages()) {
            // Android 8+ gate: the user must allow MuseFlip to install apps.
            // Send them to that exact settings screen; onResume re-asks.
            awaitingInstallPermission = true
            val shown = showFocusedDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.update_permission_title)
                    .setMessage(R.string.update_permission_body)
                    .setPositiveButton(R.string.update_open_settings_first) { _, _ ->
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (e: Exception) {
                            awaitingInstallPermission = false
                            longToast(R.string.update_permission_failed)
                        }
                    }
                    .setNegativeButton(R.string.update_later_second) { _, _ ->
                        awaitingInstallPermission = false
                        updateStatus.setText(R.string.update_pending)
                    },
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            )
            if (!shown) {
                // Nothing is being awaited if the prompt never
                // opened; a stray onResume must not re-ask cold.
                awaitingInstallPermission = false
                updateStatus.setText(R.string.update_dialog_failed)
            }
            return
        }
        pendingInstall = null
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            Log.e(TAG, "installer launch failed", e)
            pendingInstall = file
            updateStatus.text = getString(
                R.string.update_install_failed, e.message ?: "no installer"
            )
        }
    }

    private fun canInstallPackages(): Boolean =
        // Asking Android can itself fail; answering no sends the
        // user to the allow-installs screen, which is the safe
        // side, instead of closing Settings over the question.
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || try {
            packageManager.canRequestPackageInstalls()
        } catch (t: Throwable) {
            Log.e(TAG, "canRequestPackageInstalls failed", t)
            false
        }

    /**
     * Shows [builder]'s dialog with D-pad focus on the positive button.
     * [buttons] are its button ids in number order, matching the numbers
     * in their labels: these prompts have no text field, so the number
     * keys pick a button at once instead of a Left/Right walk from the
     * focused main action — 1 is always that main action (download,
     * install, open) and Later is always the last number, the same
     * habit the page-address and link dialogs teach. Nothing here is
     * destructive and focus already starts on the main action, so a
     * number press decides nothing Center would not. The right
     * softkey still cancels, inside buttonsByNumber's one listener.
     */
    private fun showFocusedDialog(
        builder: MaterialAlertDialogBuilder,
        vararg buttons: Int,
    ): Boolean {
        // These prompts arrive after a network check or download,
        // so Settings may already be finishing, and showing can
        // fail on a dead window besides. Either way the prompt
        // must not close Settings: false lets the caller put the
        // word in the status line and clear any waiting state, so
        // checking again can ask afresh.
        if (isFinishing || isDestroyed) return false
        val dialog = builder.showOrNull() ?: return false
        dialog.buttonsByNumber(*buttons).focusPositiveButton()
        return true
    }

    private val appVersion: String
        @Suppress("DEPRECATION")
        get() = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
        } catch (e: PackageManager.NameNotFoundException) {
            "0"
        }

    private companion object {
        const val TAG = "SettingsActivity"
    }
}
