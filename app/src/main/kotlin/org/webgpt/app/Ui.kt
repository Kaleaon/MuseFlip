package org.webgpt.app

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Message
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** True while the system is in night mode. */
internal val Context.isDarkMode: Boolean
    get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

internal fun Context.longToast(message: CharSequence) {
    // A toast is how failures get reported; it must never become one itself
    // (dead window token, a context already torn down, and the like).
    runCatching { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
}

/** Resource-id form of [longToast]; reading the words is guarded too. */
internal fun Context.longToast(messageRes: Int, vararg formatArgs: Any) {
    runCatching { longToast(getString(messageRes, *formatArgs)) }
}

/** Short form of [longToast], same guard. */
internal fun Context.shortToast(message: CharSequence) {
    runCatching { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
}

/** Resource-id form of [shortToast]; reading the words is guarded too. */
internal fun Context.shortToast(messageRes: Int, vararg formatArgs: Any) {
    runCatching { shortToast(getString(messageRes, *formatArgs)) }
}

/**
 * True while sound is actually playing (read-aloud, media) or a
 * voice session holds the audio mode, so the side volume keys
 * stay volume keys then instead of scrolling. Shared by the page
 * layer and the native dialogs, which are separate windows the
 * page layer never sees. Any failure answers true: losing scroll
 * is a nuisance, losing volume control mid-voice is worse.
 */
internal fun Context.audioPlaying(): Boolean = try {
    val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    audio == null || audio.isMusicActive ||
        audio.mode == AudioManager.MODE_IN_COMMUNICATION ||
        audio.mode == AudioManager.MODE_IN_CALL
} catch (t: Throwable) {
    true
}

/**
 * Side volume keys as D-pad Up/Down for the native windows the page
 * layer never sees — Settings, the WebView manager, button and
 * image dialogs.
 * They already scroll the page, walk list rows and read long dialog
 * text; in these windows they still adjusted a volume nothing was
 * using, one screen after the habit was taught. Here they move
 * focus the way D-pad Up/Down does (focusSearch, so the explicit
 * nextFocus chains in Settings and the manager layout are honoured),
 * repeats count so holding one keeps walking, and at either end
 * focus simply stays. [fallback] takes focus when nothing holds it
 * yet. While voice or read-aloud is sounding they stay volume keys
 * (audioPlaying), exactly as everywhere else, and the press is
 * handed back unhandled. Plain keys only, like the numbered picks:
 * a modified volume key is a keyboard chord, not a D-pad step, and
 * is handed back untouched. Returns true when the press was consumed,
 * including the matching key-up, so no half press adjusts anything.
 */
internal fun volumeFocusStep(
    focused: View?,
    fallback: View?,
    keyCode: Int,
    event: KeyEvent,
): Boolean {
    val direction = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> View.FOCUS_UP
        KeyEvent.KEYCODE_VOLUME_DOWN -> View.FOCUS_DOWN
        else -> return false
    }
    if (!event.isPlainKey) return false
    val context = (focused ?: fallback)?.context ?: return false
    if (context.audioPlaying()) return false
    if (event.action == KeyEvent.ACTION_DOWN) {
        val target = focused?.focusSearch(direction) ?: fallback
        if (target != null && target !== focused) target.requestFocus()
    }
    return true
}

/**
 * Enter submits a native single-line dialog field (find-in-page, page
 * prompt). Declaring an IME action alone does nothing without a listener,
 * and on a keypad phone the alternative is a D-pad walk down to the
 * dialog button after every entry. Only the editor action / Enter key
 * submits; D-pad Center is left alone so an IME can still use it to
 * confirm a composing candidate.
 */
internal fun EditText.onEnterSubmit(action: () -> Unit) {
    setOnEditorActionListener { _, actionId, event ->
        // Plain Enter only: a modified Enter is a keyboard chord,
        // not the submit press, even when the IME also reports an
        // action id for it. An IME button press carries no event
        // and still submits.
        val enterKey = event?.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 && event.isPlainKey &&
            (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        val modifiedEnter = event != null && !event.isPlainKey &&
            (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        if (!modifiedEnter && (enterKey ||
            actionId == EditorInfo.IME_ACTION_SEARCH ||
            actionId == EditorInfo.IME_ACTION_DONE ||
            actionId == EditorInfo.IME_ACTION_GO ||
            actionId == EditorInfo.IME_ACTION_SEND)
        ) {
            action()
            true
        } else {
            false
        }
    }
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

/** Same, for the safe button of a question whose positive button leaves or deletes. */
internal fun AlertDialog.focusNegativeButton() {
    getButton(DialogInterface.BUTTON_NEGATIVE)?.let { button ->
        button.post { button.requestFocus() }
    }
}

/**
 * Home and End (and Page Up / Page Down) for a dialog whose
 * controls are its buttons: plain Home or Page Up lands focus
 * on the first of [ordered] and plain End or Page Down on the
 * last, without pressing either — the ends habit Settings, the
 * menu lists, the WebView picker, long dialog text and the
 * image dialog already teach, which these button dialogs still
 * ignored, so reaching the far button meant a Left/Right walk
 * from wherever focus started. Landing only: Center remains
 * the press, so End on a question whose far side deletes or
 * leaves still decides nothing, exactly as End in Settings
 * lands on apply and restart without pressing it. Numbered
 * dialogs pass their number order, so Home is the 1 button and
 * End the last numbered one; unnumbered questions pass
 * negative, neutral, positive, so Home is the safe side focus
 * starts on and End the far side.
 *
 * Only while a button (or nothing yet) holds focus. A text
 * field keeps Home and End for its caret and a long message
 * body keeps them for its first and last line — both already
 * answer the keys, and this listener runs before the focused
 * view sees them, so taking them there would break typing and
 * reading to land on a button instead. Modified keys are
 * handed back, as everywhere else. Returns true when consumed.
 */
private fun AlertDialog.buttonEndsStep(
    ordered: List<Int>,
    keyCode: Int,
    event: KeyEvent,
): Boolean {
    val first = keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
        keyCode == KeyEvent.KEYCODE_PAGE_UP
    val last = keyCode == KeyEvent.KEYCODE_MOVE_END ||
        keyCode == KeyEvent.KEYCODE_PAGE_DOWN
    if (!first && !last) return false
    if (event.isCtrlPressed || event.isAltPressed ||
        event.isMetaPressed || event.isShiftPressed
    ) {
        return false
    }
    val focused = currentFocus
    if (focused != null && focused !is android.widget.Button) return false
    val shown = ordered.mapNotNull { getButton(it) }
        .filter { it.visibility == View.VISIBLE && it.isEnabled }
    val target = if (first) shown.firstOrNull() else shown.lastOrNull()
    target ?: return false
    if (event.action == KeyEvent.ACTION_DOWN) {
        runCatching { target.requestFocus() }
    }
    return true
}

/**
 * True for a key press with no Ctrl, Alt, Meta or Shift held.
 * The numbered picks and the Back mirrors in the native windows
 * answer plain keys only: a modified digit is a keyboard chord
 * (Ctrl+1, Shift+1), not the printed number, and letting it
 * through clicked whatever the number named -- sharing an image,
 * downloading or installing an update, closing the app from the
 * connection-problem dialog -- while a modified right softkey
 * or Escape cancelled a dialog the same way. The movement keys
 * in those windows answer plain keys only too: a modified D-pad
 * or volume key still wrapped a list, jumped a screenful, read
 * dialog text or walked controls, and a modified Left or Right
 * in Settings turned a focused switch off or on. Modified
 * presses are handed back untouched, as everywhere else in the app.
 */
internal val KeyEvent.isPlainKey: Boolean
    get() = !isCtrlPressed && !isAltPressed && !isMetaPressed &&
        !isShiftPressed

/**
 * True for a modified press of a key the framework itself turns
 * into a click: D-pad Center, Enter, number-pad Enter and Space
 * work the focused button, list row, switch or provider row
 * whether or not any custom handler answers them, so guarding
 * only the numbered picks and movement left Ctrl or Shift held
 * with Center still sharing, downloading, installing, closing
 * the app or flipping a switch. Callers consume the whole press
 * (down and up) before the focused view sees it. A text field
 * keeps modified Space and Center -- Shift+Space types a space
 * and an IME may use Center for a candidate -- but modified
 * Enter there is guarded too, so it cannot submit the field.
 */
internal fun modifiedActivationKey(
    focused: View?,
    keyCode: Int,
    event: KeyEvent,
): Boolean {
    if (event.isPlainKey) return false
    return when (keyCode) {
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> true
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_SPACE -> focused !is EditText
        else -> false
    }
}

/**
 * LEFT softkey (and a keyboard Menu key) opens the menu and
 * the Call key toggles voice, but only on the chat screen: a
 * dialog is a separate window the page layer never sees, so
 * in help, a question, a text box, a menu list, the image
 * dialog or the WebView picker those keys did nothing at
 * all, one screen after the habit was taught — and opening
 * the menu or starting voice behind a modal dialog would be
 * worse than nothing. Answer with where they live instead,
 * the way Settings answers the Call key, and consume the
 * whole press so no half of it leaks to the chat behind.
 * A headset hook and the Assist / Voice Assist keys are
 * the Call key by another name on the page, and F10 is
 * the left softkey by another name there, so they get
 * the same answer here. The rest of the page shortcut keys
 * — Search, Camera, Settings, Bookmark, Info, Guide,
 * Explorer, Envelope, Zoom In and Zoom Out, the other
 * function keys, and the media and channel keys that jump
 * between messages or scroll — were dead behind a dialog
 * the same way, so they answer here too instead of opening
 * find, attach, settings or help behind the modal. Media
 * and channel keys are the exception while sound is
 * playing: then they belong to the music or voice session,
 * exactly as the volume keys do, and are handed back.
 * Plain keys only: a modified Menu or Call key belongs to
 * a keyboard macro, handed back untouched. Returns true
 * when consumed.
 */
internal fun chatKeysBehindDialog(
    context: Context,
    keyCode: Int,
    event: KeyEvent,
): Boolean {
    val mediaKey = keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
        keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
        keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
        keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
        keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD ||
        keyCode == KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD ||
        keyCode == KeyEvent.KEYCODE_CHANNEL_UP ||
        keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
    if (keyCode != KeyEvent.KEYCODE_SOFT_LEFT &&
        keyCode != KeyEvent.KEYCODE_MENU &&
        keyCode != KeyEvent.KEYCODE_F10 &&
        keyCode != KeyEvent.KEYCODE_CALL &&
        keyCode != KeyEvent.KEYCODE_HEADSETHOOK &&
        keyCode != KeyEvent.KEYCODE_ASSIST &&
        keyCode != KeyEvent.KEYCODE_VOICE_ASSIST &&
        keyCode != KeyEvent.KEYCODE_SEARCH &&
        keyCode != KeyEvent.KEYCODE_CAMERA &&
        keyCode != KeyEvent.KEYCODE_SETTINGS &&
        keyCode != KeyEvent.KEYCODE_BOOKMARK &&
        keyCode != KeyEvent.KEYCODE_INFO &&
        keyCode != KeyEvent.KEYCODE_GUIDE &&
        keyCode != KeyEvent.KEYCODE_EXPLORER &&
        keyCode != KeyEvent.KEYCODE_ENVELOPE &&
        keyCode != KeyEvent.KEYCODE_ZOOM_IN &&
        keyCode != KeyEvent.KEYCODE_ZOOM_OUT &&
        keyCode !in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 &&
        !mediaKey
    ) {
        return false
    }
    if (mediaKey && context.audioPlaying()) {
        return false
    }
    if (event.isCtrlPressed || event.isAltPressed ||
        event.isMetaPressed || event.isShiftPressed
    ) {
        return false
    }
    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
        context.longToast(R.string.dialog_chat_keys_behind)
    }
    return true
}

/**
 * RIGHT softkey is Back on this phone, but a dialog window only
 * answers the hardware Back key by itself: pressing the right
 * softkey on the menu lists cancelled them (pickListRowByKey),
 * while every other native dialog — help, the clear/sign-out
 * questions, find, go to address, image actions, update prompts,
 * page JS dialogs — ignored the key the rest of the app taught
 * as Back. This gives a cancelable dialog the same exit: the
 * right softkey cancels it, running exactly the cancel path
 * hardware Back runs (group menus still return, JS results
 * still answer cancelled, rename still returns to its list).
 * Escape cancels the same way: it mirrors the right softkey on
 * the page (keyboard mirror keys), and a dialog is a separate
 * window that never sees that layer, so without this the same
 * key did nothing one screen later.
 *
 * Cancelable dialogs only. cancel() dismisses even a
 * non-cancelable dialog, so the welcome and offline dialogs and
 * the forced WebView-picker gate must never get this — their
 * whole point is that there is no way past but the button.
 * List dialogs must not get it either: it would replace
 * pickListRowByKey's key listener and take the shortcut keys
 * with it.
 */
internal fun AlertDialog.cancelOnRightSoftkey(): AlertDialog {
    setOnKeyListener { dialog, keyCode, event ->
        // Left softkey/Menu and Call say where the menu and
        // voice live (chatKeysBehindDialog); volume keys walk
        // the controls like D-pad Up/Down (a long message body
        // keeps its own reading step while it holds focus;
        // this covers the buttons and fields around it).
        if (modifiedActivationKey(
                (dialog as AlertDialog).currentFocus, keyCode, event,
            )
        ) {
            true
        } else if (chatKeysBehindDialog(context, keyCode, event)) {
            true
        } else if (volumeFocusStep(
                (dialog as AlertDialog).currentFocus,
                getButton(DialogInterface.BUTTON_POSITIVE),
                keyCode, event,
            )
        ) {
            true
        } else if (buttonEndsStep(
                listOf(
                    DialogInterface.BUTTON_NEGATIVE,
                    DialogInterface.BUTTON_NEUTRAL,
                    DialogInterface.BUTTON_POSITIVE,
                ),
                keyCode, event,
            )
        ) {
            true
        } else if (event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 && event.isPlainKey &&
            (keyCode == KeyEvent.KEYCODE_SOFT_RIGHT ||
                keyCode == KeyEvent.KEYCODE_ESCAPE)
        ) {
            cancel()
            true
        } else {
            false
        }
    }
    return this
}

/**
 * Number keys for a dialog whose only controls are its buttons:
 * [buttons] are DialogInterface button ids in number order, so the
 * first answers 1, the second 2, and so on, matching the numbers
 * in their labels — the same habit the menu lists, Settings, the
 * WebView manager and the image dialog already teach. Focus starts
 * on the scrollable body in these dialogs, so without this every
 * action meant reading to the end, Down to the buttons, then
 * Left/Right to the right one. Pressing the number clicks that
 * button, running exactly its own listener and dismissal. The
 * right softkey and Escape still cancel, as
 * cancelOnRightSoftkey did; one
 * combined listener, since a second setOnKeyListener would
 * replace the first.
 *
 * Only for dialogs with no text field — there the number keys
 * must type — and never for a destructive question (clear,
 * sign out): those start focus on the safe button on purpose,
 * and a one-press number would walk straight past that. A page
 * JS confirm is the same case (the page may be asking about
 * deleting something), so it keeps Center on its buttons.
 *
 * [rightSoftkeyCancels] is false for the non-cancelable welcome
 * and offline dialogs: cancel() dismisses even a non-cancelable
 * dialog, which would slip past the welcome without marking it
 * shown and strand the offline dialog reference. There the
 * numbers work and the right softkey and Escape do nothing,
 * exactly as Back already behaves on those two.
 */
internal fun AlertDialog.buttonsByNumber(
    vararg buttons: Int,
    rightSoftkeyCancels: Boolean = true,
): AlertDialog {
    setOnKeyListener { dialog, keyCode, event ->
        val index = numberKeyIndex(keyCode) ?: -1
        when {
            // A modified Center, Enter or Space must not click
            // the focused button through the framework.
            modifiedActivationKey(
                (dialog as AlertDialog).currentFocus, keyCode, event,
            ) -> true
            // Left softkey/Menu and Call say where the menu and
            // voice live, before the one-press guard below so
            // the whole press is consumed.
            chatKeysBehindDialog(context, keyCode, event) -> true
            // Volume keys walk the buttons like D-pad Up/Down,
            // repeats counting, before the one-press guard below.
            volumeFocusStep(
                (dialog as AlertDialog).currentFocus,
                getButton(DialogInterface.BUTTON_POSITIVE),
                keyCode, event,
            ) -> true
            // Home/End land on the first/last numbered button
            // without pressing it, before the one-press guard.
            buttonEndsStep(buttons.toList(), keyCode, event) -> true
            event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 ->
                false
            (keyCode == KeyEvent.KEYCODE_SOFT_RIGHT ||
                keyCode == KeyEvent.KEYCODE_ESCAPE) &&
                rightSoftkeyCancels && event.isPlainKey -> {
                cancel()
                true
            }
            index in buttons.indices && event.isPlainKey -> {
                val button = getButton(buttons[index])
                if (button != null && button.isEnabled) {
                    button.performClick()
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }
    return this
}

/**
 * Long dialog text (keypad help, welcome) as a D-pad-scrollable view.
 * A plain setMessage body on a 480x800 keypad phone leaves the overflow
 * unreachable: focus sits on the OK button and there is no touch drag.
 * Here the scroll view itself takes focus, D-pad Up/Down reads through
 * the text, and Down past the last line hands focus to the positive
 * button (android.R.id.button1) so Center still dismisses. The scroll
 * bar stays visible so it is obvious there is more below. The side
 * volume keys read through it too, like they scroll the page, while
 * nothing is sounding; while voice or read-aloud plays they stay
 * volume keys (audioPlaying), so a long help opened over a reading
 * reply never traps the volume.
 *
 * A long text was still a line-by-line walk to anywhere but the
 * next line: D-pad Right now reads a screenful down and Left a
 * screenful back up, the screenful habit the menu lists teach,
 * and plain Home and End jump to the first and last line while
 * Page Up and Page Down move a screenful, as Settings, the lists
 * and the WebView picker learned. Plain keys only, modified ones
 * handed back; repeats count, so holding Right keeps reading.
 * Landing stays in the text — Down past the last line and the
 * numbered buttons remain the way to the buttons, so a screenful
 * press never decides anything.
 *
 * Down past the last line lands on [downFocusId], the positive
 * button unless the caller names the safe one: a question whose
 * positive side leaves or deletes (a page confirm, the
 * not-saved warning) must not hand Center to that side just
 * because its text was long enough to scroll, when the same
 * question with short text starts focus on Cancel or Stay here.
 */
internal fun scrollableDialogMessage(
    activity: Activity,
    text: CharSequence,
    downFocusId: Int = android.R.id.button1,
): ScrollView {
    val density = activity.resources.displayMetrics.density
    val sidePad = (24 * density).toInt()
    val topPad = (8 * density).toInt()
    val body = TextView(activity).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(sidePad, topPad, sidePad, topPad)
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }
    // Cap the height so a very long text cannot push the dialog buttons
    // off a 480x800 screen; the rest is reached by D-pad scrolling.
    val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.6f).toInt()
    return object : ScrollView(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val offered = View.MeasureSpec.getSize(heightMeasureSpec)
            val limit = if (offered > 0) minOf(offered, maxHeight) else maxHeight
            val capped = View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }.apply {
        addView(body)
        isFocusable = true
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        isVerticalScrollBarEnabled = true
        isScrollbarFadingEnabled = false
        nextFocusDownId = downFocusId
        // Volume keys mirror D-pad Up/Down while the text holds
        // focus (repeats count, so holding one keeps reading);
        // arrowScroll is the same step D-pad makes, including
        // handing focus onward at the end. At either edge the
        // press is still consumed, like a page scroll that has
        // nowhere to go, rather than suddenly changing a volume
        // nothing is using. Sounding audio hands them back.
        setOnKeyListener { view, keyCode, event ->
            val scroll = view as ScrollView
            val plain = !event.isCtrlPressed && !event.isAltPressed &&
                !event.isMetaPressed && !event.isShiftPressed
            val paging = plain && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                keyCode == KeyEvent.KEYCODE_MOVE_END ||
                keyCode == KeyEvent.KEYCODE_PAGE_UP ||
                keyCode == KeyEvent.KEYCODE_PAGE_DOWN)
            val direction = when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> View.FOCUS_DOWN
                else -> 0
            }
            when {
                // Modified Center, Enter or Space does not page
                // or press anything from the reading text.
                modifiedActivationKey(view, keyCode, event) -> true
                paging -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        // One screenful less a couple of lines of
                        // overlap, so the line reading stopped at
                        // is still on screen after the jump.
                        val page = (scroll.height - (48 * density).toInt())
                            .coerceAtLeast(1)
                        val furthest = (scroll.getChildAt(0)?.height ?: 0) -
                            scroll.height
                        val target = when (keyCode) {
                            KeyEvent.KEYCODE_MOVE_HOME -> 0
                            KeyEvent.KEYCODE_MOVE_END -> furthest
                            KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_PAGE_UP -> scroll.scrollY - page
                            else -> scroll.scrollY + page
                        }
                        scroll.scrollTo(0, target.coerceIn(0, maxOf(furthest, 0)))
                    }
                    true
                }
                direction == 0 -> false
                // A modified volume key is a chord, not a reading
                // step, exactly as the paging keys above.
                !plain -> false
                view.context.audioPlaying() -> false
                else -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scroll.arrowScroll(direction)
                    }
                    true
                }
            }
        }
    }
}

