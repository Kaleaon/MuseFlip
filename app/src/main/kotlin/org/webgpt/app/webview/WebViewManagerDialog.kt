package org.webgpt.app.webview

import android.app.Activity
import android.content.DialogInterface
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.webgpt.app.R
import org.webgpt.app.buttonsByNumber
import org.webgpt.app.chatKeysBehindDialog
import org.webgpt.app.isPlainKey
import org.webgpt.app.modifiedActivationKey
import org.webgpt.app.openInBrowser
import org.webgpt.app.scrollableDialogMessage
import org.webgpt.app.volumeFocusStep

/**
 * Material AlertDialog that hosts the WebView picker UI.
 *
 * Two tabs:
 *  - **Installed**: every installed WebView provider. Pressing a row marks
 *    it; OK saves its package name to SharedPreferences, Back/cancel keeps
 *    the provider already in use.
 *  - **Downloader**: [WebViewSource] rows. Each "Download" button opens the
 *    source's page in the browser; the user installs the APK manually.
 *
 * The neutral "Learn more" button opens a second dialog on top of this one that
 * explains why switching WebViews can help (copy button, microphone and
 * performance fixes; Thorium is recommended for Huawei).
 *
 * Dialog stacking: "Understood" dismisses only the info dialog and returns the
 * user to the manager. Tapping outside the info dialog (or pressing back)
 * cancels BOTH dialogs. A non-cancelable manager (the unsupported-WebView gate
 * in MainActivity) stays up either way, so the forced pick cannot be bypassed.
 */