/** Same, for setItems dialogs: focus the list with the first row selected. */
internal fun AlertDialog.focusFirstListItem() = focusListItem(0)

/**
 * Same, landing on [index] instead of the top: a long keypad menu that
 * always restarts at row one makes repeat actions (zoom, zoom again;
 * undo, undo again) a full D-pad walk every time. The index is clamped
 * to the rows actually present, and setSelection scrolls the row into
 * view on a small screen.
 *
 * The list also wraps: D-pad Up on the first row lands on the last, and
 * (unless [wrapDown] is false) Down on the last row lands back on the
 * first. The menu lists run to fifteen rows at the top level and
 * fourteen in a group, so the bottom rows were a long walk from the
 * top and a dead end once reached; wrapping makes either end one
 * press from the other.
 * Callers whose dialog has buttons under the list pass wrapDown = false,
 * so Down past the last row still reaches those buttons instead of
 * wrapping away from them; Up still wraps, since nothing sits above
 * the list.
 *
 * Wrapping only helps the ends, though: a middle row was still a
 * one-by-one walk from either end, and Left/Right did nothing in a
 * list. So Right jumps a screenful of rows down and Left a screenful
 * back up (a screenful is however many rows are actually visible, so
 * it tracks the phone and the row height), clamping at the far end
 * instead of overshooting it. At the end itself they follow the wrap
 * rules above: Left on the first row wraps to the last, and Right on
 * the last row wraps to the first unless wrapDown is false, where it
 * is left unhandled so focus can still find the buttons below.
 *
 * Home and End land on the first and last row and Page Up / Page
 * Down move a screenful, the keys a keyboard list answers and
 * Settings learned last slice; the menu had no way to either end
 * but wrap or a screenful walk. Plain keys only, like Settings:
 * a modified Home or Page key is handed back. Page Down already
 * on the last row hands focus to the buttons under the list when
 * there are any (wrapDown false), as D-pad Down does; the other
 * three clamp at their end and stay in the list.
 *
 * The side volume keys walk the rows too, one row a press with
 * repeats counting, mirroring D-pad Up/Down and its wrap rules —
 * the menu is the longest list in the app and the volume keys are
 * the easiest keys on the phone to hold. While voice or read-aloud
 * is sounding they stay volume keys (audioPlaying), exactly as on
 * the page, so opening the menu over a reading reply to stop it
 * never traps the volume first.
 */
internal fun AlertDialog.focusListItem(index: Int, wrapDown: Boolean = true) {
    val list = listView ?: return
    list.setOnKeyListener { _, keyCode, event ->
        if (event.action != KeyEvent.ACTION_DOWN) {
            false
        } else {
            val count = list.adapter?.count ?: 0
            val selected = list.selectedItemPosition
            // Rows on screen right now; before first layout both
            // positions are -1, so fall back to a small screenful
            // rather than paging by zero and going nowhere.
            val page = (list.lastVisiblePosition - list.firstVisiblePosition + 1)
                .takeIf { it > 0 } ?: 8
            when {
                // A modified Center, Enter or Space must not pick
                // the selected row through the framework.
                modifiedActivationKey(list, keyCode, event) -> true
                // Volume keys first, before the small-list guard:
                // even a one-row list consumes them while nothing
                // is sounding, rather than changing a volume
                // nothing is using. Sounding audio hands them back.
                keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                    keyCode == KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (!event.isPlainKey) {
                        // A modified volume key is a chord, not a
                        // row step; handed back untouched.
                        false
                    } else if (list.context.audioPlaying()) {
                        false
                    } else {
                        if (count > 0 && selected in 0 until count) {
                            when {
                                keyCode == KeyEvent.KEYCODE_VOLUME_UP ->
                                    list.setSelection(
                                        if (selected == 0) count - 1 else selected - 1
                                    )
                                selected < count - 1 ->
                                    list.setSelection(selected + 1)
                                wrapDown -> list.setSelection(0)
                                // Buttons sit under this list, as with
                                // D-pad Down: hand focus onward to
                                // them instead of wrapping away.
                                else -> list.focusSearch(View.FOCUS_DOWN)
                                    ?.requestFocus()
                            }
                        }
                        true
                    }
                }
                // Home/End/Page, plain keys only; before the
                // small-list guard so even a one-row list answers
                // them itself instead of leaving the press to
                // whatever the list widget does with it.
                (keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                    keyCode == KeyEvent.KEYCODE_MOVE_END ||
                    keyCode == KeyEvent.KEYCODE_PAGE_UP ||
                    keyCode == KeyEvent.KEYCODE_PAGE_DOWN) &&
                    !event.isCtrlPressed && !event.isAltPressed &&
                    !event.isMetaPressed && !event.isShiftPressed -> {
                    if (count > 0 && selected in 0 until count) {
                        when (keyCode) {
                            KeyEvent.KEYCODE_MOVE_HOME ->
                                list.setSelection(0)
                            KeyEvent.KEYCODE_MOVE_END ->
                                list.setSelection(count - 1)
                            KeyEvent.KEYCODE_PAGE_UP ->
                                list.setSelection(maxOf(selected - page, 0))
                            // Page Down on the last row: buttons
                            // under the list get focus, as with
                            // D-pad Down; with none, stay put.
                            else -> if (selected == count - 1 && !wrapDown) {
                                list.focusSearch(View.FOCUS_DOWN)
                                    ?.requestFocus()
                            } else {
                                list.setSelection(
                                    minOf(selected + page, count - 1)
                                )
                            }
                        }
                    }
                    true
                }
                count <= 1 || selected !in 0 until count -> false
                // The wrap and screenful steps below answer plain
                // D-pad keys only, like Home and Page above: a
                // modified arrow is a keyboard chord (selection,
                // a macro), not a list jump, and is handed back.
                keyCode == KeyEvent.KEYCODE_DPAD_UP && selected == 0 &&
                    event.isPlainKey -> {
                    list.setSelection(count - 1)
                    true
                }
                wrapDown && keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                    selected == count - 1 && event.isPlainKey -> {
                    list.setSelection(0)
                    true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT &&
                    event.isPlainKey -> when {
                    selected < count - 1 -> {
                        list.setSelection(minOf(selected + page, count - 1))
                        true
                    }
                    wrapDown -> {
                        list.setSelection(0)
                        true
                    }
                    // Buttons sit under this list; leave the press
                    // unhandled so focus can still reach them.
                    else -> false
                }
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
                    event.isPlainKey -> {
                    list.setSelection(
                        if (selected == 0) count - 1 else maxOf(selected - page, 0)
                    )
                    true
                }
                else -> false
            }
        }
    }
    list.post {
        val count = list.adapter?.count ?: 0
        if (count == 0) return@post
        list.requestFocus()
        list.setSelection(index.coerceIn(0, count - 1))
    }
}