class WebViewManagerDialog @JvmOverloads constructor(
    private val activity: Activity,
    onDismissListener: DialogInterface.OnDismissListener? = null
) : MaterialAlertDialogBuilder(activity) {

    private val installedAdapter: WebViewInstalledAdapter

    /** Inflated picker body, kept so show() can land D-pad focus in it. */
    private val dialogView: View

    /** The shown manager dialog, so the info dialog can dismiss it on cancel. */
    private var managerDialog: AlertDialog? = null

    /**
     * `android.app.Dialog` has no public `isCancelable()` getter, so the builder
     * remembers the value itself. The info dialog's cancel handler needs it to
     * know whether the manager may be dismissed together with it.
     */
    private var managerCancelable = true

    init {
        val sources = buildSources()
        val view = activity.layoutInflater.inflate(R.layout.dialog_webview_manager, null)
        dialogView = view

        val tabs = view.findViewById<MaterialButtonToggleGroup>(R.id.tgl_tab)
        val installedTab = view.findViewById<LinearLayout>(R.id.lay_installed)
        val downloaderTab = view.findViewById<LinearLayout>(R.id.lay_downloader)
        val installedList = view.findViewById<RecyclerView>(R.id.lst_installed)
        val downloaderList = view.findViewById<RecyclerView>(R.id.lst_downloader)

        view.findViewById<View>(R.id.txt_unsupported).visibility =
            if (WebViewUtil.isSupported()) View.GONE else View.VISIBLE

        tabs.addOnButtonCheckedListener { group, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            // A tab switch that throws must not close the picker it
            // switches: the rows already showing stay usable.
            runCatching {
                val showInstalled = group.indexOfChild(view.findViewById<View>(checkedId)) == 0
                installedTab.visibility = if (showInstalled) View.VISIBLE else View.GONE
                downloaderTab.visibility = if (showInstalled) View.GONE else View.VISIBLE
            }
        }

        installedAdapter = WebViewInstalledAdapter(activity, installedList, view.findViewById<TextView>(R.id.txt_empty))
        installedList.layoutManager = LinearLayoutManager(activity)
        installedList.adapter = installedAdapter
        installedList.itemAnimator = null

        downloaderList.layoutManager = LinearLayoutManager(activity)
        downloaderList.adapter = WebViewDownloaderAdapter(activity, sources.toTypedArray())

        view.findViewById<View>(R.id.btn_refresh).setOnClickListener {
            // Refresh is how a just-installed provider appears; a scan
            // or redraw that throws must keep the picker (and the rows
            // already shown) instead of closing the recovery path.
            val found = runCatching {
                installedAdapter.reloadData().also { installedAdapter.notifyDataSetChanged() }
            }.getOrNull()
            if (found == null) {
                toast { activity.getString(R.string.webview_refresh_failed) }
            } else {
                // A silent redraw cannot tell "still one provider" from "the one
                // just installed appeared", so Refresh reports its count.
                toast {
                    if (found == 0) {
                        activity.getString(R.string.webview_refresh_none)
                    } else {
                        activity.getString(R.string.webview_refresh_found, found)
                    }
                }
            }
        }

        setTitle(R.string.webview_manager)
        // A literal English string: Material's default android.R.string.ok is
        // auto-translated by the framework (e.g. "Aceptar"), and this app is English-only.
        setPositiveButton("OK", null)
        // The listener is a placeholder. show() attaches the real one afterwards so
        // that tapping "Learn more" does not auto-dismiss this dialog.
        setNeutralButton(R.string.learn_more, null)
        setOnDismissListener(onDismissListener)
        setView(view)
    }

    /** Remembers the cancelable flag (see [managerCancelable]) and applies it to the dialog. */
    override fun setCancelable(cancelable: Boolean): MaterialAlertDialogBuilder {
        managerCancelable = cancelable
        return super.setCancelable(cancelable)
    }

    /**
     * Shows the manager and re-wires its "Learn more" button. Buttons registered
     * through the builder dismiss the dialog on click; a listener set on the
     * Button after show() does not, which lets the info dialog stack on top.
     */
    override fun show(): AlertDialog {
        val dialog = super.show()
        // One key listener for all the keypad jobs (a second
        // setOnKeyListener would replace the first): the side volume
        // keys walk the tabs, provider rows and buttons like D-pad
        // Up/Down, repeats counting — they do that on the page, in
        // lists, in dialog text and in Settings, and here they still
        // adjusted a volume nothing was using; while voice or
        // read-aloud sounds they stay volume keys. Right softkey and
        // Escape are Back, like every other dialog — but only while
        // this manager is cancelable, the forced-picker gate
        // (MainActivity) must stay up until a provider is picked —
        // and 1/2 jump straight to the Installed/Downloader tab (the
        // number is in the tab label), 3 refreshes the Installed
        // list and 4 opens Learn more, instead of walking focus back
        // up to the tabs from deep in a provider list. The tab and
        // volume keys work in the forced gate too; neither picks
        // anything. Home and End land on the first and last row of
        // the showing tab and Page Up and Page Down move a screenful,
        // like Settings and the menu lists — these two lists are
        // RecyclerViews, so the shared list handler never reached
        // them and a long provider list was a one-by-one walk.
        // Focus only: landing on a row marks nothing and downloads
        // nothing, Center still does that.
        dialog.setOnKeyListener { _, keyCode, event ->
            if (runCatching {
                    modifiedActivationKey(dialog.currentFocus, keyCode, event)
                }.getOrDefault(false)
            ) {
                // Modified Center, Enter or Space marks no
                // provider, downloads nothing and presses no tab
                // or OK through the framework.
                true
            } else if (runCatching {
                    chatKeysBehindDialog(activity, keyCode, event)
                }.getOrDefault(false)
            ) {
                true
            } else if (runCatching {
                    volumeFocusStep(
                        dialog.currentFocus,
                        dialogView.findViewById(R.id.btn_installed),
                        keyCode, event,
                    )
                }.getOrDefault(false)
            ) {
                true
            } else if (runCatching {
                    jumpInVisibleList(dialog.currentFocus, keyCode, event)
                }.getOrDefault(false)
            ) {
                true
            } else if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) {
                false
            } else if (!event.isPlainKey) {
                // A modified digit is a keyboard chord, not the
                // printed tab or button number, and a modified
                // right softkey or Escape is not Back. Handed
                // back untouched.
                false
            } else when (keyCode) {
                KeyEvent.KEYCODE_SOFT_RIGHT, KeyEvent.KEYCODE_ESCAPE ->
                    if (managerCancelable) {
                        // Consumed either way: a cancel that throws
                        // leaves the picker up, not the app closed.
                        runCatching { dialog.cancel() }
                        true
                    } else {
                        false
                    }
                // Number-pad 1 and 2 switch tabs the same way.
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> {
                    selectTab(R.id.btn_installed)
                    true
                }
                KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> {
                    selectTab(R.id.btn_downloader)
                    true
                }
                // 3 refreshes the Installed list, matching its
                // label; the button lives on that tab, so on the
                // Downloader tab the key is handed back instead of
                // refreshing a list that is not on screen.
                KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> {
                    val installedShowing = dialogView
                        .findViewById<View>(R.id.lay_installed)
                        ?.visibility == View.VISIBLE
                    if (installedShowing) {
                        runCatching {
                            dialogView.findViewById<View>(R.id.btn_refresh)
                                ?.performClick()
                        }
                        true
                    } else {
                        false
                    }
                }
                // 4 opens Learn more, matching its label. OK is
                // deliberately left unnumbered: it applies the
                // marked provider and restarts, so no stray digit
                // should be able to press it.
                KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> {
                    runCatching {
                        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                            ?.performClick()
                    }
                    true
                }
                else -> false
            }
        }
        managerDialog = dialog
        // OK is the only press that saves the marked provider; the dismiss
        // listener then restarts if it differs from the one running. Back or
        // cancelling dismisses without committing, so the current provider
        // stays. (The forced-picker gate is non-cancelable, so OK is still
        // its only way through.)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            // A save that threw must not dismiss into a restart that
            // changes nothing: keep the picker up, say so, and let OK
            // retry or Back keep the provider in use.
            if (installedAdapter.commitSelection()) {
                // The choice is saved either way; a dismiss that
                // throws must say so (reopening applies it) instead
                // of closing the app over a saved pick.
                runCatching { dialog.dismiss() }.onFailure {
                    toast { activity.getString(R.string.webview_choice_saved_close_failed) }
                }
            } else {
                toast { activity.getString(R.string.webview_choice_save_failed) }
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { showInfoDialog() }
        // Keypad: land focus on the checked tab so D-pad Down walks the
        // picker rows and Center switches tabs, no touch needed. Posted so
        // the dialog window has attached before focus is requested.
        dialogView.post {
            runCatching {
                dialogView.findViewById<View>(R.id.btn_installed)?.requestFocus()
            }
        }
        return dialog
    }

    /**
     * Plain Home, End, Page Up and Page Down while focus sits in the
     * showing tab's list: first row, last row, or a screenful either
     * way, clamped at the ends. A screenful is however many rows are
     * actually visible, so it tracks the phone and the row height.
     * Page repeats count, as in the menu lists. Modified keys, and
     * focus anywhere else in the dialog (tabs, Refresh, OK), are
     * handed back untouched. Returns true only when the press was
     * answered here; landing on a row picks nothing.
     */
    private fun jumpInVisibleList(
        currentFocus: View?,
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (keyCode != KeyEvent.KEYCODE_MOVE_HOME &&
            keyCode != KeyEvent.KEYCODE_MOVE_END &&
            keyCode != KeyEvent.KEYCODE_PAGE_UP &&
            keyCode != KeyEvent.KEYCODE_PAGE_DOWN
        ) {
            return false
        }
        if (event.isCtrlPressed || event.isAltPressed ||
            event.isMetaPressed || event.isShiftPressed
        ) {
            return false
        }
        val installedShowing =
            dialogView.findViewById<View>(R.id.lay_installed)?.visibility == View.VISIBLE
        val list = dialogView.findViewById<RecyclerView>(
            if (installedShowing) R.id.lst_installed else R.id.lst_downloader
        ) ?: return false
        // The focused view is the row itself on the Installed tab
        // and the Download button inside the row on the Downloader
        // tab; walk up to the row either way. Focus outside this
        // list is not ours to move.
        var row: View = currentFocus ?: return false
        while (row.parent != list) {
            row = row.parent as? View ?: return false
        }
        val count = list.adapter?.itemCount ?: 0
        if (count <= 0) return true
        val current = list.getChildAdapterPosition(row)
        if (current !in 0 until count) return true
        val layout = list.layoutManager as? LinearLayoutManager
        val page = layout?.let {
            it.findLastVisibleItemPosition() - it.findFirstVisibleItemPosition() + 1
        }?.takeIf { it > 0 } ?: 8
        val target = when (keyCode) {
            KeyEvent.KEYCODE_MOVE_HOME -> 0
            KeyEvent.KEYCODE_MOVE_END -> count - 1
            KeyEvent.KEYCODE_PAGE_UP -> maxOf(current - page, 0)
            else -> minOf(current + page, count - 1)
        }
        focusListRow(list, target)
        return true
    }

    /**
     * Scrolls [target] into view and lands focus on it once it is
     * laid out. A row past the screenful is not bound yet when the
     * scroll is asked for, so the focus request waits for the post
     * and, if the holder still is not there, for one layout pass.
     * Each step fails alone: a jump that cannot land leaves focus
     * where it was instead of closing the picker.
     */
    private fun focusListRow(list: RecyclerView, target: Int) {
        runCatching { list.scrollToPosition(target) }
        runCatching {
            list.post {
                val holder = runCatching {
                    list.findViewHolderForAdapterPosition(target)
                }.getOrNull()
                if (holder != null) {
                    runCatching { rowFocusTarget(holder.itemView).requestFocus() }
                } else {
                    runCatching {
                        list.addOnLayoutChangeListener(
                            object : View.OnLayoutChangeListener {
                                override fun onLayoutChange(
                                    view: View,
                                    left: Int,
                                    top: Int,
                                    right: Int,
                                    bottom: Int,
                                    oldLeft: Int,
                                    oldTop: Int,
                                    oldRight: Int,
                                    oldBottom: Int,
                                ) {
                                    list.removeOnLayoutChangeListener(this)
                                    runCatching {
                                        list.findViewHolderForAdapterPosition(target)
                                            ?.let { rowFocusTarget(it.itemView).requestFocus() }
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    /**
     * The view in a row that takes D-pad focus: the row itself when
     * it is focusable (Installed), else its first focusable
     * descendant (the Downloader tab's Download button).
     */
    private fun rowFocusTarget(row: View): View {
        if (row.isFocusable) return row
        if (row is ViewGroup) {
            for (index in 0 until row.childCount) {
                val child = row.getChildAt(index)
                if (child.visibility != View.VISIBLE) continue
                val target = rowFocusTarget(child)
                if (target.isFocusable) return target
            }
        }
        return row
    }

    /**
     * Switches to the given tab and lands D-pad focus on its button, so
     * Down walks that tab's rows from the top. Checking the already-checked
     * tab fires no listener, which is fine: its rows are already showing,
     * and the press still brings focus back up to the tab.
     */
    private fun selectTab(tabId: Int) {
        // Each half alone: a check that throws must not also lose
        // the focus landing, or the other way round.
        runCatching {
            dialogView.findViewById<MaterialButtonToggleGroup>(R.id.tgl_tab)?.check(tabId)
        }
        runCatching { dialogView.findViewById<View>(tabId)?.requestFocus() }
    }

    /** A word at the bottom of the screen; even building it must not crash the picker. */
    private fun toast(message: () -> CharSequence) {
        runCatching { Toast.makeText(activity, message(), Toast.LENGTH_LONG).show() }
    }

    /** True if the user picked a different WebView than the one currently running (needs a restart). */
    fun changedWebView(): Boolean {
        val selected = installedAdapter.selectedWebView ?: return false
        val current = WebViewUtil.currentProvider ?: return false
        return selected.packageName != current.packageName
    }

    private fun showInfoDialog() {
        // Keypad: the body is several lines at 480px wide, so it gets the
        // shared D-pad-scrollable dialog body (like help/welcome) instead
        // of a plain message whose overflow needs a touch drag. Focus
        // lands on the text; Down past the end reaches Understood, and
        // Center there returns to the manager. Back still cancels (and
        // dismisses the manager too, when it is cancelable).
        // The explanation must not crash the picker it explains: if
        // building or showing it throws (window gone, body unbuildable),
        // say so and leave the manager up.
        try {
            val scroll = scrollableDialogMessage(
                activity, activity.getString(R.string.webview_info_body)
            )
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.webview_info_title)
                .setView(scroll)
                .setPositiveButton(R.string.understood, null)
                .setOnCancelListener {
                    if (managerCancelable) {
                        runCatching { managerDialog?.takeIf { it.isShowing }?.dismiss() }
                    }
                }
                .show()
                // 1 is Understood, matching its label; right softkey
                // still cancels, inside the same listener.
                .buttonsByNumber(DialogInterface.BUTTON_POSITIVE)
            scroll.post { runCatching { scroll.requestFocus() } }
        } catch (t: Throwable) {
            toast { activity.getString(R.string.webview_manager_failed) }
        }
    }

    private fun buildSources(): List<WebViewSource> = listOf(
        WebViewSource(
            WebViewImplementation.GOOGLE,
            "Android System WebView",
            "Google Play Store",
            openOnClick("https://play.google.com/store/apps/details?id=com.google.android.webview"),
            supported = true
        ),
        WebViewSource(
            WebViewImplementation.THORIUM,
            "Thorium WebView",
            "github.com/Alex313031/Thorium-Android",
            openOnClick("https://github.com/Alex313031/Thorium-Android"),
            // Thorium cannot replace the AOSP "com.android.webview" default.
            supported = WebViewUtil.defaultProvider?.packageName != "com.android.webview"
        ),
        WebViewSource(
            WebViewImplementation.MULCH,
            "Mulch WebView",
            "gitlab.com/divested-mobile/mulch",
            openOnClick("https://gitlab.com/divested-mobile/mulch"),
            supported = true
        )
    )

    private fun openOnClick(url: String) = View.OnClickListener {
        // openInBrowser already fails soft; the belt here keeps a
        // Download press from ever closing the picker.
        runCatching { activity.openInBrowser(url) }
    }
}