/**
 * Keypad shortcut for a list row, by the key printed in front of it:
 * rows one to nine carry their number, and the bottom row of the
 * keypad carries the next three — 0, *, # in keypad order. The menu
 * lists run past nine rows (fifteen at the top level, fourteen in a
 * group), so stopping at 9 left the rows just past the everyday ones
 * — the first groups, More/Continue last reply — a D-pad walk away
 * while three keys sat unused. Rows past the twelfth still walk,
 * wrap and page like before. Null past the twelfth row.
 */
internal fun listShortcutLabel(index: Int): String? = when (index) {
    in 0..8 -> "${index + 1}"
    9 -> "0"
    10 -> "*"
    11 -> "#"
    else -> null
}

/**
 * Zero-based index a number key names (1 is 0, 9 is 8), or null for
 * any other key. The main number row and a Bluetooth keyboard number
 * pad name the same numbers, so every numbered surface — dialog
 * buttons, list rows, Settings controls, the image dialog, the
 * WebView manager tabs — answers both; a number pad whose digits did
 * nothing while the printed numbers worked would read as a dead
 * keyboard. Zero is not here: where 0 means anything (the tenth list
 * row) the caller says so itself.
 */
internal fun numberKeyIndex(keyCode: Int): Int? = when (keyCode) {
    in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_1
    in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9 ->
        keyCode - KeyEvent.KEYCODE_NUMPAD_1
    else -> null
}

/** Row a keypad shortcut key picks, or null for any other key. */
internal fun listShortcutIndex(keyCode: Int): Int? =
    numberKeyIndex(keyCode) ?: when (keyCode) {
        // The bottom keypad row, and its number-pad twins where they
        // exist: number-pad 0 is the tenth row and number-pad * the
        // eleventh; # has no number-pad twin, so the twelfth row
        // stays a main-keyboard and phone-keypad pick.
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 9
        KeyEvent.KEYCODE_STAR, KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 10
        KeyEvent.KEYCODE_POUND -> 11
        else -> null
    }

/** List labels with their shortcut key in front, where a row has one. */
internal fun numberedListItems(labels: List<String>): Array<String> =
    labels.mapIndexed { index, label ->
        listShortcutLabel(index)?.let { key -> "$key. $label" } ?: label
    }.toTypedArray()

/**
 * Shortcut keys for a setItems dialog: pressing the key printed in
 * front of a row picks it at once (the menu had this for 1-9; page
 * history and saved pages, the other lists a keypad user walks, had
 * no shortcut at all). The right softkey cancels, since RIGHT is
 * Back on this phone and a dialog that only answers the hardware
 * Back key strands that habit. [pick] is the same action the list's
 * own click runs; the dialog dismisses first, like a click does.
 * Escape cancels too, mirroring the right softkey as it does on
 * the page — in a group that runs the same return-to-menu cancel
 * path, not a straight exit.
 */
internal fun AlertDialog.pickListRowByKey(count: Int, pick: (Int) -> Unit) {
    setOnKeyListener { _, keyCode, event ->
        val index = listShortcutIndex(keyCode)
        when {
            modifiedActivationKey(currentFocus, keyCode, event) -> true
            // Left softkey/Menu and Call say where the menu and
            // voice live; this list is already the menu, or a
            // list over it, so neither opens anything behind it.
            chatKeysBehindDialog(context, keyCode, event) -> true
            event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 && event.isPlainKey &&
                (keyCode == KeyEvent.KEYCODE_SOFT_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_ESCAPE) -> {
                // A cancel that throws (window already gone) must not
                // take the key press down with it.
                runCatching { cancel() }
                true
            }
            event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 && event.isPlainKey &&
                index != null && index < count -> {
                // Dismiss first, like a click does — but a dismiss
                // that throws must not swallow the pick itself.
                runCatching { dismiss() }
                pick(index)
                true
            }
            else -> false
        }
    }
}

/**
 * Page JS dialogs (alert/confirm/prompt). Without these overrides the page's
 * call simply never answers, which reads as a hang on a keypad phone. Each
 * dialog lands focus on its primary control — Cancel for a confirm, whose
 * page may be asking about deleting something; Back cancels the JS call.
 * A long page message gets the same D-pad-scrollable body as help/welcome
 * (focus on the text, Down past the end reaches the buttons, the safe one
 * first for a confirm); a short one keeps plain message + button focus.
 */
private fun String?.isLongDialogMessage(): Boolean {
    val text = this ?: return false
    return text.length > 280 || text.count { it == '\n' } > 5
}

/**
 * Showing a dialog can itself fail — the window token died between
 * the finishing check and show(), the theme resources would not
 * load. For a page question the page is blocked waiting for its
 * answer, so a throw there both closes the app and leaves the call
 * unanswered; null lets each caller answer the safe way instead
 * (cancel, stay, do not resend), exactly as Back would have. The
 * same guard serves the app's own dialogs (image actions, update
 * prompts, load failures): null lets them say so and stay alive
 * instead of closing on the press that opened them.
 */
internal fun MaterialAlertDialogBuilder.showOrNull(): AlertDialog? =
    try {
        show()
    } catch (t: Throwable) {
        null
    }

/** Answering must not throw either: a result answered twice, or one
 *  whose page is already gone, has nothing left to protect. */
private fun JsResult.cancelQuietly() {
    runCatching { cancel() }
}

private fun JsResult.confirmQuietly() {
    runCatching { confirm() }
}

internal fun showJsAlert(activity: Activity, message: String?, result: JsResult): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancelQuietly()
        return true
    }
    val scroll = if (message.isLongDialogMessage()) {
        scrollableDialogMessage(activity, message ?: "")
    } else {
        null
    }
    val builder = MaterialAlertDialogBuilder(activity)
        .setPositiveButton(R.string.dialog_ok_first) { _, _ -> result.confirmQuietly() }
        .setOnCancelListener { result.cancelQuietly() }
    if (scroll != null) builder.setView(scroll) else builder.setMessage(message ?: "")
    // 1 answers OK without reading to the end of a long alert;
    // right softkey still cancels, inside the same listener.
    val dialog = builder.showOrNull()?.buttonsByNumber(DialogInterface.BUTTON_POSITIVE)
        ?: run { result.cancelQuietly(); return true }
    if (scroll != null) scroll.post { scroll.requestFocus() } else dialog.focusPositiveButton()
    return true
}

internal fun showJsConfirm(activity: Activity, message: String?, result: JsResult): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancelQuietly()
        return true
    }
    // The page may be asking about deleting something, so Cancel
    // is the safe side: short text starts focus there, and Down
    // past long text lands there too. OK takes a deliberate move,
    // like the clear and sign-out questions.
    val scroll = if (message.isLongDialogMessage()) {
        scrollableDialogMessage(activity, message ?: "", android.R.id.button2)
    } else {
        null
    }
    val builder = MaterialAlertDialogBuilder(activity)
        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirmQuietly() }
        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancelQuietly() }
        .setOnCancelListener { result.cancelQuietly() }
    if (scroll != null) builder.setView(scroll) else builder.setMessage(message ?: "")
    val dialog = builder.showOrNull()?.cancelOnRightSoftkey()
        ?: run { result.cancelQuietly(); return true }
    if (scroll != null) scroll.post { scroll.requestFocus() } else dialog.focusNegativeButton()
    return true
}

/**
 * A page's before-unload question ("something here is not saved").
 * Neither chrome client answered it before, so the page's own
 * warning never reached the keypad: leaving could drop a draft
 * with no word, or the navigation could die silently. Confirm
 * leaves, cancel stays, and focus starts on Stay here — the safe
 * button — so a stray Center cannot throw the draft away. Back
 * and the right softkey stay too, through the cancel path.
 */
internal fun showJsBeforeUnload(activity: Activity, message: String?, result: JsResult): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancelQuietly()
        return true
    }
    val text = message?.takeIf { it.isNotBlank() }
        ?: activity.getString(R.string.before_unload_message)
    val scroll = if (text.isLongDialogMessage()) {
        // Down past the long warning lands on Stay here, the same
        // safe button short text starts on.
        scrollableDialogMessage(activity, text, android.R.id.button2)
    } else {
        null
    }
    val builder = MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.before_unload_title)
        .setPositiveButton(R.string.before_unload_leave) { _, _ -> result.confirmQuietly() }
        .setNegativeButton(R.string.before_unload_stay) { _, _ -> result.cancelQuietly() }
        .setOnCancelListener { result.cancelQuietly() }
    if (scroll != null) builder.setView(scroll) else builder.setMessage(text)
    // Cannot open: stay here, the safe answer, rather than leave
    // the page blocked or drop the draft by default.
    val dialog = builder.showOrNull()?.cancelOnRightSoftkey()
        ?: run { result.cancelQuietly(); return true }
    if (scroll != null) scroll.post { scroll.requestFocus() } else dialog.focusNegativeButton()
    return true
}

/**
 * Going Back or Forward to a page that was reached by submitting a
 * form. Neither view client answered it before, so the default
 * silently dropped the resubmission and the history step landed on
 * a page that never loaded. Resend repeats the submission (which
 * can repeat whatever it did — sending, signing in, paying), so
 * focus starts on the safe button and Back / the right softkey
 * answer the same way. Exactly one of the two messages is sent.
 */
internal fun showFormResubmission(
    activity: Activity,
    dontResend: Message,
    resend: Message,
) {
    var answered = false
    fun answer(message: Message) {
        if (!answered) {
            answered = true
            runCatching { message.sendToTarget() }
        }
    }
    if (activity.isFinishing || activity.isDestroyed) {
        answer(dontResend)
        return
    }
    val builder = MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.form_resubmit_title)
        .setMessage(R.string.form_resubmit_message)
        .setPositiveButton(R.string.form_resubmit_resend) { _, _ -> answer(resend) }
        .setNegativeButton(R.string.form_resubmit_dont) { _, _ -> answer(dontResend) }
        .setOnCancelListener { answer(dontResend) }
    // Cannot open: do not resend, the safe answer.
    val dialog = builder.showOrNull()?.cancelOnRightSoftkey()
        ?: run { answer(dontResend); return }
    dialog.focusNegativeButton()
}

internal fun showJsPrompt(
    activity: Activity,
    message: String?,
    defaultValue: String?,
    result: JsPromptResult,
): Boolean {
    if (activity.isFinishing || activity.isDestroyed) {
        result.cancelQuietly()
        return true
    }
    val input = EditText(activity).apply {
        id = View.generateViewId()
        setText(defaultValue ?: "")
        setSelection(text.length)
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_DONE
    }
    // Enter in the field answers the prompt, same as OK; the guard keeps
    // a double press from confirming the JS result twice.
    var answered = false
    fun confirmOnce() {
        if (!answered) {
            answered = true
            runCatching { result.confirm(input.text.toString()) }
        }
    }
    val builder = MaterialAlertDialogBuilder(activity)
        .setPositiveButton(android.R.string.ok) { _, _ -> confirmOnce() }
        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancelQuietly() }
        .setOnCancelListener { result.cancelQuietly() }
    if (message.isLongDialogMessage()) {
        // Scrollable message above the field: Up from the field reads it,
        // Down from the text returns to typing. Typing still starts focused.
        val scroll = scrollableDialogMessage(activity, message ?: "").apply {
            id = View.generateViewId()
            nextFocusDownId = input.id
        }
        input.nextFocusUpId = scroll.id
        val density = activity.resources.displayMetrics.density
        val sidePad = (24 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll)
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(sidePad, (8 * density).toInt(), sidePad, 0) },
            )
        }
        builder.setView(container)
    } else {
        builder.setMessage(message ?: "")
        builder.setView(input)
    }
    val dialog = builder.showOrNull()?.cancelOnRightSoftkey()
        ?: run { result.cancelQuietly(); return true }
    input.onEnterSubmit {
        confirmOnce()
        runCatching { dialog.dismiss() }
    }
    // Typing is the point of a prompt: focus the field, not the button.
    input.post { input.requestFocus() }
    return true
}
