package org.webgpt.app

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.DownloadManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.print.PrintManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import android.view.autofill.AutofillManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import android.widget.EditText
import android.widget.Toast
import androidx.webkit.WebViewCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * D-pad / softkey layer for keypad phones (Schok SC3218: no touchscreen,
 * no long-press). LEFT softkey (or Menu) opens the options menu, RIGHT
 * softkey (or Back) goes back, Up/Down scroll the page, Left/Right step a
 * visible highlight through the page's links, buttons and composer, and
 * Center activates the highlighted element. The Call key toggles voice:
 * it clicks the page's voice-mode / dictation control (or its end/stop
 * control when voice is already running).
 *
 * The highlight is a virtual cursor (a CSS class), not real DOM focus:
 * really focusing the composer while stepping would trap Left/Right in
 * caret movement with no way to step away. Center is what turns the
 * highlight into a real focus (composer) or a click (everything else).
 *
 * While the user is actually editing text (composer/input really focused),
 * D-pad and Center keys are handed back to the WebView untouched, so caret
 * movement and Enter keep their normal meaning. The editing check is a JS
 * round-trip, so a handed-back key lands a beat late; acceptable for v1.
 *
 * Every action targets the *visible* page: while a popup is on screen
 * (sign-in chain, share menu) that is the popup WebView, otherwise the main
 * one. Driving the hidden main page during sign-in would highlight and
 * click controls the user cannot see, and typing would never reach the
 * sign-in fields.
 */
internal class KeypadLayer(
    private val activity: MainActivity,
    private val imageActions: ImageActions,
) {

    /**
     * The visible page carrying find-in-page highlights, if any. While it
     * is set, # steps to the next match and * to the previous one (there
     * is no Ctrl+F on a keypad phone); both keys type normally again once
     * the highlights are cleared or the page they were on goes away.
     */
    private var findView: WebView? = null

    /**
     * String-resource id of the menu row picked last, so reopening the
     * menu lands on its group (and the group on the row) instead of
     * back at the top. Repeat actions (zoom in twice, undo twice,
     * Bottom then Top) otherwise cost a full D-pad walk every time.
     * Stored by row identity, not index: conditional rows (Clear find,
     * Stop loading, Reset text size) come and go, and toggle rows flip
     * their label, so an index would land on the wrong row.
     */
    private var lastMenuRow: Int = R.string.keypad_menu_composer

    /** @return true if the key was consumed. */
    fun handle(event: KeyEvent): Boolean {
        val code = event.keyCode
        // Full screen (video): the page is hidden behind the
        // custom view, so no key may drive it. Back, the right
        // softkey, Escape, Ctrl+W, Ctrl+F4 and F11 leave full screen; the volume
        // keys stay volume keys even while the video is paused;
        // every other borrowed key is swallowed until Back. Plain
        // W is only borrowed with Ctrl, so it is handed back here
        // like any other typing key.
        if (activity.isFullscreenShowing) {
            if (code == KeyEvent.KEYCODE_VOLUME_UP ||
                code == KeyEvent.KEYCODE_VOLUME_DOWN ||
                (code == KeyEvent.KEYCODE_W &&
                    (!event.isCtrlPressed || event.isAltPressed || event.isMetaPressed))
            ) {
                return false
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                (code == KeyEvent.KEYCODE_BACK ||
                    code == KeyEvent.KEYCODE_SOFT_RIGHT ||
                    code == KeyEvent.KEYCODE_ESCAPE ||
                    code == KeyEvent.KEYCODE_W ||
                    (code == KeyEvent.KEYCODE_F11 && !event.isCtrlPressed &&
                        !event.isAltPressed && !event.isMetaPressed) ||
                    (code == KeyEvent.KEYCODE_F4 && event.isCtrlPressed &&
                        !event.isAltPressed && !event.isMetaPressed))
            ) {
                activity.handleBackKey()
            }
            return code in HANDLED_KEYS
        }
        // Side volume keys scroll the page (a flip phone's easiest
        // long-read keys, and D-pad Up/Down are busy stepping the
        // highlight's neighbours in some layouts) — but only while
        // nothing is sounding. The moment voice or read-aloud plays,
        // they are volume keys again, handed back untouched. Dialogs
        // are separate windows and never reach here; the list and
        // long-text dialogs borrow the keys the same way in Ui.kt,
        // behind the same shared audioPlaying check.
        if ((code == KeyEvent.KEYCODE_VOLUME_UP ||
                code == KeyEvent.KEYCODE_VOLUME_DOWN) && activity.audioPlaying()
        ) {
            return false
        }
        if (code == KeyEvent.KEYCODE_POUND || code == KeyEvent.KEYCODE_STAR) {
            // Only borrow #/* while find highlights are up on the page the
            // user is looking at. A popup opening over the searched page,
            // or that page closing, hands the keys back to typing.
            val target = findView
            if (target == null || target.parent == null || target !== activeView()) {
                if (target != null) clearFind()
                return false
            }
        }
        // Alt+Left/Right/Home/D and Alt+Up/Down are the browser/chat
        // chords on a Bluetooth keyboard. Only plain Alt is borrowed:
        // with Ctrl, Meta or Shift also held the chord belongs to the
        // system, the page or text selection, so hand it back instead
        // of stepping the highlight or scrolling. The function keys
        // below likewise stay unborrowed under Alt/Meta.
        val altChord = event.isAltPressed && !event.isCtrlPressed &&
            !event.isMetaPressed && !event.isShiftPressed
        // Ctrl+F/G/L/K/E/R/T/N/W/B/D/H/J/O/P/S, Ctrl+comma/period/slash, Ctrl+Shift+Delete and Ctrl+plus/minus/0 are browser
        // shortcuts and Ctrl+A/C/V/X/Z/Y the editing ones on a
        // Bluetooth keyboard; the plain keys must still type, and
        // Ctrl+Alt/Meta combos belong to the system or the page, not
        // to this layer. Alt+D is the one Alt letter chord borrowed
        // (address, like Ctrl+L), so it passes this guard.
        if (code in CTRL_SHORTCUT_KEYS &&
            !(code == KeyEvent.KEYCODE_D && altChord) &&
            (!event.isCtrlPressed || event.isAltPressed || event.isMetaPressed)
        ) {
            return false
        }
        if (event.isAltPressed && !altChord &&
            (code == KeyEvent.KEYCODE_DPAD_LEFT ||
                code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_DPAD_UP ||
                code == KeyEvent.KEYCODE_DPAD_DOWN ||
                code == KeyEvent.KEYCODE_MOVE_HOME)
        ) {
            return false
        }
        if (code in FUNCTION_KEYS && (event.isAltPressed || event.isMetaPressed)) {
            return false
        }
        // Enter is borrowed bare (activate / newline while typing) and
        // with Ctrl alone (send the draft, below); Alt, Meta or Shift
        // held with it is a system or page chord (Shift+Enter is a
        // newline in chat boxes), handed back untouched instead of
        // activating whatever the highlight sits on or sending.
        // Center is borrowed bare only: a modified Center is a
        // keyboard chord, not the press that works the highlight.
        if ((code == KeyEvent.KEYCODE_ENTER ||
                code == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
            (event.isAltPressed || event.isMetaPressed ||
                event.isShiftPressed)
        ) {
            return false
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER &&
            (event.isCtrlPressed || event.isAltPressed ||
                event.isMetaPressed || event.isShiftPressed)
        ) {
            return false
        }
        // Tab and Page Up/Down are borrowed bare (step/scroll) and
        // with Ctrl alone (message jump, below); Alt or Meta held
        // with them is the system switcher or a page chord, handed
        // back untouched instead of stepping the highlight.
        if ((code == KeyEvent.KEYCODE_TAB ||
                code == KeyEvent.KEYCODE_PAGE_UP ||
                code == KeyEvent.KEYCODE_PAGE_DOWN) &&
            (event.isAltPressed || event.isMetaPressed)
        ) {
            return false
        }
        // Ctrl+Shift+Delete is the browser clear-data chord; here it
        // asks about clearing the page cache (see below), sign-in
        // untouched. Shift+Delete alone is the older editing chord
        // for cut, like Ctrl+X (see below), guards included. Every
        // other Delete combination belongs to the page — plain
        // forward-delete and Ctrl+Delete word-delete while typing
        // included — so hand those back untouched.
        if (code == KeyEvent.KEYCODE_FORWARD_DEL &&
            !(event.isShiftPressed &&
                !event.isAltPressed && !event.isMetaPressed)
        ) {
            return false
        }
        // The other older editing chords ride Insert: Ctrl+Insert
        // copies like Ctrl+C and Shift+Insert pastes like Ctrl+V
        // (see below). Plain Insert, Ctrl+Shift+Insert and any
        // Alt/Meta combination belong to the page or the system,
        // so hand those back untouched.
        if (code == KeyEvent.KEYCODE_INSERT &&
            (!(event.isCtrlPressed xor event.isShiftPressed) ||
                event.isAltPressed || event.isMetaPressed)
        ) {
            return false
        }
        if (code !in HANDLED_KEYS) return false
        // Consume the matching key-up so the WebView never sees half a press
        // (and Back does not also fire onBackPressed on release).
        if (event.action != KeyEvent.ACTION_DOWN) return true

        when (code) {
            KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_MENU -> {
                if (event.repeatCount == 0) showMenu()
            }
            KeyEvent.KEYCODE_SOFT_RIGHT, KeyEvent.KEYCODE_BACK -> {
                if (event.repeatCount == 0) handleBack()
            }
            KeyEvent.KEYCODE_CALL -> {
                if (event.repeatCount == 0) toggleVoice()
            }
            // Headset and media keys, for a wired or Bluetooth headset
            // (the Schok keypad has none of them): the headset button
            // is the Call key by another name, so it starts or ends
            // voice; next/previous track jump between chat messages
            // like the menu rows, and Channel Up/Down on a remote or
            // keyboard that carries them do the same; fast-forward/
            // rewind and skip-forward/skip-backward scroll the
            // visible page, repeats counting so holding one keeps
            // scrolling. Play/pause, stop and mute are deliberately
            // not borrowed — they stay the system's, so music or a
            // reading playing elsewhere keeps its own controls.
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (event.repeatCount == 0) toggleVoice()
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (event.repeatCount == 0) jumpMessage(next = true)
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (event.repeatCount == 0) jumpMessage(next = false)
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> eval("scrollPage(1)")
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> eval("scrollPage(-1)")
            // Plain Up/Down scroll (caret while typing); Alt+Up/Down
            // jump to the previous / next message, the chat-app
            // chord, explicit like Alt+Left so it acts while typing
            // too, repeat-guarded so holding it cannot skip a run
            // of messages. Guards and edge toasts are the menu
            // rows' (see jumpMessage).
            KeyEvent.KEYCODE_DPAD_UP ->
                if (altChord) {
                    if (event.repeatCount == 0) jumpMessage(next = false)
                } else {
                    unlessEditing(event) { eval("scrollPage(-1)") }
                }
            KeyEvent.KEYCODE_DPAD_DOWN ->
                if (altChord) {
                    if (event.repeatCount == 0) jumpMessage(next = true)
                } else {
                    unlessEditing(event) { eval("scrollPage(1)") }
                }
            // Volume keys scroll like D-pad Up/Down while nothing is
            // playing (see the guard in handle); repeats count, so
            // holding one keeps scrolling, and they scroll while
            // typing too — reading back over a long chat mid-draft
            // should not mean leaving the message box first.
            KeyEvent.KEYCODE_VOLUME_UP -> eval("scrollPage(-1)")
            KeyEvent.KEYCODE_VOLUME_DOWN -> eval("scrollPage(1)")
            // Plain Left/Right step the highlight (caret while typing);
            // Alt+Left/Right are history Back/Forward on the visible
            // page, explicit chords like Ctrl+R, so they act while
            // typing too. Alt+Left never exits the app — at the start
            // of history it says so (see backPage).
            KeyEvent.KEYCODE_DPAD_LEFT ->
                if (altChord) {
                    if (event.repeatCount == 0) backPage()
                } else {
                    unlessEditing(event) { eval("stepFocus(-1)") }
                }
            KeyEvent.KEYCODE_DPAD_RIGHT ->
                if (altChord) {
                    if (event.repeatCount == 0) forwardPage()
                } else {
                    unlessEditing(event) { eval("stepFocus(1)") }
                }
            // Keyboard mirror keys, for keypad phones and Bluetooth
            // keyboards that have them (the Schok keypad does not):
            // Tab steps the highlight like D-pad Right, Shift+Tab back
            // like Left, Page Up/Down scroll like D-pad Up/Down, and
            // Home/End jump to the page edges like the menu rows.
            // While typing they are handed to the page untouched, so
            // Tab still moves between sign-in fields. Dialogs are
            // separate windows and never reach this handler, so Tab
            // keeps its native button-to-button walk there.
            // Ctrl+Tab / Ctrl+Shift+Tab and Ctrl+Page Down / Up are
            // the browser tab-cycling chords; there are no tabs
            // here, so messages stand in for them and the chords
            // jump to the next / previous message like the menu
            // rows, guards included. Explicit chords, so they act
            // while typing too, repeat-guarded so holding one
            // cannot skip a run of messages.
            KeyEvent.KEYCODE_TAB ->
                if (event.isCtrlPressed) {
                    if (event.repeatCount == 0) {
                        jumpMessage(next = !event.isShiftPressed)
                    }
                } else {
                    unlessEditing(event) {
                        eval(if (event.isShiftPressed) "stepFocus(-1)" else "stepFocus(1)")
                    }
                }
            KeyEvent.KEYCODE_PAGE_UP ->
                if (event.isCtrlPressed) {
                    if (event.repeatCount == 0) jumpMessage(next = false)
                } else {
                    unlessEditing(event) { eval("scrollPage(-1)") }
                }
            KeyEvent.KEYCODE_PAGE_DOWN ->
                if (event.isCtrlPressed) {
                    if (event.repeatCount == 0) jumpMessage(next = true)
                } else {
                    unlessEditing(event) { eval("scrollPage(1)") }
                }
            // Home alone jumps to the top of the page; Alt+Home is the
            // browser home chord and runs the menu Home row, guards
            // included (popup refusal, already-home said out loud).
            KeyEvent.KEYCODE_MOVE_HOME ->
                if (event.repeatCount == 0) {
                    if (altChord) goHome()
                    else unlessEditing(event) { scrollToEdge(bottom = false) }
                }
            KeyEvent.KEYCODE_MOVE_END ->
                if (event.repeatCount == 0) unlessEditing(event) { scrollToEdge(bottom = true) }
            // Dedicated keys on phones that have them (the Schok keypad
            // has neither): Search is Find in page, Camera is Attach
            // file — the menu rows, without opening the menu first.
            // Both work while typing too; the dialog they open is the
            // point of the press.
            KeyEvent.KEYCODE_SEARCH -> {
                if (event.repeatCount == 0) findInPage()
            }
            KeyEvent.KEYCODE_CAMERA -> {
                if (event.repeatCount == 0) attachFile()
            }
            // A dedicated Settings key, on phones that have one, opens
            // Settings like the menu row; Ctrl+comma below is the same
            // on a Bluetooth keyboard, the standard settings chord.
            KeyEvent.KEYCODE_SETTINGS -> {
                if (event.repeatCount == 0) openSettings()
            }
            // The other dedicated keys some phones and keyboards carry
            // (the Schok keypad has none of them), each its menu row
            // without the menu and with its guards: Bookmark lists
            // Saved pages like Ctrl+B, Info shows the page address
            // like F12, Guide opens this keypad help like F1,
            // Explorer goes to the muse.ai home page like Alt+Home
            // (popup refusal included), and Envelope shares the page
            // on screen like the Share row. All work while typing
            // too; the dialog or sheet they open is the point.
            KeyEvent.KEYCODE_BOOKMARK -> {
                if (event.repeatCount == 0) showSavedPages()
            }
            KeyEvent.KEYCODE_INFO -> {
                if (event.repeatCount == 0) showPageAddress()
            }
            KeyEvent.KEYCODE_GUIDE -> {
                if (event.repeatCount == 0) showHelp()
            }
            KeyEvent.KEYCODE_EXPLORER -> {
                if (event.repeatCount == 0) goHome()
            }
            KeyEvent.KEYCODE_ENVELOPE -> {
                if (event.repeatCount == 0) {
                    activity.shareText(null, activeView()?.url ?: SiteConfig.HOME_URL)
                }
            }
            // Assist and Voice Assist keys, on phones and keyboards
            // that carry them, are the Call key by another name:
            // start or end voice, repeat-guarded, typing or not.
            // Dedicated Zoom In / Zoom Out keys zoom the visible
            // page like the menu rows and Ctrl+plus/minus; repeats
            // count, so holding one keeps zooming, and the limit
            // toast is zoomPage's.
            KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST -> {
                if (event.repeatCount == 0) toggleVoice()
            }
            KeyEvent.KEYCODE_ZOOM_IN -> zoomPage(inward = true)
            KeyEvent.KEYCODE_ZOOM_OUT -> zoomPage(inward = false)
            // Function keys on a Bluetooth keyboard, browser meanings:
            // F1 opens this keypad help, F2 edits the last message (the
            // standard edit key, the menu row with its guards), F3 steps the find highlights (Shift+F3 back; repeats
            // count, so holding it cycles matches) and opens Find
            // when no highlights are up on the visible page, F4
            // opens Go to address like Ctrl+L (Ctrl+F4 closes the
            // popup on screen, the browser close-tab chord, exactly
            // like Ctrl+W), F5 reloads the visible page like
            // Ctrl+R (Ctrl+F5 / Shift+F5 hard-reload, clearing the
            // cache first), and F6 jumps to the message box — the one
            // pane that matters here, where a browser would cycle
            // its panes. F7 is caret browsing in a browser, so here
            // it selects all the text in the box being typed in or
            // highlighted — the selection the menu row makes, ready
            // to copy or cut. F8 has no browser meaning, so it
            // reads the last reply aloud (again to stop), the menu
            // row without the menu. F9 is reader view in some
            // browsers, so here it steps the reading text larger
            // (Shift+F9 smaller, repeats count like zoom). F12 is
            // the developer-tools key in a browser; there are no
            // tools to open here, so it shows the page address —
            // the page information a keypad user can actually use.
            // F10 is the standard menu key, so it opens
            // the left-softkey menu for keyboards with no softkeys,
            // and F11 is the standard full-screen key: it hides or
            // shows the phone bars like the Page view menu row, and
            // leaves a full-screen video (handled above).
            KeyEvent.KEYCODE_F1 -> {
                if (event.repeatCount == 0) showHelp()
            }
            KeyEvent.KEYCODE_F2 -> {
                if (event.repeatCount == 0) editLastMessage()
            }
            KeyEvent.KEYCODE_F3 -> stepFind(event)
            KeyEvent.KEYCODE_F4 -> {
                if (event.repeatCount == 0) {
                    if (event.isCtrlPressed) closePopupChord() else goToAddress()
                }
            }
            KeyEvent.KEYCODE_F5 -> {
                if (event.repeatCount == 0) {
                    // Ctrl+F5 and Shift+F5 are the browser hard-reload
                    // chords: clear the cache first so a page stuck on
                    // an old version actually refetches its files.
                    if (event.isCtrlPressed || event.isShiftPressed) hardReload()
                    else activeView()?.reload()
                }
            }
            KeyEvent.KEYCODE_F6 -> {
                if (event.repeatCount == 0) focusComposer()
            }
            KeyEvent.KEYCODE_F7 -> {
                if (event.repeatCount == 0) selectAllText()
            }
            KeyEvent.KEYCODE_F8 -> {
                if (event.repeatCount == 0) readLastReply()
            }
            KeyEvent.KEYCODE_F9 -> adjustTextSize(larger = !event.isShiftPressed)
            KeyEvent.KEYCODE_F12 -> {
                if (event.repeatCount == 0) showPageAddress()
            }
            KeyEvent.KEYCODE_F10 -> {
                if (event.repeatCount == 0) showMenu()
            }
            KeyEvent.KEYCODE_F11 -> {
                if (event.repeatCount == 0) toggleImmersiveBars()
            }
            // Browser Ctrl shortcuts, same reasoning: find, find
            // next, address, reload, new chat. Ctrl+K and Ctrl+E are
            // the other browser address/search chords, so they open
            // Go to address exactly like Ctrl+L, guards included. Ctrl+G steps the find
            // highlights exactly like F3 (Shift for previous, repeats
            // count, opens Find when none are up on the visible
            // page); Ctrl+N is the other new-window chord and starts
            // a new chat like Ctrl+T. Reload acts on the visible
            // page like its menu row; new chat keeps the menu row's
            // popup guard.
            KeyEvent.KEYCODE_F -> {
                if (event.repeatCount == 0) findInPage()
            }
            KeyEvent.KEYCODE_G -> stepFind(event)
            KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_E -> {
                if (event.repeatCount == 0) goToAddress()
            }
            KeyEvent.KEYCODE_R -> {
                if (event.repeatCount == 0) {
                    // Ctrl+Shift+R is the other hard-reload chord.
                    if (event.isShiftPressed) hardReload()
                    else activeView()?.reload()
                }
            }
            KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_N -> {
                if (event.repeatCount == 0) newChat()
            }
            // Ctrl+W is the browser close-tab chord; here the only
            // closable page is a popup (sign-in and friends), so it
            // closes that and nothing else — never page history,
            // never the app itself, however often it is pressed.
            KeyEvent.KEYCODE_W -> {
                if (event.repeatCount == 0) closePopupChord()
            }
            KeyEvent.KEYCODE_B -> {
                if (event.repeatCount == 0) showSavedPages()
            }
            // The rest of the browser chords, each the menu row
            // without the menu and with its guards: Ctrl+D saves the
            // page (or removes it, like the row) while Alt+D opens
            // Go to address like Ctrl+L, Ctrl+H lists page
            // history, Ctrl+J opens downloads, Ctrl+O opens Attach
            // file (the browser open-file chord) while Ctrl+Shift+O
            // lists Saved pages (the browser bookmark-manager
            // chord) and Ctrl+B lists them too (the browser
            // bookmarks chord, Shift or not), Ctrl+P prints the
            // page or saves it as a PDF, and Ctrl+S saves this page
            // without the toggle: an already-saved page stays saved
            // and says so, since a save chord must never remove.
            // Ctrl+plus/minus zoom
            // the visible page like the menu rows — repeats count, so
            // holding the chord keeps zooming — and Ctrl+0 puts the
            // remembered text size back to normal, the one size this
            // app keeps across restarts.
            KeyEvent.KEYCODE_D -> {
                if (event.repeatCount == 0) {
                    if (altChord) goToAddress() else toggleSavedPage()
                }
            }
            KeyEvent.KEYCODE_H -> {
                if (event.repeatCount == 0) showHistory()
            }
            KeyEvent.KEYCODE_J -> {
                if (event.repeatCount == 0) openDownloads()
            }
            KeyEvent.KEYCODE_O -> {
                if (event.repeatCount == 0) {
                    if (event.isShiftPressed) showSavedPages() else attachFile()
                }
            }
            KeyEvent.KEYCODE_P -> {
                if (event.repeatCount == 0) printPage()
            }
            KeyEvent.KEYCODE_S -> {
                if (event.repeatCount == 0) toggleSavedPage(removeIfSaved = false)
            }
            // Ctrl+comma is the standard settings chord; plain comma
            // still types (the Ctrl-shortcut guard hands it back).
            KeyEvent.KEYCODE_COMMA -> {
                if (event.repeatCount == 0) openSettings()
            }
            // Ctrl+period stops a reply being written and Ctrl+slash
            // opens this help, the chords chat and mail apps use for
            // stop and shortcut help; plain period and slash still
            // type (the Ctrl-shortcut guard hands them back), and
            // both run the menu rows with their guards.
            KeyEvent.KEYCODE_PERIOD -> {
                if (event.repeatCount == 0) stopResponse()
            }
            KeyEvent.KEYCODE_SLASH -> {
                if (event.repeatCount == 0) showHelp()
            }
            // Ctrl+Shift+Delete (the only Delete chord borrowed, see
            // the guard above) runs the Clear page cache menu row:
            // it asks first and starts on Keep cache, and clearing
            // never signs out — the browser chord without the
            // browser's sign-in loss.
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                if (event.repeatCount == 0) {
                    // Ctrl+Shift+Delete asks about clearing the
                    // cache; Shift+Delete alone cuts, like Ctrl+X.
                    if (event.isCtrlPressed) clearPageCache()
                    else cutText()
                }
            }
            KeyEvent.KEYCODE_INSERT -> {
                if (event.repeatCount == 0) {
                    // Ctrl+Insert copies, Shift+Insert pastes —
                    // the same actions and guards as Ctrl+C/Ctrl+V.
                    if (event.isCtrlPressed) copyHighlighted()
                    else pasteFromClipboard()
                }
            }
            KeyEvent.KEYCODE_EQUALS,
            KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_NUMPAD_ADD -> zoomPage(inward = true)
            KeyEvent.KEYCODE_MINUS,
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> zoomPage(inward = false)
            KeyEvent.KEYCODE_0,
            KeyEvent.KEYCODE_NUMPAD_0 -> {
                if (event.repeatCount == 0) resetTextSize()
            }
            // Editing Ctrl shortcuts, the menu rows without the menu:
            // select all, copy, paste, cut, undo and redo (Ctrl+Y and
            // Ctrl+Shift+Z both redo, as keyboards differ). They run
            // the same functions as the menu, so the guards travel
            // with them — cut and undo still act only on the box being
            // typed in or highlighted, and a password is never cut.
            // The Schok keypad has no Ctrl key; this is for Bluetooth
            // keyboards, where the WebView alone does not reliably
            // answer these chords.
            KeyEvent.KEYCODE_A -> {
                if (event.repeatCount == 0) selectAllText()
            }
            KeyEvent.KEYCODE_C -> {
                if (event.repeatCount == 0) copyHighlighted()
            }
            KeyEvent.KEYCODE_V -> {
                if (event.repeatCount == 0) pasteFromClipboard()
            }
            KeyEvent.KEYCODE_X -> {
                if (event.repeatCount == 0) cutText()
            }
            KeyEvent.KEYCODE_Z -> {
                if (event.repeatCount == 0) editHistory(redo = event.isShiftPressed)
            }
            KeyEvent.KEYCODE_Y -> {
                if (event.repeatCount == 0) editHistory(redo = true)
            }
            // Escape mirrors the right softkey exactly: close a popup,
            // leave the message box while typing, else go back.
            KeyEvent.KEYCODE_ESCAPE -> {
                if (event.repeatCount == 0) handleBack()
            }
            KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (event.repeatCount == 0) unlessEditing(event) { activate() }
            }
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    // Ctrl+Enter sends the draft from the keyboard,
                    // typing or not — the menu Send row without the
                    // menu, same guards (empty/disabled/no send
                    // button all said aloud, nothing guessed).
                    // Plain Enter keeps its meanings: newline while
                    // typing, activate the highlight otherwise.
                    // Holding the chord must not resend, hence the
                    // repeat guard above.
                    if (event.isCtrlPressed) sendMessage()
                    else unlessEditing(event) { activate() }
                }
            }
            // Find stepping borrows #/* only while highlights are up (see
            // the guard above); while typing they stay literal characters.
            KeyEvent.KEYCODE_POUND ->
                if (event.repeatCount == 0) unlessEditing(event) { findView?.findNext(true) }
            KeyEvent.KEYCODE_STAR ->
                if (event.repeatCount == 0) unlessEditing(event) { findView?.findNext(false) }
        }
        return true
    }

    /**
     * F3 / Ctrl+G: step to the next find match (Shift: previous) while
     * highlights are up on the visible page, repeats counting so
     * holding the key cycles matches; with none up, open Find instead
     * (once, not on repeats) and drop any stale highlights left on a
     * page that is no longer visible.
     */
    private fun stepFind(event: KeyEvent) {
        val target = findView
        if (target != null && target.parent != null && target === activeView()) {
            target.findNext(!event.isShiftPressed)
        } else if (event.repeatCount == 0) {
            if (target != null) clearFind()
            findInPage()
        }
    }

    /** The WebView the user is looking at: top popup if one is up, else main. */
    private fun activeView() = activity.popups.topPopup() ?: activity.webViewOrNull

    /**
     * Runs [action] unless a text field is really focused, in which case the
     * original key event is re-dispatched to the WebView for caret/Enter
     * handling.
     */
    private fun unlessEditing(event: KeyEvent, action: () -> Unit) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.isEditing();") { value ->
            if (value == "true") {
                webView.dispatchKeyEvent(event)
            } else {
                action()
            }
        }
    }

    /**
     * RIGHT softkey / Back, in order: close an open popup (sign-in chain),
     * else leave the message box if typing (so Back never exits the app
     * from inside the composer), else normal back/history/exit.
     */
    private fun handleBack() {
        if (activity.popups.hasOpenPopup()) {
            activity.handleBackKey()
            return
        }
        val webView = activeView() ?: run {
            activity.handleBackKey()
            return
        }
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.isEditing();") { value ->
            if (value == "true") {
                doneTyping(announce = true)
            } else {
                activity.handleBackKey()
            }
        }
    }

    /** Leaves the message box: blur the editable, keep its highlight, drop the IME. */
    private fun doneTyping(announce: Boolean) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.blurEditing();") { value ->
            hideKeyboard()
            if (announce) {
                toast(
                    activity.getString(
                        if (value == "true") R.string.keypad_done_typing
                        else R.string.keypad_not_typing
                    )
                )
            }
        }
    }

    private fun eval(call: String) {
        activeView()?.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt." + call + ";", null)
    }

    /** Center: click the highlighted element, or focus the composer if none. */
    private fun activate() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.activate();") { value ->
            val result = parseJsString(value)
            when {
                result == "editable" -> {
                    // Typing takes #/* back as literal characters.
                    clearFind()
                    showKeyboard()
                }
                // Center on a highlighted image opens share/save — the
                // keypad replacement for long-press.
                result != null && result.startsWith("image:") ->
                    imageActions.showDialog(result.removePrefix("image:"))
                // Center cycles a dropdown / steps a slider (no touch
                // dropdown to drive); say what it landed on.
                result != null && result.startsWith("select:") ->
                    toast(activity.getString(R.string.keypad_selected, result.removePrefix("select:")))
                result != null && result.startsWith("range:") ->
                    toast(activity.getString(R.string.keypad_selected, result.removePrefix("range:")))
                // Center on a highlighted player plays or pauses it;
                // say which, and say so when it would not play.
                result == "media:playing" ->
                    toast(activity.getString(R.string.keypad_media_playing))
                result == "media:paused" ->
                    toast(activity.getString(R.string.keypad_media_paused))
                result == "media:failed" ->
                    toast(activity.getString(R.string.keypad_media_failed))
            }
        }
    }

    /**
     * Menu Play/pause player: Center plays or pauses a highlighted
     * player, but a player that is playing off-highlight (started
     * before the highlight walked away, or by the page itself) had
     * no keypad way to stop it short of hunting it down first. The
     * helper acts on the highlighted player, else the one playing,
     * else the first real player, and answers with the state it
     * landed in so the toast never claims playback the player
     * refused.
     */
    private fun mediaPlayPause() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaPlayPause();"
        ) { value ->
            when (parseJsString(value)) {
                "media:playing" ->
                    toast(activity.getString(R.string.keypad_media_playing_menu))
                "media:paused" ->
                    toast(activity.getString(R.string.keypad_media_paused_menu))
                "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                else ->
                    toast(activity.getString(R.string.keypad_media_failed))
            }
        }
    }

    /**
     * Menu Back/Forward 10 seconds: Center can play or pause a
     * highlighted player, but its seek bar is a touch target, so
     * missing a sentence meant starting over. The helper seeks the
     * highlighted player, else the one playing, else the first real
     * player on the visible page, and answers with where it landed
     * so the toast can name the position instead of leaving the
     * press unconfirmed. A live stream has no total to name.
     */
    private fun mediaSeek(forward: Boolean) {
        val webView = activeView() ?: return
        val dir = if (forward) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaSeek(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val parts = result.split(":")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:unready" ->
                    toast(activity.getString(R.string.keypad_media_unready))
                result == "media:seek-failed" ->
                    toast(activity.getString(R.string.keypad_media_seek_failed))
                parts.size == 4 && parts[0] == "media" && parts[1] == "edge" ->
                    toast(
                        activity.getString(
                            if (parts[2] == "start") {
                                R.string.keypad_media_at_start
                            } else {
                                R.string.keypad_media_at_end
                            },
                            formatMediaTime(parts[3].toLongOrNull() ?: 0L),
                        )
                    )
                parts.size == 4 && parts[0] == "media" && parts[1] == "at" -> {
                    val position = formatMediaTime(parts[2].toLongOrNull() ?: 0L)
                    val total = parts[3].toLongOrNull()
                    toast(
                        if (total == null) {
                            activity.getString(R.string.keypad_media_position_live, position)
                        } else {
                            activity.getString(
                                R.string.keypad_media_position,
                                position,
                                formatMediaTime(total),
                            )
                        }
                    )
                }
                else ->
                    toast(activity.getString(R.string.keypad_media_seek_failed))
            }
        }
    }

    /**
     * Menu Mute/unmute player, Player volume and Player speed:
     * the controls a player's own chrome hides behind touch. Same
     * target choice as the seek rows (highlighted, else playing,
     * else first real player); the helper answers with the state
     * it actually landed in, so the toast never claims a mute or
     * a speed the player refused.
     */
    private fun mediaMute() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaMute();"
        ) { value ->
            when (parseJsString(value)) {
                "media:muted" ->
                    toast(activity.getString(R.string.keypad_media_muted))
                "media:unmuted" ->
                    toast(activity.getString(R.string.keypad_media_unmuted))
                "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player volume up/down: mute alone is all-or-nothing,
     * and the level slider is a touch target. Ten percent a press,
     * same target choice as the other player rows; a volume press
     * on a muted player unmutes it, volume down to nothing silences it,
     * and either end says so instead of pressing into the wall.
     * The helper answers with the level actually landed on.
     */
    private fun mediaVolume(up: Boolean) {
        val webView = activeView() ?: return
        val dir = if (up) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaVolume(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val level = result.removePrefix("media:volume:")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:volume-edge:max" ->
                    toast(activity.getString(R.string.keypad_media_volume_max))
                result == "media:volume-edge:min" ->
                    toast(activity.getString(R.string.keypad_media_volume_min))
                result == "media:volume:0" ->
                    toast(activity.getString(R.string.keypad_media_volume_silent))
                result.startsWith("media:volume:") && level.isNotEmpty() ->
                    toast(activity.getString(R.string.keypad_media_volume, level))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    private fun mediaSpeed() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaSpeed();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val rate = result.removePrefix("media:speed:")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result.startsWith("media:speed:") && rate.isNotEmpty() ->
                    toast(activity.getString(R.string.keypad_media_speed, rate))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Restart player: back to the start and playing, without
     * stepping the seek row back ten seconds at a time. Same target
     * choice as the other player rows; the helper answers with the
     * position it actually landed on (a live stream restarts at the
     * start of the window it holds, not at zero).
     */
    private fun mediaRestart() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaRestart();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val parts = result.split(":")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:unready" ->
                    toast(activity.getString(R.string.keypad_media_unready))
                result == "media:seek-failed" ->
                    toast(activity.getString(R.string.keypad_media_seek_failed))
                result == "media:failed" ->
                    toast(activity.getString(R.string.keypad_media_failed))
                parts.size == 4 && parts[0] == "media" &&
                    parts[1] == "restarted" -> {
                    val at = parts[2].toLongOrNull()
                    val total = parts[3].toLongOrNull()
                    if (at == null) {
                        toast(activity.getString(R.string.keypad_media_seek_failed))
                    } else if (total == null) {
                        toast(
                            activity.getString(
                                R.string.keypad_media_restarted_live,
                                formatMediaTime(at),
                            )
                        )
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_media_restarted,
                                formatMediaTime(at),
                                formatMediaTime(total),
                            )
                        )
                    }
                }
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Loop player on/off: hearing a clip again and again
     * without reaching for it at the end. Same target choice as
     * the other player rows; the helper answers with the state
     * it actually landed in.
     */
    private fun mediaLoop() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaLoop();"
        ) { value ->
            when (parseJsString(value)) {
                "media:loop-on" ->
                    toast(activity.getString(R.string.keypad_media_loop_on))
                "media:loop-off" ->
                    toast(activity.getString(R.string.keypad_media_loop_off))
                "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player captions: the CC button is a touch target like
     * the rest of a player's chrome, and on a small screen with
     * the sound down captions are how a clip stays followable.
     * Each press steps off, then through the caption/subtitle
     * tracks the player actually carries, then off again; the
     * helper answers with the track it landed on (or that the
     * player carries none), so the toast never claims captions
     * the player refused or does not have.
     */
    private fun mediaCaptions() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaCaptions();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val label = result.removePrefix("media:captions-on:")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:no-captions" ->
                    toast(activity.getString(R.string.keypad_media_no_captions))
                result == "media:captions-off" ->
                    toast(activity.getString(R.string.keypad_media_captions_off))
                result.startsWith("media:captions-on:") && label.isNotEmpty() ->
                    toast(activity.getString(R.string.keypad_media_captions_on, label))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player full screen: a video's own full-screen button is a
     * touch target, and on this screen a clip at page size wastes
     * most of the glass. Same target choice as the other player
     * rows, but only a video has a picture to fill the screen, so
     * a sound player says so. Full screen is the page's to grant:
     * the helper answers asked, not done, the native full-screen
     * view confirms itself when it actually shows, and a refusal
     * the page reports a beat later is toasted instead of leaving
     * the press hanging. The right softkey leaves full screen
     * (see handle).
     */
    private fun mediaFullscreen() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaFullscreen();"
        ) { value ->
            when (parseJsString(value)) {
                "media:fullscreen-asked" -> {
                    toast(activity.getString(R.string.keypad_media_fullscreen_asked))
                    webView.postDelayed({
                        webView.evaluateJavascript(
                            "window.__flipgpt ? " +
                                "window.__flipgpt.mediaFullscreenState() : '';"
                        ) { state ->
                            if (parseJsString(state) == "refused") {
                                toast(
                                    activity.getString(
                                        R.string.keypad_media_fullscreen_refused
                                    )
                                )
                            }
                        }
                    }, 900L)
                }
                "media:fullscreen-off" ->
                    toast(activity.getString(R.string.keypad_media_fullscreen_off))
                "media:no-picture" ->
                    toast(activity.getString(R.string.keypad_media_no_picture))
                "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player position: a player's own time readout is a touch
     * chrome detail, and on this screen it is often too small to
     * read even when shown. Same target choice as the other player
     * rows; the helper only looks, never moves the player, and
     * answers with the state, position and total it found (a live
     * stream has no total, so no time left is claimed for it).
     */
    private fun mediaPosition() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaPosition();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val parts = result.split(":")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:unready" ->
                    toast(activity.getString(R.string.keypad_media_unready))
                parts.size == 5 && parts[0] == "media" &&
                    parts[1] == "position" -> {
                    val at = parts[2].toLongOrNull()
                    val total = parts[3].toLongOrNull()
                    val state = activity.getString(
                        when (parts[4]) {
                            "playing" -> R.string.keypad_media_state_playing
                            "ended" -> R.string.keypad_media_state_ended
                            else -> R.string.keypad_media_state_paused
                        }
                    )
                    if (at == null) {
                        toast(activity.getString(R.string.keypad_media_unready))
                    } else if (total == null) {
                        toast(
                            activity.getString(
                                R.string.keypad_media_position_detail_live,
                                state,
                                formatMediaTime(at),
                            )
                        )
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_media_position_detail,
                                state,
                                formatMediaTime(at),
                                formatMediaTime(total),
                                formatMediaTime((total - at).coerceAtLeast(0L)),
                            )
                        )
                    }
                }
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player next/previous chapter: a long recording's chapter
     * list is behind its touch chrome, and stepping ten seconds at
     * a time is no way to reach the next section or get back to the
     * last one. Same target choice as the other player rows; the
     * helper reads the chapter track the player carries (captions
     * deliberately skip that kind) and jumps to the chapter start
     * asked for. Previous first restarts the chapter being heard
     * when it is well under way, the way players usually mean it,
     * and only steps to the chapter before from near a start. The
     * answer names the chapter landed on, so a player with no
     * chapters, or already at the end asked for, says so instead
     * of claiming a jump that never happened.
     */
    private fun mediaChapter(previous: Boolean) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaChapterStep($previous);"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val parts = result.split(":", limit = 4)
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:no-chapters" ->
                    toast(activity.getString(R.string.keypad_media_no_chapters))
                result == "media:last-chapter" ->
                    toast(activity.getString(R.string.keypad_media_last_chapter))
                result == "media:first-chapter" ->
                    toast(activity.getString(R.string.keypad_media_first_chapter))
                result == "media:unready" ->
                    toast(activity.getString(R.string.keypad_media_unready))
                result == "media:seek-failed" ->
                    toast(activity.getString(R.string.keypad_media_seek_failed))
                parts.size == 4 && parts[0] == "media" &&
                    parts[1] == "chapter" -> {
                    val at = parts[2].toLongOrNull()
                    val title = parts[3].trim()
                    if (at == null || title.isEmpty()) {
                        toast(
                            activity.getString(
                                R.string.keypad_media_control_failed
                            )
                        )
                    } else {
                        toast(
                            activity.getString(
                                if (previous) {
                                    R.string.keypad_media_chapter_prev
                                } else {
                                    R.string.keypad_media_chapter
                                },
                                title,
                                formatMediaTime(at),
                            )
                        )
                    }
                }
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /**
     * Menu Player go to end: Restart's opposite, and on a live
     * stream the catch-up press that takes a paused or fallen-behind
     * player back to the live edge. Same target choice as the other
     * player rows; the helper answers with where it landed, says so
     * when the player is already there, and names a live player
     * that does not report where its end is instead of guessing.
     */
    private fun mediaGoToEnd() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.mediaGoToEnd();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            val parts = result.split(":")
            when {
                result == "media:none" ->
                    toast(activity.getString(R.string.keypad_media_none))
                result == "media:unready" ->
                    toast(activity.getString(R.string.keypad_media_unready))
                result == "media:no-end" ->
                    toast(activity.getString(R.string.keypad_media_no_end))
                result == "media:seek-failed" ->
                    toast(activity.getString(R.string.keypad_media_seek_failed))
                result == "media:failed" ->
                    toast(activity.getString(R.string.keypad_media_failed))
                parts.size == 3 && parts[0] == "media" &&
                    parts[1] == "already-end" -> {
                    val at = parts[2].toLongOrNull()
                    if (at == null) {
                        toast(activity.getString(R.string.keypad_media_control_failed))
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_media_at_end,
                                formatMediaTime(at),
                            )
                        )
                    }
                }
                parts.size == 4 && parts[0] == "media" &&
                    parts[1] == "went-end" -> {
                    val at = parts[2].toLongOrNull()
                    val total = parts[3].toLongOrNull()
                    if (at == null) {
                        toast(activity.getString(R.string.keypad_media_seek_failed))
                    } else if (total == null) {
                        toast(
                            activity.getString(
                                R.string.keypad_media_went_end_live,
                                formatMediaTime(at),
                            )
                        )
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_media_went_end,
                                formatMediaTime(at),
                                formatMediaTime(total),
                            )
                        )
                    }
                }
                else ->
                    toast(activity.getString(R.string.keypad_media_control_failed))
            }
        }
    }

    /** Seconds as m:ss, or h:mm:ss past an hour, for player toasts. */
    private fun formatMediaTime(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hours = safe / 3600
        val minutes = (safe % 3600) / 60
        val rest = safe % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, rest)
        } else {
            "%d:%02d".format(minutes, rest)
        }
    }

    /** Call key: start voice/dictation, or end it if already running. */
    private fun toggleVoice() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.toggleVoice();") { value ->
            when (parseJsString(value)) {
                "started" -> toast(activity.getString(R.string.keypad_voice_started))
                "stopped" -> toast(activity.getString(R.string.keypad_voice_stopped))
                else -> toast(activity.getString(R.string.keypad_voice_none))
            }
        }
    }

    /**
     * New chat navigates the main page; while a popup (sign-in) is up
     * that page is hidden, so say so instead of navigating behind the
     * user's back. Shared by the menu row and Ctrl+T.
     */
    private fun newChat() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
        } else {
            eval("newChat()")
        }
    }

    /**
     * Ctrl+W: close the popup on screen (a sign-in page, say) and
     * hand the keys back to the main page behind it. With no popup
     * up there is nothing to close, and the chord says so instead
     * of falling through to history or exiting — Back and
     * Alt+Left already own those meanings. Find highlights on the
     * closing popup die with it, so # and * type again at once.
     */
    private fun closePopupChord() {
        val top = activity.popups.topPopup()
        if (top == null) {
            toast(activity.getString(R.string.keypad_nothing_to_close))
            return
        }
        if (findView === top) clearFind()
        activity.popups.closeTop()
    }

    private fun focusComposer() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.focusComposer();") { value ->
            if (value == "true") {
                clearFind()
                showKeyboard()
            } else {
                toast(activity.getString(R.string.keypad_no_composer))
            }
        }
    }

    /**
     * Menu Send message: click the page's own send control for the draft
     * in the message box. The helper refuses an empty draft, a disabled
     * send control, and any button it cannot positively name as send —
     * a wrong guess here could fire some other action with the draft.
     */
    private fun sendMessage() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.sendMessage();") { value ->
            when (parseJsString(value)) {
                "sent" -> {
                    // The reply is what comes next; drop the keyboard so
                    // it is not covering the chat while it arrives.
                    hideKeyboard()
                    toast(activity.getString(R.string.keypad_send_sending))
                }
                "empty" -> toast(activity.getString(R.string.keypad_send_empty))
                "disabled" -> toast(activity.getString(R.string.keypad_send_disabled))
                "nobtn" -> toast(activity.getString(R.string.keypad_send_none))
                else -> toast(activity.getString(R.string.keypad_no_composer))
            }
        }
    }

    /**
     * Menu Attach file: click the page's own attach control beside the
     * message box, so adding a photo or file does not mean stepping the
     * highlight onto a small icon button first. The helper only clicks
     * a control positively named as attach/upload (or a bare Add/+ right
     * beside the box); a remove-attachment or add-elsewhere button must
     * never fire. What opens next — the phone's file picker, or the
     * page's own add menu — is driven with the D-pad either way.
     */
    private fun attachFile() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.attachFile();") { value ->
            when (parseJsString(value)) {
                "opened" -> toast(activity.getString(R.string.keypad_attach_opening))
                "disabled" -> toast(activity.getString(R.string.keypad_attach_disabled))
                "nobtn" -> toast(activity.getString(R.string.keypad_attach_none))
                else -> toast(activity.getString(R.string.keypad_no_composer))
            }
        }
    }

    /**
     * Menu Stop response: click the page's own stop control while a
     * reply is being written, so halting it does not mean stepping the
     * highlight through the streaming text onto a small square button.
     * The helper only clicks a control positively named as stopping
     * the reply (a bare Stop counts only right beside the message
     * box); stop-recording, stop-voice and stop-loading controls must
     * never fire from here. With no such control, nothing is being
     * written and the menu says so instead of guessing.
     */
    private fun stopResponse() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.stopResponse();") { value ->
            when (parseJsString(value)) {
                "stopped" -> toast(activity.getString(R.string.keypad_stop_stopping))
                "disabled" -> toast(activity.getString(R.string.keypad_stop_disabled))
                else -> toast(activity.getString(R.string.keypad_stop_none))
            }
        }
    }

    /**
     * Menu Regenerate response: click the page's own regenerate/retry
     * control for the latest reply, so redoing a bad or failed answer
     * does not mean stepping the highlight back through it onto a small
     * circular-arrow button. The helper only clicks a control
     * positively named as regenerating the reply (a bare Retry/Try
     * again counts only right beside the message box, where a failed
     * reply puts it); regenerate-password/token and retry-sign-in,
     * upload or loading controls must never fire from here.
     */
    private fun regenerateResponse() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.regenerateResponse();") { value ->
            when (parseJsString(value)) {
                "started" -> toast(activity.getString(R.string.keypad_regen_started))
                "disabled" -> toast(activity.getString(R.string.keypad_regen_disabled))
                else -> toast(activity.getString(R.string.keypad_regen_none))
            }
        }
    }

    /**
     * Menu Edit last message: click the page's own edit control for the
     * most recent message sent, so fixing a typo does not mean stepping
     * the highlight back through the chat onto a small pencil button.
     * The helper only clicks a control positively named as editing the
     * message (a bare Edit counts only near the message box, where the
     * latest sent message sits); edit-profile, edit-settings and
     * edit-name controls must never fire from here. What opens next is
     * the page's own edit box, driven with the D-pad either way.
     */
    private fun editLastMessage() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.editLastMessage();") { value ->
            when (parseJsString(value)) {
                "editing" -> toast(activity.getString(R.string.keypad_edit_opening))
                "disabled" -> toast(activity.getString(R.string.keypad_edit_disabled))
                else -> toast(activity.getString(R.string.keypad_edit_none))
            }
        }
    }

    /**
     * Menu Copy last reply: click the page's own copy control for the
     * latest reply, so carrying it elsewhere does not mean stepping
     * the highlight back through the chat onto a small copy button —
     * and Copy highlighted only ever takes a label, never the reply
     * text. The helper only clicks a control positively named as
     * copying the reply (a bare Copy counts only near the message
     * box, where the latest reply sits); copy-code, copy-link and
     * copy-email controls must never fire from here.
     */
    private fun copyLastReply() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.copyLastReply();") { value ->
            when (parseJsString(value)) {
                "copied" -> toast(activity.getString(R.string.keypad_copy_reply_done))
                "disabled" -> toast(activity.getString(R.string.keypad_copy_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_copy_reply_none))
            }
        }
    }

    /**
     * Menu Read last reply aloud: click the page's own read-aloud
     * control for the latest reply, so hearing it on a small screen
     * does not mean stepping the highlight back through the chat onto
     * a small speaker button. The helper only clicks a control
     * positively named as reading the reply aloud (a bare Listen
     * counts only near the message box, where the latest reply sits);
     * voice-input, read-more, listen-to-music and play-video controls
     * must never fire from here. If that control has turned into
     * Stop/Pause reading, clicking it stops the reading instead.
     */
    private fun readLastReply() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.readLastReply();") { value ->
            when (parseJsString(value)) {
                "reading" -> toast(activity.getString(R.string.keypad_read_reply_started))
                "stopped" -> toast(activity.getString(R.string.keypad_read_reply_stopped))
                "disabled" -> toast(activity.getString(R.string.keypad_read_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_read_reply_none))
            }
        }
    }

    /**
     * Menu Like / Dislike last reply: click the page's own thumbs
     * control for the latest reply, so rating it does not mean
     * stepping the highlight back through the chat onto a small
     * thumbs button. The helper only clicks a control positively
     * named as rating the reply (a bare Like/Dislike counts only
     * near the message box, where the latest reply sits); like-page,
     * like-photo and like-comment controls must never fire from
     * here. A control already pressed is reported, not clicked
     * again — a second click would take the rating back.
     */
    private fun rateLastReply(positive: Boolean) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.rateLastReply($positive);"
        ) { value ->
            when (parseJsString(value)) {
                "liked" -> toast(activity.getString(R.string.keypad_like_reply_done))
                "disliked" -> toast(activity.getString(R.string.keypad_dislike_reply_done))
                "already" -> toast(
                    activity.getString(
                        if (positive) R.string.keypad_like_reply_already
                        else R.string.keypad_dislike_reply_already
                    )
                )
                "disabled" -> toast(activity.getString(R.string.keypad_rate_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_rate_reply_none))
            }
        }
    }

    /**
     * Menu Share last reply: click the page's own share control for
     * the latest reply, so sending it elsewhere does not mean
     * stepping the highlight back through the chat onto a small
     * share button. The helper only clicks a control positively
     * named as sharing the reply (a bare Share counts only near
     * the message box, where the latest reply sits); share-link,
     * share-photo, share-chat and share-location controls must
     * never fire from here — the plain Share row already shares
     * the page address.
     */
    private fun shareLastReply() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.shareLastReply();") { value ->
            when (parseJsString(value)) {
                "sharing" -> toast(activity.getString(R.string.keypad_share_reply_opening))
                "disabled" -> toast(activity.getString(R.string.keypad_share_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_share_reply_none))
            }
        }
    }

    /**
     * Menu More actions for last reply: open the page's own overflow
     * menu for the latest reply, so whatever lives behind its small
     * three-dot button does not mean stepping the highlight back
     * through the chat onto it. The helper only clicks a control
     * positively named as the reply's actions/options (a bare More
     * actions/options counts only near the message box, where the
     * latest reply sits); chat, conversation, profile and account
     * overflow menus, and Show more / Read more expanders, must
     * never fire from here.
     */
    private fun moreLastReply() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.moreLastReply();") { value ->
            when (parseJsString(value)) {
                "opening" -> toast(activity.getString(R.string.keypad_more_reply_opening))
                "disabled" -> toast(activity.getString(R.string.keypad_more_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_more_reply_none))
            }
        }
    }

    /**
     * Menu Continue last reply: click the page's own continue control
     * when a reply was cut off, so finishing it does not mean stepping
     * the highlight back through the chat onto that button. The helper
     * only clicks a control positively named as continuing the reply
     * (a bare Continue counts only near the message box, where the
     * cut-off reply sits); continue sign-in, checkout, reading and
     * download controls must never fire from here. With no such
     * control, the reply was not cut off and the menu says so instead
     * of guessing.
     */
    private fun continueLastReply() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.continueLastReply();") { value ->
            when (parseJsString(value)) {
                "continuing" -> toast(activity.getString(R.string.keypad_continue_reply_started))
                "disabled" -> toast(activity.getString(R.string.keypad_continue_reply_disabled))
                else -> toast(activity.getString(R.string.keypad_continue_reply_none))
            }
        }
    }

    /**
     * Menu Copy last code block: take the newest code block in the
     * chat onto the clipboard, so carrying code elsewhere does not
     * mean stepping the highlight back onto the page's small
     * copy-code button — and Copy last reply takes the whole reply,
     * prose and all. The helper only reads a real pre block (inline
     * code in a sentence never counts), the lowest one loaded, with
     * any button living inside it left out of the text; the code
     * itself is never named in the toast, only its line count.
     */
    private fun copyLastCodeBlock() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.copyLastCodeBlock();"
        ) { value ->
            val result = parseJsString(value)
            val payload = result?.takeIf { it.startsWith("code:") }
                ?.removePrefix("code:")
            when {
                payload.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_copy_code_none))
                activity.copyText(payload) -> {
                    val lines = payload.count { it == '\n' } + 1
                    toast(
                        activity.getString(
                            if (lines == 1) {
                                R.string.keypad_copy_code_done_one
                            } else {
                                R.string.keypad_copy_code_done
                            },
                            lines,
                        )
                    )
                }
                else -> toast(activity.getString(R.string.keypad_copy_failed))
            }
        }
    }

    /**
     * Menu Copy last table: take the newest table in the chat
     * onto the clipboard, one row per line with the columns
     * kept apart by tabs, so carrying a comparison elsewhere
     * does not mean Copy last reply and its prose, or stepping
     * the highlight onto the table and copying a label. The
     * helper only reads a real table (a table element or a
     * table role), the lowest one loaded, caption first; the
     * table itself is never named in the toast, only its row
     * count.
     */
    private fun copyLastTable() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.copyLastTable();"
        ) { value ->
            val result = parseJsString(value)
            val payload = result?.takeIf { it.startsWith("table:") }
                ?.removePrefix("table:")
            val rows = payload?.substringBefore('\n')?.toIntOrNull()
            val text = payload?.substringAfter('\n', "")
            when {
                rows == null || text.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_copy_table_none))
                activity.copyText(text) -> toast(
                    activity.getString(
                        if (rows == 1) {
                            R.string.keypad_copy_table_done_one
                        } else {
                            R.string.keypad_copy_table_done
                        },
                        rows,
                    )
                )
                else -> toast(activity.getString(R.string.keypad_copy_failed))
            }
        }
    }

    /**
     * Menu Copy last list: take the newest list in the chat
     * onto the clipboard, one item per line with its bullet
     * or number kept and nested items indented, so carrying
     * a set of steps or options elsewhere does not mean Copy
     * last reply and its prose. The helper only reads a real
     * list (a ul or ol element or a list role) outside the
     * page chrome, the lowest one loaded; the list itself is
     * never named in the toast, only its item count.
     */
    private fun copyLastList() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.copyLastList();"
        ) { value ->
            val result = parseJsString(value)
            val payload = result?.takeIf { it.startsWith("list:") }
                ?.removePrefix("list:")
            val items = payload?.substringBefore('\n')?.toIntOrNull()
            val text = payload?.substringAfter('\n', "")
            when {
                items == null || text.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_copy_list_none))
                activity.copyText(text) -> toast(
                    activity.getString(
                        if (items == 1) {
                            R.string.keypad_copy_list_done_one
                        } else {
                            R.string.keypad_copy_list_done
                        },
                        items,
                    )
                )
                else -> toast(activity.getString(R.string.keypad_copy_failed))
            }
        }
    }

    /**
     * Menu Copy last quote: take the newest quoted passage in
     * the chat onto the clipboard, its paragraphs kept apart
     * and its attribution kept with it, so carrying a quote
     * elsewhere does not mean Copy last reply and its prose.
     * The helper only reads a real quote (a blockquote element
     * or a blockquote role) outside the page chrome, the
     * lowest one loaded; the quote itself is never named in
     * the toast, only its line count.
     */
    private fun copyLastQuote() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.copyLastQuote();"
        ) { value ->
            val result = parseJsString(value)
            val payload = result?.takeIf { it.startsWith("quote:") }
                ?.removePrefix("quote:")
            val lines = payload?.substringBefore('\n')?.toIntOrNull()
            val text = payload?.substringAfter('\n', "")
            when {
                lines == null || text.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_copy_quote_none))
                activity.copyText(text) -> toast(
                    activity.getString(
                        if (lines == 1) {
                            R.string.keypad_copy_quote_done_one
                        } else {
                            R.string.keypad_copy_quote_done
                        },
                        lines,
                    )
                )
                else -> toast(activity.getString(R.string.keypad_copy_failed))
            }
        }
    }

    /**
     * Menu Previous/Next message: jump between messages in a long
     * chat instead of D-pad scrolling through every line. The helper
     * only jumps to blocks the page itself marks as messages
     * (article / message role / message test id), never to a guessed
     * div; with none marked, or none earlier/later loaded, the menu
     * says so and scrolling stays the way through.
     */
    private fun jumpMessage(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpMessage(" + dir + ");"
        ) { value ->
            when (parseJsString(value)) {
                "jumped" -> Unit // the jump and orange outline show it
                "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_message_edge
                        else R.string.keypad_prev_message_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_message_none))
            }
        }
    }

    /**
     * Menu Previous/Next heading: a long reply is usually built
     * from headed sections, and reading it section by section
     * beats scrolling every line to find the next one. The helper
     * only jumps to real headings (h1 to h6 or a heading role),
     * never to bold text guessed at; the answer names the heading
     * landed on, and a page with none, or none earlier/later,
     * says so instead of claiming a jump that never happened.
     */
    private fun jumpHeading(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpHeading(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result.startsWith("jumped:") -> {
                    val title = result.removePrefix("jumped:").trim()
                    if (title.isEmpty()) {
                        toast(activity.getString(R.string.keypad_jump_heading_none))
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_heading_landed,
                                title,
                            )
                        )
                    }
                }
                result == "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_heading_edge
                        else R.string.keypad_prev_heading_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_heading_none))
            }
        }
    }

    /**
     * Menu Previous/Next code block: a reply built around code
     * puts its blocks far apart, and scrolling line by line to
     * the next one is the slowest way through it. The helper
     * only jumps to real pre blocks, never to inline code in a
     * sentence; the answer names the first line landed on, and
     * a page with none, or none earlier/later, says so instead
     * of claiming a jump that never happened.
     */
    private fun jumpCodeBlock(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpCodeBlock(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result.startsWith("jumped:") -> {
                    val firstLine = result.removePrefix("jumped:").trim()
                    if (firstLine.isEmpty()) {
                        toast(activity.getString(R.string.keypad_jump_code_none))
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_code_landed,
                                firstLine,
                            )
                        )
                    }
                }
                result == "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_code_edge
                        else R.string.keypad_prev_code_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_code_none))
            }
        }
    }

    /**
     * Menu Previous/Next table: a comparison reply puts its
     * tables far apart, and on this screen a table is wider
     * than the glass, so finding the next one by scrolling
     * is slow and easy to overshoot. The helper only jumps
     * to real tables (a table element or a table role),
     * never to layout guessed at; the answer names the
     * table landed on, and a page with none, or none
     * earlier/later, says so instead of claiming a jump
     * that never happened.
     */
    private fun jumpTable(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpTable(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result.startsWith("jumped:") -> {
                    val name = result.removePrefix("jumped:").trim()
                    if (name.isEmpty()) {
                        toast(activity.getString(R.string.keypad_jump_table_none))
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_table_landed,
                                name,
                            )
                        )
                    }
                }
                result == "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_table_edge
                        else R.string.keypad_prev_table_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_table_none))
            }
        }
    }

    /**
     * Menu Previous/Next list: a reply built from lists puts
     * each list far from the next, and scrolling item by item
     * to find where one starts is slow. The helper only jumps
     * to real lists (a ul or ol element or a list role) with
     * at least two items, never to the page's own navigation
     * or sidebar lists; the answer names the list landed on,
     * and a page with none, or none earlier/later, says so
     * instead of claiming a jump that never happened.
     */
    private fun jumpList(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpList(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result.startsWith("jumped:") -> {
                    val name = result.removePrefix("jumped:").trim()
                    if (name.isEmpty()) {
                        toast(activity.getString(R.string.keypad_jump_list_none))
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_list_landed,
                                name,
                            )
                        )
                    }
                }
                result == "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_list_edge
                        else R.string.keypad_prev_list_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_list_none))
            }
        }
    }

    /**
     * Menu Reading position: halfway through a long reply there
     * is no scrollbar thumb worth squinting at on this screen,
     * and no way to tell a page nearly done from one barely
     * started. The helper only looks — it moves nothing and
     * leaves the highlight where it is — and answers with how
     * far through the page the scroll sits, plus the nearest
     * heading at or above the top of the screen when there is
     * one. A page that fits on one screen says so instead of
     * inventing a percentage.
     */
    private fun readingPosition() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.readingPosition();"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result == "fits" -> toast(
                    activity.getString(R.string.keypad_reading_position_fits)
                )
                result.startsWith("pos:") -> {
                    val rest = result.removePrefix("pos:")
                    val percent = rest.substringBefore("|")
                        .toIntOrNull()?.coerceIn(0, 100)
                    val heading = rest.substringAfter("|", "").trim()
                    when {
                        percent == null -> toast(
                            activity.getString(
                                R.string.keypad_reading_position_none
                            )
                        )
                        heading.isEmpty() -> toast(
                            activity.getString(
                                R.string.keypad_reading_position,
                                percent,
                            )
                        )
                        else -> toast(
                            activity.getString(
                                R.string.keypad_reading_position_heading,
                                percent,
                                heading,
                            )
                        )
                    }
                }
                else -> toast(
                    activity.getString(R.string.keypad_reading_position_none)
                )
            }
        }
    }

    /**
     * Menu Previous/Next text box: a sign-in form is a row of
     * boxes (email, password, code) and stepping the highlight
     * through every link and button between them is the slow
     * way from one to the next. The helper jumps between the
     * boxes that can actually be typed in and highlights the
     * one landed on — Center there starts typing, so the
     * orange highlight stays the only indicator until then.
     * The answer names the box by its label or placeholder,
     * never by anything typed in it; a page with no box, or
     * none earlier/later, says so instead.
     */
    private fun jumpField(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.jumpField(" + dir + ");"
        ) { value ->
            val result = parseJsString(value) ?: ""
            when {
                result.startsWith("jumped:") -> {
                    val name = result.removePrefix("jumped:").trim()
                    if (name.isEmpty()) {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_field_landed_plain
                            )
                        )
                    } else {
                        toast(
                            activity.getString(
                                R.string.keypad_jump_field_landed,
                                name,
                            )
                        )
                    }
                }
                result == "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_next_field_edge
                        else R.string.keypad_prev_field_edge
                    )
                )
                else -> toast(activity.getString(R.string.keypad_jump_field_none))
            }
        }
    }

    /**
     * Menu Caret to start/end of text box: in a long draft the
     * caret otherwise walks character by character on a keypad,
     * with no Home/End key to jump it. The helper puts the caret
     * at the very start or end of the box being typed in or
     * highlighted, else the composer (or a sign-in field), and
     * typing takes the indicator, so the orange highlight never
     * sits beside the caret. Nothing is selected or changed, and
     * the answer never names anything typed in the box; a page
     * with no box, or a box that will not take a caret position
     * (a number field), says so instead.
     */
    private fun moveCaret(toEnd: Boolean) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.moveCaret(" + toEnd + ");"
        ) { value ->
            when (parseJsString(value)) {
                "moved" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            if (toEnd) R.string.keypad_caret_end_done
                            else R.string.keypad_caret_start_done
                        )
                    )
                }
                "unsupported" -> toast(
                    activity.getString(R.string.keypad_caret_unsupported)
                )
                else -> toast(
                    activity.getString(R.string.keypad_no_text_box)
                )
            }
        }
    }

    /**
     * Menu Caret previous/next word: the Ctrl+Left/Right jump
     * a keypad has no chord for, beside Caret to start/end.
     * The helper steps the caret one word at a time in the
     * box being typed in or highlighted, else the composer
     * (or a sign-in field), selecting and changing nothing;
     * typing takes the indicator, so the orange highlight
     * never sits beside the caret. The answer never names
     * anything typed in the box; no box, a box that will
     * not take a caret position, and already being at that
     * end of the text each say so instead.
     */
    private fun moveCaretWord(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.moveCaretWord(" + dir + ");"
        ) { value ->
            when (parseJsString(value)) {
                "moved" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            if (next) R.string.keypad_caret_next_word_done
                            else R.string.keypad_caret_prev_word_done
                        )
                    )
                }
                "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_caret_next_word_edge
                        else R.string.keypad_caret_prev_word_edge
                    )
                )
                "unsupported" -> toast(
                    activity.getString(R.string.keypad_caret_unsupported)
                )
                else -> toast(
                    activity.getString(R.string.keypad_no_text_box)
                )
            }
        }
    }

    /**
     * Menu Delete previous/next word: the Ctrl+Backspace and
     * Ctrl+Delete steps a keypad has no chord for, beside the
     * caret word jumps. Deleting is destructive, so like Cut
     * and Undo it only ever touches the box being typed in or
     * highlighted — never the composer on its own. A selection
     * is deleted as itself instead of a word. The answer
     * never names anything typed in the box; no box, a
     * read-only box, a box that will not take a caret
     * position, and nothing on that side of the caret each
     * say so instead.
     */
    private fun deleteWord(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.deleteWord(" + dir + ");"
        ) { value ->
            when (parseJsString(value)) {
                "deleted" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            if (next) R.string.keypad_delete_next_word_done
                            else R.string.keypad_delete_prev_word_done
                        )
                    )
                }
                "deleted-selection" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            R.string.keypad_delete_selection_done
                        )
                    )
                }
                "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_delete_next_word_edge
                        else R.string.keypad_delete_prev_word_edge
                    )
                )
                "readonly" ->
                    toast(activity.getString(R.string.keypad_paste_readonly))
                "unsupported" -> toast(
                    activity.getString(
                        R.string.keypad_delete_word_unsupported
                    )
                )
                else -> toast(
                    activity.getString(R.string.keypad_delete_word_none)
                )
            }
        }
    }

    /**
     * Menu Select previous/next word: the
     * Ctrl+Shift+Left/Right step a keypad has no chord for,
     * beside the delete word rows, so Copy highlighted or
     * Cut text can take just the words picked. The helper
     * picks one word on that side of the caret in the box
     * being typed in or highlighted, else the composer (or
     * a sign-in field); pressing again picks one word more.
     * Selecting changes nothing, and typing takes the
     * indicator, so the orange highlight never sits beside
     * the selection. The answer never names anything typed
     * in the box; no box, a box that will not take a
     * selection, and nothing on that side of the caret
     * each say so instead.
     */
    private fun selectWord(next: Boolean) {
        val webView = activeView() ?: return
        val dir = if (next) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.selectWord(" + dir + ");"
        ) { value ->
            when (parseJsString(value)) {
                "selected" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            if (next) R.string.keypad_select_next_word_done
                            else R.string.keypad_select_prev_word_done
                        )
                    )
                }
                "edge" -> toast(
                    activity.getString(
                        if (next) R.string.keypad_select_next_word_edge
                        else R.string.keypad_select_prev_word_edge
                    )
                )
                "unsupported" -> toast(
                    activity.getString(
                        R.string.keypad_select_word_unsupported
                    )
                )
                else -> toast(
                    activity.getString(R.string.keypad_no_text_box)
                )
            }
        }
    }

    /**
     * Menu Select line: beside Select previous/next word,
     * for taking one whole line of a long draft with Copy
     * highlighted or Cut text instead of picking it word
     * by word or taking the whole box with Select all.
     * The helper picks the line the caret sits in, in the
     * box being typed in or highlighted, else the composer
     * (or a sign-in field). Selecting changes nothing, and
     * typing takes the indicator, so the orange highlight
     * never sits beside the selection. The answer never
     * names anything typed in the box; no box, a box that
     * will not take a selection, and an empty line each
     * say so instead.
     */
    private fun selectLine() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.selectLine();"
        ) { value ->
            when (parseJsString(value)) {
                "selected" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            R.string.keypad_select_line_done
                        )
                    )
                }
                "empty" -> toast(
                    activity.getString(
                        R.string.keypad_select_line_empty
                    )
                )
                "unsupported" -> toast(
                    activity.getString(
                        R.string.keypad_select_line_unsupported
                    )
                )
                else -> toast(
                    activity.getString(R.string.keypad_no_text_box)
                )
            }
        }
    }

    private fun showKeyboard() {
        val webView = activeView() ?: return
        webView.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        // Rebind the IME to the just-focused editable: on keypad phones the
        // hardware keys reach the page through the input connection, and a
        // stale connection from a previous field eats them. SHOW_IMPLICIT
        // (not FORCED) so a hardware-keypad phone is not buried under a
        // soft keyboard it cannot drive.
        imm?.restartInput(webView)
        imm?.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val webView = activeView() ?: return
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(webView.windowToken, 0)
    }

    private fun showMenu() {
        // Label/action pairs, not parallel indices: the clear-find row only
        // exists while highlights are up, and an index table would drift.
        // Order is by how often a keypad user reaches for each row, and the
        // first nine rows carry their number key as a shortcut (see below),
        // so the everyday actions sit inside 1-9 and Settings/Help, which
        // are rare, close the list instead of splitting the page actions.
        val entries = mutableListOf<Pair<Int, () -> Unit>>(
            R.string.keypad_menu_composer to { focusComposer() },
            // Sending otherwise means leaving the box and stepping the
            // highlight onto the page's own send button, wherever it
            // sits. Row 2 sends the draft directly; it takes Find in
            // page's old numbered slot, Find being the occasional one.
            R.string.keypad_menu_send to { sendMessage() },
            R.string.keypad_menu_voice to { toggleVoice() },
            // New chat navigates the main page; while a popup (sign-in) is
            // up that page is hidden, so say so instead of navigating
            // behind the user's back. The page actions below act on the
            // visible page instead.
            R.string.keypad_menu_new_chat to { newChat() },
            R.string.keypad_menu_done_typing to { doneTyping(announce = true) },
            // No long-press copy on a keypad phone: copy whatever the
            // orange highlight is sitting on (link address, image
            // address, draft, or label text).
            R.string.keypad_menu_copy to { copyHighlighted() },
            // Likewise no long-press paste: drop the clipboard into the
            // box being typed in, the highlighted box, or the composer.
            R.string.keypad_menu_paste to { pasteFromClipboard() },
            R.string.keypad_menu_image to { imageActionsFromMenu() },
            R.string.keypad_menu_share to {
                activity.shareText(null, activeView()?.url ?: SiteConfig.HOME_URL)
            },
            // Attach sits just past the numbered nine, beside Share:
            // the page's attach button is a small icon the highlight
            // otherwise has to hunt for before a file can be added.
            R.string.keypad_menu_attach to { attachFile() },
            // Stop response keeps Attach company just past the numbered
            // nine: while a reply streams in, its stop button is a small
            // square somewhere past the text, and stepping the highlight
            // onto it mid-stream is the slowest way to say enough.
            R.string.keypad_menu_stop_response to { stopResponse() },
            // Regenerate keeps Stop company: the other end of the same
            // reply, redoing it instead of halting it, and its button
            // is just as small and just as far past the text.
            R.string.keypad_menu_regenerate to { regenerateResponse() },
            // Edit last message keeps Regenerate company: fixing the
            // message just sent is the other small button back up the
            // chat, and it is just as far past the text.
            R.string.keypad_menu_edit_last to { editLastMessage() },
            // Copy last reply keeps Edit company: taking the reply
            // somewhere else is the other small button back up the
            // chat, and Copy highlighted cannot reach the text.
            R.string.keypad_menu_copy_reply to { copyLastReply() },
            // Read last reply aloud keeps Copy company: hearing the
            // reply is the other small button back up the chat, and
            // on this screen listening can beat reading.
            R.string.keypad_menu_read_reply to { readLastReply() },
            // Like/Dislike keep Read company: rating the reply is
            // the other pair of small buttons back up the chat.
            R.string.keypad_menu_like_reply to { rateLastReply(positive = true) },
            R.string.keypad_menu_dislike_reply to { rateLastReply(positive = false) },
            // Share last reply keeps Like/Dislike company: sending
            // the reply elsewhere is the last of that row of small
            // buttons back up the chat.
            R.string.keypad_menu_share_reply to { shareLastReply() },
            // More actions keeps Share company: the overflow menu
            // behind the same row of small buttons back up the chat.
            R.string.keypad_menu_more_reply to { moreLastReply() },
            // Continue last reply keeps More actions company: a reply
            // cut off mid-thought puts its continue button back up
            // the chat with the rest of that row.
            R.string.keypad_menu_continue_reply to { continueLastReply() },
            // Copy last code block keeps Continue company in
            // Reply actions: the newest code in the chat,
            // without the prose around it and without hunting
            // its small copy-code button. Existing rows keep
            // their places.
            R.string.keypad_menu_copy_code to { copyLastCodeBlock() },
            // Copy last table keeps Copy last code block
            // company at the end of Reply actions: the newest
            // table in the chat, columns and all, without the
            // prose around it. Existing rows keep their places.
            R.string.keypad_menu_copy_table to { copyLastTable() },
            // Copy last list keeps Copy last table company at
            // the end of Reply actions: the newest list in
            // the chat, bullets and numbers kept, without
            // the prose around it. Existing rows keep their
            // places.
            R.string.keypad_menu_copy_list to { copyLastList() },
            // Copy last quote keeps Copy last list company at
            // the end of Reply actions: the newest quoted
            // passage in the chat, attribution kept, without
            // the prose around it. Existing rows keep their
            // places.
            R.string.keypad_menu_copy_quote to { copyLastQuote() },
            // Previous/Next message keep Continue company: reading back
            // through a long chat is message by message, not line by
            // line, and D-pad scrolling alone is dozens of presses.
            R.string.keypad_menu_prev_message to { jumpMessage(next = false) },
            R.string.keypad_menu_next_message to { jumpMessage(next = true) },
            // Previous/Next heading keep the message jumps company:
            // inside one long reply, its headed sections are the
            // stops worth jumping between.
            R.string.keypad_menu_prev_heading to { jumpHeading(next = false) },
            R.string.keypad_menu_next_heading to { jumpHeading(next = true) },
            // Previous/Next code block keep the heading jumps
            // company: in a reply built around code, its blocks
            // are the stops worth jumping between.
            R.string.keypad_menu_prev_code to { jumpCodeBlock(next = false) },
            R.string.keypad_menu_next_code to { jumpCodeBlock(next = true) },
            // Previous/Next table keep the code-block jumps
            // company: in a comparison reply, its tables are
            // the stops worth jumping between.
            R.string.keypad_menu_prev_table to { jumpTable(next = false) },
            R.string.keypad_menu_next_table to { jumpTable(next = true) },
            // Previous/Next list keep the table jumps company:
            // in a reply built from lists, each list is a stop
            // worth jumping between instead of scrolling item
            // by item to find where the next one starts.
            R.string.keypad_menu_prev_list to { jumpList(next = false) },
            R.string.keypad_menu_next_list to { jumpList(next = true) },
            // Reading position keeps the jumps company at the end
            // of Reading and finding: how far through the page
            // the scroll sits, and under which heading, without
            // a scrollbar thumb to squint at. It only looks;
            // nothing moves.
            R.string.keypad_menu_reading_position to { readingPosition() },
            // Center plays or pauses a highlighted player, but a
            // player playing off-highlight had no keypad stop short
            // of hunting it down; Play/pause leads the Player group,
            // and its seek bar is a touch target, so jumping back
            // for a missed sentence (or past an intro) lives here too.
            R.string.keypad_menu_media_play_pause to { mediaPlayPause() },
            R.string.keypad_menu_media_back to { mediaSeek(forward = false) },
            R.string.keypad_menu_media_forward to { mediaSeek(forward = true) },
            // Mute, volume, speed, restart and loop are the other
            // touch-only player controls; they keep the seek rows
            // company in Player.
            R.string.keypad_menu_media_mute to { mediaMute() },
            R.string.keypad_menu_media_volume_up to { mediaVolume(up = true) },
            R.string.keypad_menu_media_volume_down to { mediaVolume(up = false) },
            R.string.keypad_menu_media_speed to { mediaSpeed() },
            // Restart and loop keep speed company: starting a clip
            // over, or hearing it again and again, are the other
            // touch-only player controls, and stepping back ten
            // seconds at a time to the start is no way to restart.
            R.string.keypad_menu_media_restart to { mediaRestart() },
            R.string.keypad_menu_media_loop to { mediaLoop() },
            // Captions keep loop company: the CC button is a
            // touch-only player control, and with the sound down it
            // is how a clip stays followable on this screen.
            R.string.keypad_menu_media_captions to { mediaCaptions() },
            // Full screen keeps captions company: the last touch-only
            // player control, and the one that gives a clip the
            // whole glass instead of its page-sized box.
            R.string.keypad_menu_media_fullscreen to { mediaFullscreen() },
            // Position keeps full screen company at the end of Player:
            // where a clip has got to, and how much is left, without
            // squinting at its own time readout or nudging it to find
            // out. Existing Player rows keep their places.
            R.string.keypad_menu_media_position to { mediaPosition() },
            // Next/previous chapter keep position company at the
            // end of Player: the chapter list sits behind touch
            // chrome, and ten-second steps are no way to reach the
            // next section of a long recording or get back to the
            // last one. Existing rows keep their places.
            R.string.keypad_menu_media_chapter to {
                mediaChapter(previous = false)
            },
            R.string.keypad_menu_media_chapter_prev to {
                mediaChapter(previous = true)
            },
            // Go to end keeps the chapters company at the end of
            // Player: Restart's opposite, and on a live stream the
            // catch-up press back to the live edge. Existing rows
            // keep their places.
            R.string.keypad_menu_media_end to { mediaGoToEnd() },
            R.string.keypad_menu_find to { findInPage() },
        )
        if (findView != null && findView === activeView()) {
            entries += R.string.keypad_menu_find_clear to {
                clearFind()
                toast(activity.getString(R.string.keypad_find_cleared))
            }
        }
        entries += listOf<Pair<Int, () -> Unit>>(
            // Select-all is the third long-press staple (with Copy and
            // Paste above), but it is occasional, so it sits just past
            // Find in page, itself just past the numbered nine since
            // Send message took a numbered slot. Cut keeps it company.
            R.string.keypad_menu_select_all to { selectAllText() },
            R.string.keypad_menu_cut to { cutText() },
            // No Ctrl+Z on a keypad either: undo/redo the last edit in
            // the box being typed in or highlighted, beside Cut.
            R.string.keypad_menu_undo to { editHistory(redo = false) },
            R.string.keypad_menu_redo to { editHistory(redo = true) },
            // Previous/Next text box keep Undo/Redo company in
            // Editing: a sign-in form's email, password and code
            // boxes are far apart in highlight steps, with every
            // link and button between them a stop on the way.
            R.string.keypad_menu_prev_field to { jumpField(next = false) },
            R.string.keypad_menu_next_field to { jumpField(next = true) },
            // Caret to start/end keep the text-box jumps company in
            // Editing: no Home/End key on this keypad, so the caret
            // in a long draft otherwise walks character by character.
            R.string.keypad_menu_caret_start to { moveCaret(toEnd = false) },
            R.string.keypad_menu_caret_end to { moveCaret(toEnd = true) },
            // Caret previous/next word keep the start/end jumps
            // company in Editing: the Ctrl+Left/Right step a
            // keypad has no chord for, for fixing one word in
            // the middle of a long draft.
            R.string.keypad_menu_caret_prev_word to {
                moveCaretWord(next = false)
            },
            R.string.keypad_menu_caret_next_word to {
                moveCaretWord(next = true)
            },
            // Delete previous/next word keep the caret jumps
            // company in Editing: the Ctrl+Backspace and
            // Ctrl+Delete steps, for taking a mistyped word
            // out of a long draft without clear-keying it
            // character by character.
            R.string.keypad_menu_delete_prev_word to {
                deleteWord(next = false)
            },
            R.string.keypad_menu_delete_next_word to {
                deleteWord(next = true)
            },
            // Select previous/next word keep the delete rows
            // company in Editing: the Ctrl+Shift+Left/Right
            // step, for picking the words Copy or Cut then
            // takes, one word more on each press.
            R.string.keypad_menu_select_prev_word to {
                selectWord(next = false)
            },
            R.string.keypad_menu_select_next_word to {
                selectWord(next = true)
            },
            // Select line keeps the select word rows company
            // in Editing: one whole line for Copy or Cut,
            // instead of picking it word by word or taking
            // the whole box with Select all.
            R.string.keypad_menu_select_line to { selectLine() },
            // A long chat is dozens of D-pad scrolls end to end; jump
            // straight to the newest messages, or back to the start.
            R.string.keypad_menu_bottom to { scrollToEdge(bottom = true) },
            R.string.keypad_menu_top to { scrollToEdge(bottom = false) },
            // No pinch on a keypad phone: zoom lives in the menu and acts
            // on the visible page, popup included.
            R.string.keypad_menu_zoom_in to { zoomPage(inward = true) },
            R.string.keypad_menu_zoom_out to { zoomPage(inward = false) },
            // Zoom scales the layout off the small screen; text size
            // reflows the words instead and is remembered (see TextSize).
            R.string.keypad_menu_text_larger to { adjustTextSize(larger = true) },
            R.string.keypad_menu_text_smaller to { adjustTextSize(larger = false) },
        )
        // Reset text size only exists while the size is off normal:
        // stepped up to 200% for one page, getting back otherwise means
        // walking Smaller text through every step in between, and the
        // size is remembered, so the overshoot follows every restart.
        // At 100% the row would do nothing, so it is not there at all.
        if (TextSize.current(activity) != TextSize.DEFAULT) {
            entries += R.string.keypad_menu_text_reset to { resetTextSize() }
        }
        entries += R.string.keypad_menu_reload to { activeView()?.reload() }
        // Stop loading only exists while the visible page is actually
        // loading, beside Reload like a browser's stop button. A hung
        // sign-in hop or chat load otherwise has no way out but Back,
        // which walks history (or exits) instead of stopping the load.
        if (activity.isPageLoading(activeView())) {
            entries += R.string.keypad_menu_stop_loading to {
                if (activity.stopPageLoading(activeView())) {
                    toast(activity.getString(R.string.keypad_loading_stopped))
                } else {
                    toast(activity.getString(R.string.keypad_not_loading))
                }
            }
        }
        entries += listOf<Pair<Int, () -> Unit>>(
            // No address bar to type muse.ai into: if a link or a sign-in
            // hop strands the main page somewhere else, this row is the
            // way back. It navigates the main page, so during a popup it
            // explains instead, like New chat above.
            R.string.keypad_menu_home to { goHome() },
            // Back is the right softkey; without this row there is no way
            // forward again on a keypad phone.
            R.string.keypad_menu_forward to { forwardPage() },
            // Back/Forward step one page at a time; overshooting a chat
            // means stepping back through every page between. The history
            // list jumps straight to the page picked.
            R.string.keypad_menu_history to { showHistory() },
            // Clearing that list is the privacy companion to viewing
            // it: hand the phone over, or just tidy up, without the
            // sign-out row's cost of signing back in on a keypad. It
            // asks first (see clearPageHistory).
            R.string.keypad_menu_clear_history to { clearPageHistory() },
            // Saved pages (bookmarks): finding a chat again in the
            // site's own list is a long D-pad walk, so the main page can
            // be saved here and reopened from the list below. The save
            // row flips to Remove while the main page is already saved.
            (if (mainPageIsSaved()) {
                R.string.keypad_menu_remove_saved
            } else {
                R.string.keypad_menu_save_page
            }) to { toggleSavedPage() },
            R.string.keypad_menu_saved_pages to { showSavedPages() },
            // No address bar to type or paste a Muse link into either:
            // this row is that address bar, one dialog at a time. It
            // navigates the main page, so during a popup it explains
            // instead, like Home above.
            R.string.keypad_menu_go_address to { goToAddress() },
            // No address bar on a keypad phone: this row shows where the
            // visible page actually is (sign-in hops included) and can
            // copy the full address for pasting elsewhere.
            R.string.keypad_menu_address to { showPageAddress() },
            // Escape hatch beside Page address: hand the visible page to
            // the phone's browser when it will not work here (a stuck
            // sign-in hop, a page that needs a real browser). Fail-soft
            // if the phone has no browser at all.
            R.string.keypad_menu_browser to { openPageInBrowser() },
            // Long-press link menu, keypad edition: share / open in the
            // phone's browser / copy the highlighted link without opening
            // it here first (Center is what opens it here).
            R.string.keypad_menu_link to { linkActionsFromMenu() },
            // Saved images/files land in the phone's Download folder,
            // but nothing in the app ever showed them again — the toast
            // names the file and then it is gone. This row opens the
            // phone's downloads list; fail-soft if it has none.
            R.string.keypad_menu_downloads to { openDownloads() },
            // Print / save as PDF: the way to keep a whole chat as a
            // file, or put it on paper, from a phone with no share
            // sheet worth the name. Main page only (see printPage).
            R.string.keypad_menu_print to { printPage() },
            // Desktop site: the row names the form a press switches to,
            // like Save/Remove above. The escape hatch when the mobile
            // page hides a control or a sign-in hop misbehaves; the
            // choice is remembered (see SiteMode).
            (if (SiteMode.isDesktop(activity)) {
                R.string.keypad_menu_mobile_site
            } else {
                R.string.keypad_menu_desktop_site
            }) to { toggleDesktopSite() },
            // Images on/off, naming the state a press switches to like
            // Desktop/Mobile above: off saves data and load time on a
            // slow connection; the choice is remembered (see PageImages).
            (if (PageImages.isEnabled(activity)) {
                R.string.keypad_menu_images_off
            } else {
                R.string.keypad_menu_images_on
            }) to { togglePageImages() },
            // Dark pages on/off, naming the state a press switches
            // to like Images above: the WebView darkens page colours
            // itself, for a bright page at night. Remembered (see
            // DarkPages); a provider that cannot do it says so.
            (if (DarkPages.isEnabled(activity)) {
                R.string.keypad_menu_dark_off
            } else {
                R.string.keypad_menu_dark_on
            }) to { toggleDarkPages() },
            // Clear page cache: the fix for a page stuck on an old
            // version, and a way to hand storage back on a small phone.
            // It asks first (see clearPageCache) because the next pages
            // pay for the rebuild in load time and data.
            R.string.keypad_menu_clear_cache to { clearPageCache() },
            // Keep screen on/off, naming the state a press switches
            // to like Images above: reading a long reply should not
            // race the phone's screen timeout on a phone with no tap
            // to wake it. Remembered (see KeepScreenOn); only holds
            // while MuseFlip is in front.
            (if (KeepScreenOn.isEnabled(activity)) {
                R.string.keypad_menu_screen_off
            } else {
                R.string.keypad_menu_screen_on
            }) to { toggleKeepScreenOn() },
            // Hide/show the phone bars, naming the state a press
            // switches to like the rows above: the status and
            // navigation bars are a real slice of this small screen,
            // and a long reply reads better without them. Session
            // only (see MainActivity.toggleImmersiveBars) — the bars
            // always come back on a fresh launch.
            (if (activity.isImmersiveBarsHidden) {
                R.string.keypad_menu_bars_show
            } else {
                R.string.keypad_menu_bars_hide
            }) to { toggleImmersiveBars() },
            // Fit page to width on/off at the end of Page view,
            // naming the state a press switches to like the rows
            // above: on scales the whole page to this small screen,
            // off lays it out at the screen's own width when that
            // scaling shrinks a page to unreadable. Remembered (see
            // FitWidth); a loaded page keeps its layout until it
            // reloads, so nothing typed is thrown away.
            (if (FitWidth.isEnabled(activity)) {
                R.string.keypad_menu_fit_width_off
            } else {
                R.string.keypad_menu_fit_width_on
            }) to { toggleFitWidth() },
            // Autoplay media on/off at the end of Page view,
            // naming the state a press switches to like the rows
            // above: on lets sound and video start by themselves
            // (a voice reply needs no touch gesture), off makes
            // media wait for a press, for a quiet room or metered
            // data. Remembered (see AutoplayMedia); anything
            // already playing keeps playing until it is paused.
            (if (AutoplayMedia.isEnabled(activity)) {
                R.string.keypad_menu_autoplay_off
            } else {
                R.string.keypad_menu_autoplay_on
            }) to { toggleAutoplayMedia() },
            // Pop-up windows on/off at the end of Page view,
            // naming the state a press switches to like the rows
            // above: on lets a page open a sign-in or share
            // window by itself, off makes it wait for a press,
            // for a page that keeps throwing windows up.
            // Remembered (see PopupWindows); a window already
            // open stays open until it is closed.
            (if (PopupWindows.isEnabled(activity)) {
                R.string.keypad_menu_popup_windows_off
            } else {
                R.string.keypad_menu_popup_windows_on
            }) to { togglePopupWindows() },
            // Scroll bars on/off at the end of Page view,
            // naming the state a press switches to like the rows
            // above: on shows how far through a page the reader
            // is, off gives the page the full width of this
            // small screen. Remembered (see ScrollBars); it
            // takes hold at once, with no reload.
            (if (ScrollBars.isEnabled(activity)) {
                R.string.keypad_menu_scroll_bars_off
            } else {
                R.string.keypad_menu_scroll_bars_on
            }) to { toggleScrollBars() },
            // Edge glow on/off at the end of Page view, naming
            // the state a press switches to like the rows above:
            // on lights the edge when a page ends, off stills
            // that glow. Remembered (see EdgeGlow); it takes
            // hold at once, with no reload.
            (if (EdgeGlow.isEnabled(activity)) {
                R.string.keypad_menu_edge_glow_off
            } else {
                R.string.keypad_menu_edge_glow_on
            }) to { toggleEdgeGlow() },
            // Sign out: login is meant to persist across restarts, so
            // until now the only way out was clearing the app's
            // storage in Android Settings, which also throws away
            // saved pages and every remembered choice. This row is
            // the deliberate way out (switching accounts, handing the
            // phone over); it asks first (see signOut).
            R.string.keypad_menu_sign_out to { signOut() },
            R.string.keypad_menu_settings to { openSettings() },
            R.string.keypad_menu_help to { showHelp() },
            // App details keeps Help company at the end of App and
            // account: the version, Android and WebView facts a bug
            // report needs, readable here and copyable in one press
            // instead of dug out of Settings screens. Existing rows
            // keep their places.
            R.string.keypad_menu_app_details to { showAppDetails() },
            // Calendar app keeps App details company at the
            // end of App and account: how many apps could add
            // a calendar event, whether MuseFlip is among
            // them and where a new calendar event would open,
            // instead of an event landing nowhere or in the
            // wrong app with no way to see which default did
            // it. Existing rows keep their places.
            R.string.keypad_menu_calendar_app to { showCalendarApp() },
            // Alarm app keeps Calendar app company at the
            // end of App and account: how many apps could
            // set an alarm, whether MuseFlip is among
            // them and where a new alarm would open,
            // instead of an alarm landing nowhere or in
            // the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_alarm_app to { showAlarmApp() },
            // Timer app keeps Alarm app company at the
            // end of App and account: how many apps could
            // set a timer, whether MuseFlip is among
            // them and where a new timer would open,
            // instead of a timer landing nowhere or in
            // the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_timer_app to { showTimerApp() },
            // Voice recorder app keeps Timer app company
            // at the end of App and account: how many apps
            // could record a voice note, whether MuseFlip
            // is among them and where a new recording would
            // open, instead of a recording landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_voice_recorder_app to { showVoiceRecorderApp() },
            // Camera app keeps Voice recorder app company
            // at the end of App and account: how many apps
            // could take a photo, whether MuseFlip is
            // among them and where a new photo would
            // open, instead of a photo request landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_camera_app to { showCameraApp() },
            // Video camera app keeps Camera app company
            // at the end of App and account: how many apps
            // could record a video, whether MuseFlip is
            // among them and where a new video would
            // open, instead of a video request landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_video_camera_app to { showVideoCameraApp() },
            // Gallery app keeps Video camera app company
            // at the end of App and account: how many apps
            // could pick a photo, whether MuseFlip is
            // among them and where picking a photo would
            // open, instead of a photo request landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_gallery_app to { showGalleryApp() },
            // File picker app keeps Gallery app company
            // at the end of App and account: how many apps
            // could pick a file to attach, whether
            // MuseFlip is among them and where picking a
            // file would open, instead of an attach request
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing
            // rows keep their places.
            R.string.keypad_menu_file_picker_app to { showFilePickerApp() },
            // Document picker app keeps File picker app
            // company at the end of App and account: how
            // many apps could pick a document, whether
            // MuseFlip is among them and where picking a
            // document would open, instead of a document
            // request landing nowhere or in the wrong app
            // with no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_document_picker_app to { showDocumentPickerApp() },
            // Folder picker app keeps Document picker app
            // company at the end of App and account: how
            // many apps could pick a folder, whether
            // MuseFlip is among them and where picking a
            // folder would open, instead of a folder
            // request landing nowhere or in the wrong app
            // with no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_folder_picker_app to { showFolderPickerApp() },
            // Music app keeps Folder picker app company
            // in Device apps: how many apps could play
            // music, whether MuseFlip is among them and
            // where music would open, instead of a music
            // request landing nowhere or in the wrong app
            // with no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_music_app to { showMusicApp() },
            // Calculator app keeps Music app company
            // in Device apps: how many apps could do
            // sums, whether MuseFlip is among them and
            // where a calculator would open, instead of
            // a sums request landing nowhere or in the
            // wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_calculator_app to { showCalculatorApp() },
            // Contacts app keeps Calculator app company
            // in Device apps: how many apps could show
            // contacts, whether MuseFlip is among them
            // and where contacts would open, instead of a
            // contacts request landing nowhere or in the
            // wrong app with no way to see which default
            // did it. Existing rows keep their places.
            R.string.keypad_menu_contacts_app to { showContactsApp() },
            // Browser app keeps Contacts app company
            // in Device apps: how many apps
            // could browse the web, whether MuseFlip is
            // among them and where web pages would open,
            // instead of a page handed to the browser
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing
            // rows keep their places.
            R.string.keypad_menu_browser_app to { showBrowserApp() },
            // App store app ends Device apps: how many
            // apps could offer more apps to install,
            // whether MuseFlip is among them and where
            // an app store would open, instead of an
            // install request landing nowhere or in the
            // wrong app with no way to see which
            // default did it -- on a phone with no Play
            // Store, whether any store exists at all is
            // the first question. Existing rows keep
            // their places.
            R.string.keypad_menu_store_app to { showStoreApp() },
            // Weather app keeps App store app company in
            // More device apps, the group Device apps
            // split into when it filled to the cap: how
            // many apps could show the weather, whether
            // MuseFlip is among them and where the
            // weather would open, instead of a weather
            // request landing nowhere or in the wrong
            // app with no way to see which default did
            // it. Existing rows keep their places.
            R.string.keypad_menu_weather_app to { showWeatherApp() },
            // Fitness app keeps Weather app company in
            // More device apps: how many apps could
            // track fitness, whether MuseFlip is among
            // them and where fitness would open, instead
            // of a fitness request landing nowhere or in
            // the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_fitness_app to { showFitnessApp() },
            // Files app keeps Fitness app company in
            // More device apps: how many apps could
            // browse and manage files, whether MuseFlip
            // is among them and where the files app
            // would open, instead of a files request
            // landing nowhere or in the wrong app with
            // no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_files_app to { showFilesApp() },
            // Web search app keeps Files app company in
            // More device apps: how many apps could
            // search the web, whether MuseFlip is among
            // them and where a web search would open,
            // instead of a search request landing
            // nowhere or in the wrong app with no way
            // to see which default did it. Existing
            // rows keep their places.
            R.string.keypad_menu_web_search_app to { showWebSearchApp() },
            // Assist app keeps Web search app company
            // in More device apps: how many apps could
            // assist you, whether MuseFlip is among
            // them and where assist would open, instead
            // of an assist request landing nowhere or
            // in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_assist_app to { showAssistApp() },
            // Voice command app keeps Assist app company
            // in More device apps: how many apps could
            // take a voice command, whether MuseFlip is
            // among them and where a voice command
            // would open, instead of a voice command
            // landing nowhere or in the wrong app with
            // no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_voice_command_app to { showVoiceCommandApp() },
            // Messaging app keeps Voice command app
            // company in More device apps: how many
            // apps could show your messages, whether
            // MuseFlip is among them and where your
            // messages would open, instead of a
            // messages request landing nowhere or in
            // the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_messaging_app to { showMessagingApp() },
            // Dictionary app keeps Messaging app
            // company in More device apps: how many
            // apps could define a word, whether
            // MuseFlip is among them and where a
            // definition would open, instead of a
            // define request landing nowhere or in the
            // wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_dictionary_app to { showDictionaryApp() },
            // Translate app keeps Dictionary app
            // company in More device apps: how many
            // apps could translate text, whether
            // MuseFlip is among them and where a
            // translation would open, instead of a
            // translate request landing nowhere or in
            // the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_translate_app to { showTranslateApp() },
            // PDF app leads File apps, the group the
            // file-type app rows moved to when App and
            // account filled again: how many apps could open
            // a PDF file, whether MuseFlip is among them
            // and where a PDF file would open, instead of
            // a downloaded PDF landing nowhere or in the
            // wrong app with no way to see which default
            // did it. Existing rows keep their places.
            R.string.keypad_menu_pdf_app to { showPdfApp() },
            // Image app keeps PDF app company at the end
            // of File apps: how many apps could open
            // an image file, whether MuseFlip is among them
            // and where an image file would open, instead of
            // a downloaded or shared image landing nowhere or
            // in the wrong app with no way to see which
            // default did it. Existing rows keep their places.
            R.string.keypad_menu_image_app to { showImageApp() },
            // Audio app keeps Image app company at the end
            // of File apps: how many apps could play
            // an audio file, whether MuseFlip is among them
            // and where an audio file would open, instead of
            // a downloaded or shared recording landing
            // nowhere or in the wrong app with no way to see
            // which default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_audio_app to { showAudioApp() },
            // Video app keeps Audio app company at the end
            // of File apps: how many apps could play
            // a video file, whether MuseFlip is among them
            // and where a video file would open, instead of
            // a downloaded or shared video landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_video_app to { showVideoApp() },
            // Text file app keeps Video app company at the
            // end of File apps: how many apps could
            // open a text file, whether MuseFlip is among
            // them and where a text file would open, instead
            // of a downloaded or shared text file landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_text_file_app to { showTextFileApp() },
            // Archive app keeps Text file app company at the
            // end of File apps: how many apps could
            // open a zip archive, whether MuseFlip is among
            // them and where a zip archive would open,
            // instead of a downloaded or shared zip archive
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing rows
            // keep their places.
            R.string.keypad_menu_archive_app to { showArchiveApp() },
            // E-book app keeps Archive app company at the
            // end of File apps: how many apps could
            // open an e-book, whether MuseFlip is among
            // them and where an e-book would open, instead
            // of a downloaded or shared e-book landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows
            // keep their places.
            R.string.keypad_menu_ebook_app to { showEbookApp() },
            // Spreadsheet app keeps E-book app company at
            // the end of File apps: how many apps
            // could open a spreadsheet, whether MuseFlip
            // is among them and where a spreadsheet would
            // open, instead of a downloaded or shared
            // spreadsheet landing nowhere or in the wrong
            // app with no way to see which default did it.
            // Existing rows keep their places.
            R.string.keypad_menu_spreadsheet_app to { showSpreadsheetApp() },
            // Document app keeps Spreadsheet app company at
            // the end of File apps: how many apps
            // could open a document, whether MuseFlip is
            // among them and where a document would open,
            // instead of a downloaded or shared document
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing
            // rows keep their places.
            R.string.keypad_menu_document_app to { showDocumentApp() },
            // Presentation app keeps Document app company at
            // the end of File apps: how many apps could open
            // a presentation, whether MuseFlip is among
            // them and where a presentation would open,
            // instead of a downloaded or shared presentation
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing rows
            // keep their places.
            R.string.keypad_menu_presentation_app to { showPresentationApp() },
            // CSV file app keeps Presentation app company at
            // the end of File apps: how many apps could open
            // a CSV file, whether MuseFlip is among them
            // and where a CSV file would open, instead of
            // a downloaded or shared CSV file landing
            // nowhere or in the wrong app with no way to
            // see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_csv_app to { showCsvApp() },
            // Calendar file app keeps CSV file app company
            // at the end of File apps: how many apps could
            // open a calendar file, whether MuseFlip is
            // among them and where a calendar file would
            // open, instead of a downloaded or shared
            // calendar file landing nowhere or in the
            // wrong app with no way to see which default
            // did it. Existing rows keep their places.
            R.string.keypad_menu_calendar_file_app to { showCalendarFileApp() },
            // Contact file app keeps Calendar file app company
            // at the end of File apps: how many apps could
            // open a contact file, whether MuseFlip is
            // among them and where a contact file would
            // open, instead of a downloaded or shared
            // contact file landing nowhere or in the
            // wrong app with no way to see which default
            // did it. Existing rows keep their places.
            R.string.keypad_menu_contact_file_app to { showContactFileApp() },
            // HTML file app keeps Contact file app company
            // at the end of File apps: how many apps could
            // open an HTML file, whether MuseFlip is
            // among them and where an HTML file would
            // open, instead of a downloaded or shared
            // HTML file landing nowhere or in the
            // wrong app with no way to see which default
            // did it. Existing rows keep their places.
            R.string.keypad_menu_html_file_app to { showHtmlFileApp() },
            // APK file app keeps HTML file app company
            // at the end of File apps: how many apps could
            // open an APK file, whether MuseFlip is
            // among them and where an APK file would
            // open, instead of a downloaded update
            // landing nowhere or in the wrong app with no
            // way to see which default did it. Existing rows
            // keep their places.
            R.string.keypad_menu_apk_file_app to { showApkFileApp() },
            // Notifications leads App services, the group the
            // service-status rows moved to when App and account
            // filled again: whether MuseFlip may post
            // notifications at all, how loudly, and how many of
            // its notification channels are silenced, instead
            // of a reply alert that never comes and no way to
            // see which switch did it. Existing rows keep
            // their places.
            R.string.keypad_menu_notifications to { showNotifications() },
            // Links open in keeps Notifications company at the
            // end of App services: where a Muse link and a
            // web link tapped in another app would open, and
            // how many apps could take a Muse link, instead
            // of a link landing in the wrong app and no way
            // to see which default did it. Existing rows keep
            // their places.
            R.string.keypad_menu_links_open_in to { showLinksOpenIn() },
            // Voice services keeps Links open in company at the
            // end of App services: whether this phone offers
            // speech recognition and text-to-speech at all, and
            // whether MuseFlip may use the microphone, instead
            // of a dead Call key and no way to tell a missing
            // service from a refused permission. Existing rows
            // keep their places.
            R.string.keypad_menu_voice_services to { showVoiceServices() },
            // Sharing keeps Voice services company at the end of
            // App services: how many apps could take shared
            // text or an image, and whether MuseFlip itself can
            // receive them, instead of a share sheet that comes
            // up empty or missing MuseFlip with no way to see
            // why. Existing rows keep their places.
            R.string.keypad_menu_sharing to { showSharing() },
            // Clipboard keeps Sharing company at the end of
            // App services: whether anything is waiting to
            // paste, how many pieces, and whether text, an
            // image or a link is among them, instead of Paste
            // doing nothing and no way to tell an empty
            // clipboard from one holding only an image.
            // Existing rows keep their places.
            R.string.keypad_menu_clipboard to { showClipboard() },
            // Autofill keeps Clipboard company at the end of
            // App services: whether this phone has autofill,
            // whether it is turned on and whether a filling
            // service is chosen, instead of sign-in boxes that
            // never offer to fill and no way to tell a missing
            // service from one never chosen. Existing rows
            // keep their places.
            R.string.keypad_menu_autofill to { showAutofill() },
            // File picker keeps Autofill company at the end of
            // App services: how many apps could pick an
            // image or any file, save a file, or take a photo
            // for an attachment, instead of Attach coming up
            // empty and no way to tell a missing picker from
            // a page that never asked. Existing rows keep
            // their places.
            R.string.keypad_menu_file_picker to { showFilePicker() },
            // Printing keeps File picker company at the end of
            // App services: whether this phone has printing,
            // how many print services it has and whether a
            // MuseFlip print job is still going, instead of a
            // print that never comes out and no way to tell a
            // missing service from a job still waiting.
            // Existing rows keep their places.
            R.string.keypad_menu_printing to { showPrinting() },
            // Spell checker keeps Printing company at the end
            // of App services: whether spell checking is
            // turned on, whether a checker is chosen and how
            // many checker services there are, instead of
            // words never being checked and no way to tell a
            // missing checker from one never chosen.
            // Existing rows keep their places.
            R.string.keypad_menu_spell_checker to { showSpellChecker() },
            // Text selection keeps Spell checker company at the
            // end of App services: how many apps could take
            // selected text, and whether MuseFlip is among
            // them, instead of a selection menu missing an app
            // and no way to see why. Existing rows keep their
            // places.
            R.string.keypad_menu_text_selection to { showTextSelection() },
            // Home screen keeps Text selection company at the
            // end of App services: how many apps could be the
            // home screen, whether MuseFlip is among them and
            // where the Home key goes, instead of a Home press
            // landing somewhere unexpected and no way to see
            // which default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_home_screen to { showHomeScreen() },
            // Email app keeps Home screen company at the end
            // of App services: how many apps could write an
            // email, whether MuseFlip is among them and
            // where an email address tapped in a reply
            // would open, instead of a tap landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_email_app to { showEmailApp() },
            // Phone app keeps Email app company at the end
            // of App services: how many apps could dial a
            // phone number, whether MuseFlip is among them
            // and where a phone number tapped in a reply
            // would open, instead of a tap landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_phone_app to { showPhoneApp() },
            // Text message app keeps Phone app company at the
            // end of App services: how many apps could write
            // a text message, whether MuseFlip is among them
            // and where a text-message link tapped in a reply
            // would open, instead of a tap landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_text_message_app to { showTextMessageApp() },
            // Maps app keeps Text message app company at the
            // end of App services: how many apps could show
            // a place on a map, whether MuseFlip is among
            // them and where a place link tapped in a reply
            // would open, instead of a tap landing nowhere
            // or in the wrong app with no way to see which
            // default did it. Existing rows keep their
            // places.
            R.string.keypad_menu_maps_app to { showMapsApp() },
            // Storage used leads Phone and system, the group the
            // phone-status rows moved to when App and account
            // filled: how much room the app files and cache
            // take on a phone that is always nearly full, beside the
            // Clear page cache row that frees part of it. Existing
            // rows keep their places.
            R.string.keypad_menu_storage to { showStorageUsed() },
            // Permissions keeps Storage used company at the end of
            // Phone and system: whether the microphone, camera,
            // Download folder and installing updates are allowed,
            // instead of a dead voice button and a hunt through
            // Android Settings to learn why. Existing rows keep
            // their places.
            R.string.keypad_menu_permissions to { showPermissions() },
            // Connection keeps Permissions company at the end of
            // Phone and system: whether this phone is on Wi-Fi,
            // mobile data, Ethernet or a VPN, whether Android has
            // checked that connection reaches the internet, and
            // what metered, Data Saver and airplane mode are
            // doing, instead of a page that just will not load.
            // Existing rows keep their places.
            R.string.keypad_menu_connection to { showConnection() },
            // Battery keeps Connection company at the end of App
            // and account: how much charge is left, whether it is
            // charging and from what, battery health and
            // temperature, and what Battery Saver is doing,
            // instead of a phone dying mid-reply with no warning
            // read. Existing rows keep their places.
            R.string.keypad_menu_battery to { showBattery() },
            // Screen keeps Battery company at the end of App and
            // account: the size and density pages are laid out
            // for, brightness and how soon the screen sleeps,
            // instead of guessing why text wraps or the display
            // goes dark mid-reply. Existing rows keep their
            // places.
            R.string.keypad_menu_screen to { showScreen() },
            // Sound keeps Screen company at the end of App and
            // account: ringer mode, Do Not Disturb, the volume
            // levels and where sound is going, instead of a
            // silent phone and a guess at which switch did it.
            // Existing rows keep their places.
            R.string.keypad_menu_sound to { showSound() },
            // Date and time keeps Sound company at the end of App
            // and account: what the phone thinks the time and time
            // zone are, and whether they set themselves, instead of
            // a sign-in or a message time that makes no sense and
            // no way to see why. Existing rows keep their places.
            R.string.keypad_menu_datetime to { showDateTime() },
            // Language and keyboard keeps Date and time company at
            // the end of Phone and system: the phone language, the
            // keyboard in use and the built-in keypad kind, instead
            // of typing that comes out wrong with no way to see
            // which keyboard or language is in force. Existing rows
            // keep their places.
            R.string.keypad_menu_language to { showLanguageKeyboard() },
            // Memory keeps Language and keyboard company at the end
            // of App and account: how much memory the phone has and
            // has free, whether Android calls it low, and how much
            // room MuseFlip itself has, instead of a page that
            // reloads or closes with no way to see memory was why.
            // Existing rows keep their places.
            R.string.keypad_menu_memory to { showMemory() },
            // Accessibility keeps Memory company at the end of App
            // and account: whether accessibility is on, how many
            // services are turned on and what display and touch
            // helpers are in force, instead of speech, a moving
            // highlight or inverted colours with no way to see
            // which switch did it. Existing rows keep their
            // places.
            R.string.keypad_menu_accessibility to { showAccessibility() },
            // Sensors keeps Accessibility company at the end of
            // Phone and system: which kinds of sensor this phone
            // is fitted with, instead of a page or an app waiting
            // on motion, light or steps that can never come.
            // Existing rows keep their places.
            R.string.keypad_menu_sensors to { showSensors() },
            // Location keeps Sensors company at the end of
            // Phone and system: whether location is on and
            // which providers this phone has, instead of a
            // page asking for a place and no way to see why
            // nothing comes. Existing rows keep their places.
            R.string.keypad_menu_location to { showLocation() },
            // Security keeps Location company at the end of
            // Phone and system: whether a screen lock is set,
            // whether fingerprint, face or iris unlock hardware
            // is fitted, and whether phone storage is encrypted,
            // instead of handing the phone over on a guess.
            // Existing rows keep their places.
            R.string.keypad_menu_security to { showSecurity() },
            // Bluetooth keeps Security company at the end of
            // Phone and system: whether Bluetooth and its Low
            // Energy kind are fitted and whether Bluetooth is
            // on, instead of a headset or keyboard that will
            // not connect and no way to see which switch did
            // it. Existing rows keep their places.
            R.string.keypad_menu_bluetooth to { showBluetooth() },
            // Camera keeps Bluetooth company at the end of
            // Phone and system: how many cameras this phone
            // has and whether a front camera, flash and
            // autofocus are fitted, instead of an Attach
            // photo that fails and no way to see whether
            // the camera or the permission is why.
            // Existing rows keep their places.
            R.string.keypad_menu_camera to { showCamera() },
        )
        // One hundred and sixty-four rows, plus up to three that only appear while
        // they apply (Clear find, Reset text size, Stop loading), was
        // one long D-pad walk even with wrap and paging. The first
        // nine everyday rows stay exactly where they were, numbered,
        // so number-key habits keep working; everything after them
        // sits in twelve groups, so the main menu is twenty-one rows and no
        // group is longer than fifteen. Picking a leaf row remembers
        // it (see lastMenuRow): the menu reopens on its group and the
        // group reopens on the row, so a repeat action is Center
        // three times, not another walk. If that row is gone — Clear
        // find after its highlights were cleared, Stop loading after
        // the load ended, Reset text size after it did its job — the
        // group lands on the row it hung off instead of the top, and
        // a flipped toggle (Save/Remove, Desktop/Mobile, Images,
        // screen) lands on its other flavour, which is the same row
        // wearing its new name. See menuRowCandidates.
        val leaves = entries.map { entry ->
            entry.first to {
                lastMenuRow = entry.first
                entry.second()
            }
        }
        val everyday = leaves.take(9)
        val rest = leaves.drop(9)
        fun group(
            title: Int,
            vararg labels: Int,
        ): Pair<Int, List<Pair<Int, () -> Unit>>> =
            title to rest.filter { it.first in labels }
        val groups = mutableListOf(
            group(
                R.string.keypad_menu_group_reply,
                R.string.keypad_menu_attach,
                R.string.keypad_menu_stop_response,
                R.string.keypad_menu_regenerate,
                R.string.keypad_menu_edit_last,
                R.string.keypad_menu_copy_reply,
                R.string.keypad_menu_read_reply,
                R.string.keypad_menu_like_reply,
                R.string.keypad_menu_dislike_reply,
                R.string.keypad_menu_share_reply,
                R.string.keypad_menu_more_reply,
                R.string.keypad_menu_continue_reply,
                R.string.keypad_menu_copy_code,
                R.string.keypad_menu_copy_table,
                R.string.keypad_menu_copy_list,
                R.string.keypad_menu_copy_quote,
            ),
            group(
                R.string.keypad_menu_group_reading,
                R.string.keypad_menu_prev_message,
                R.string.keypad_menu_next_message,
                R.string.keypad_menu_prev_heading,
                R.string.keypad_menu_next_heading,
                R.string.keypad_menu_prev_code,
                R.string.keypad_menu_next_code,
                R.string.keypad_menu_prev_table,
                R.string.keypad_menu_next_table,
                R.string.keypad_menu_prev_list,
                R.string.keypad_menu_next_list,
                R.string.keypad_menu_reading_position,
                R.string.keypad_menu_find,
                R.string.keypad_menu_find_clear,
                R.string.keypad_menu_bottom,
                R.string.keypad_menu_top,
            ),
            group(
                R.string.keypad_menu_group_editing,
                R.string.keypad_menu_select_all,
                R.string.keypad_menu_cut,
                R.string.keypad_menu_undo,
                R.string.keypad_menu_redo,
                R.string.keypad_menu_prev_field,
                R.string.keypad_menu_next_field,
                R.string.keypad_menu_caret_start,
                R.string.keypad_menu_caret_end,
                R.string.keypad_menu_caret_prev_word,
                R.string.keypad_menu_caret_next_word,
                R.string.keypad_menu_delete_prev_word,
                R.string.keypad_menu_delete_next_word,
                R.string.keypad_menu_select_prev_word,
                R.string.keypad_menu_select_next_word,
                R.string.keypad_menu_select_line,
            ),
            // The player rows outgrew Reading and finding (fifteen
            // rows with the conditional Clear find, at the cap), so
            // they sit in their own group. It goes after Editing so
            // the main-menu keys people already have (0 Reply
            // actions, * Reading and finding, # Editing) stay put.
            group(
                R.string.keypad_menu_group_player,
                R.string.keypad_menu_media_play_pause,
                R.string.keypad_menu_media_back,
                R.string.keypad_menu_media_forward,
                R.string.keypad_menu_media_mute,
                R.string.keypad_menu_media_volume_up,
                R.string.keypad_menu_media_volume_down,
                R.string.keypad_menu_media_speed,
                R.string.keypad_menu_media_restart,
                R.string.keypad_menu_media_loop,
                R.string.keypad_menu_media_captions,
                R.string.keypad_menu_media_fullscreen,
                R.string.keypad_menu_media_position,
                R.string.keypad_menu_media_chapter,
                R.string.keypad_menu_media_chapter_prev,
                R.string.keypad_menu_media_end,
            ),
            group(
                R.string.keypad_menu_group_view,
                R.string.keypad_menu_zoom_in,
                R.string.keypad_menu_zoom_out,
                R.string.keypad_menu_text_larger,
                R.string.keypad_menu_text_smaller,
                R.string.keypad_menu_text_reset,
                R.string.keypad_menu_desktop_site,
                R.string.keypad_menu_mobile_site,
                R.string.keypad_menu_images_off,
                R.string.keypad_menu_images_on,
                R.string.keypad_menu_dark_on,
                R.string.keypad_menu_dark_off,
                R.string.keypad_menu_screen_on,
                R.string.keypad_menu_screen_off,
                R.string.keypad_menu_bars_hide,
                R.string.keypad_menu_bars_show,
                R.string.keypad_menu_fit_width_on,
                R.string.keypad_menu_fit_width_off,
                R.string.keypad_menu_autoplay_on,
                R.string.keypad_menu_autoplay_off,
                R.string.keypad_menu_popup_windows_on,
                R.string.keypad_menu_popup_windows_off,
                R.string.keypad_menu_scroll_bars_on,
                R.string.keypad_menu_scroll_bars_off,
                R.string.keypad_menu_edge_glow_on,
                R.string.keypad_menu_edge_glow_off,
            ),
            group(
                R.string.keypad_menu_group_page,
                R.string.keypad_menu_reload,
                R.string.keypad_menu_stop_loading,
                R.string.keypad_menu_home,
                R.string.keypad_menu_forward,
                R.string.keypad_menu_history,
                R.string.keypad_menu_clear_history,
                R.string.keypad_menu_save_page,
                R.string.keypad_menu_remove_saved,
                R.string.keypad_menu_saved_pages,
                R.string.keypad_menu_go_address,
                R.string.keypad_menu_address,
                R.string.keypad_menu_browser,
                R.string.keypad_menu_link,
                R.string.keypad_menu_downloads,
                R.string.keypad_menu_print,
            ),
            group(
                R.string.keypad_menu_group_app,
                R.string.keypad_menu_clear_cache,
                R.string.keypad_menu_sign_out,
                R.string.keypad_menu_settings,
                R.string.keypad_menu_help,
                R.string.keypad_menu_app_details,
            ),
            // The phone-status rows outgrew App and account
            // (fifteen rows, at the cap), so they sit in their
            // own group. It goes last so every group already on
            // the main menu keeps its place and its key.
            group(
                R.string.keypad_menu_group_phone,
                R.string.keypad_menu_storage,
                R.string.keypad_menu_permissions,
                R.string.keypad_menu_connection,
                R.string.keypad_menu_battery,
                R.string.keypad_menu_screen,
                R.string.keypad_menu_sound,
                R.string.keypad_menu_datetime,
                R.string.keypad_menu_language,
                R.string.keypad_menu_memory,
                R.string.keypad_menu_accessibility,
                R.string.keypad_menu_sensors,
                R.string.keypad_menu_location,
                R.string.keypad_menu_security,
                R.string.keypad_menu_bluetooth,
                R.string.keypad_menu_camera,
            ),
            // The service-status rows outgrew App and account
            // (fifteen rows, at the cap again), so they sit in
            // their own group. It goes last so every group
            // already on the main menu keeps its place and
            // its key.
            group(
                R.string.keypad_menu_group_services,
                R.string.keypad_menu_notifications,
                R.string.keypad_menu_links_open_in,
                R.string.keypad_menu_voice_services,
                R.string.keypad_menu_sharing,
                R.string.keypad_menu_clipboard,
                R.string.keypad_menu_autofill,
                R.string.keypad_menu_file_picker,
                R.string.keypad_menu_printing,
                R.string.keypad_menu_spell_checker,
                R.string.keypad_menu_text_selection,
                R.string.keypad_menu_home_screen,
                R.string.keypad_menu_email_app,
                R.string.keypad_menu_phone_app,
                R.string.keypad_menu_text_message_app,
                R.string.keypad_menu_maps_app,
            ),
            // The file-type app rows outgrew App and account
            // (fifteen rows, at the cap once more), so they
            // sit in their own group. It goes last so every
            // group already on the main menu keeps its place
            // and its key.
            group(
                R.string.keypad_menu_group_file_apps,
                R.string.keypad_menu_pdf_app,
                R.string.keypad_menu_image_app,
                R.string.keypad_menu_audio_app,
                R.string.keypad_menu_video_app,
                R.string.keypad_menu_text_file_app,
                R.string.keypad_menu_archive_app,
                R.string.keypad_menu_ebook_app,
                R.string.keypad_menu_spreadsheet_app,
                R.string.keypad_menu_document_app,
                R.string.keypad_menu_presentation_app,
                R.string.keypad_menu_csv_app,
                R.string.keypad_menu_calendar_file_app,
                R.string.keypad_menu_contact_file_app,
                R.string.keypad_menu_html_file_app,
                R.string.keypad_menu_apk_file_app,
            ),
            // The device-app rows (which app answers for the
            // calendar, camera, pickers and the like) filled App
            // and account to the fifteen-row cap, and the last of
            // them sat past the twelfth row, where no number key
            // reaches. They sit in their own group now, in the
            // same order, so every one of them carries a key and
            // App and account is back to its five core rows. The
            // group goes last so every group already on the main
            // menu keeps its place and its key.
            group(
                R.string.keypad_menu_group_device_apps,
                R.string.keypad_menu_calendar_app,
                R.string.keypad_menu_alarm_app,
                R.string.keypad_menu_timer_app,
                R.string.keypad_menu_voice_recorder_app,
                R.string.keypad_menu_camera_app,
                R.string.keypad_menu_video_camera_app,
                R.string.keypad_menu_gallery_app,
                R.string.keypad_menu_file_picker_app,
                R.string.keypad_menu_document_picker_app,
                R.string.keypad_menu_folder_picker_app,
            ),
            // The later device-app rows (music through app
            // store) filled Device apps to the fifteen-row
            // cap, leaving no room for the weather row, so
            // they sit in their own group now, in the same
            // order, with Weather app at its end. The group
            // goes last so every group already on the main
            // menu keeps its place and its key.
            group(
                R.string.keypad_menu_group_more_device_apps,
                R.string.keypad_menu_music_app,
                R.string.keypad_menu_calculator_app,
                R.string.keypad_menu_contacts_app,
                R.string.keypad_menu_browser_app,
                R.string.keypad_menu_store_app,
                R.string.keypad_menu_weather_app,
                R.string.keypad_menu_fitness_app,
                R.string.keypad_menu_files_app,
                R.string.keypad_menu_web_search_app,
                R.string.keypad_menu_assist_app,
                R.string.keypad_menu_voice_command_app,
                R.string.keypad_menu_messaging_app,
                R.string.keypad_menu_dictionary_app,
                R.string.keypad_menu_translate_app,
            ),
        )
        // A row added later without a group must not become
        // unreachable: anything ungrouped lands in the last group.
        val grouped = groups.flatMap { it.second }.map { it.first }.toSet()
        val ungrouped = rest.filter { it.first !in grouped }
        if (ungrouped.isNotEmpty()) {
            val last = groups.last()
            groups[groups.lastIndex] = last.first to (last.second + ungrouped)
        }
        val top = everyday + groups.map { (title, rows) ->
            title to {
                showMenuList(title, rows, startRowIn(rows)) { showMenu() }
            }
        }
        val candidates = menuRowCandidates()
        val everydayRow = candidates
            .map { candidate -> everyday.indexOfFirst { it.first == candidate } }
            .firstOrNull { it >= 0 }
        val groupRow = candidates
            .map { candidate ->
                groups.indexOfFirst { group ->
                    group.second.any { it.first == candidate }
                }
            }
            .firstOrNull { it >= 0 }
        val startRow = everydayRow
            ?: groupRow?.let { everyday.size + it }
            ?: 0
        showMenuList(R.string.keypad_menu_title, top, startRow)
    }

    /**
     * Where the menu should land for the row picked last: the row
     * itself first, then the row to settle for when it is not there —
     * the other flavour of a flipped toggle, or the row a vanished
     * conditional row hung off.
     */
    private fun menuRowCandidates(): List<Int> =
        listOf(lastMenuRow) + when (lastMenuRow) {
            R.string.keypad_menu_find_clear ->
                listOf(R.string.keypad_menu_find)
            R.string.keypad_menu_stop_loading ->
                listOf(R.string.keypad_menu_reload)
            R.string.keypad_menu_text_reset ->
                listOf(R.string.keypad_menu_text_larger)
            R.string.keypad_menu_save_page -> listOf(
                R.string.keypad_menu_remove_saved,
                R.string.keypad_menu_saved_pages,
            )
            R.string.keypad_menu_remove_saved -> listOf(
                R.string.keypad_menu_save_page,
                R.string.keypad_menu_saved_pages,
            )
            R.string.keypad_menu_desktop_site ->
                listOf(R.string.keypad_menu_mobile_site)
            R.string.keypad_menu_mobile_site ->
                listOf(R.string.keypad_menu_desktop_site)
            R.string.keypad_menu_images_off ->
                listOf(R.string.keypad_menu_images_on)
            R.string.keypad_menu_images_on ->
                listOf(R.string.keypad_menu_images_off)
            R.string.keypad_menu_dark_on ->
                listOf(R.string.keypad_menu_dark_off)
            R.string.keypad_menu_dark_off ->
                listOf(R.string.keypad_menu_dark_on)
            R.string.keypad_menu_screen_on ->
                listOf(R.string.keypad_menu_screen_off)
            R.string.keypad_menu_screen_off ->
                listOf(R.string.keypad_menu_screen_on)
            R.string.keypad_menu_bars_hide ->
                listOf(R.string.keypad_menu_bars_show)
            R.string.keypad_menu_bars_show ->
                listOf(R.string.keypad_menu_bars_hide)
            R.string.keypad_menu_fit_width_on ->
                listOf(R.string.keypad_menu_fit_width_off)
            R.string.keypad_menu_fit_width_off ->
                listOf(R.string.keypad_menu_fit_width_on)
            R.string.keypad_menu_autoplay_on ->
                listOf(R.string.keypad_menu_autoplay_off)
            R.string.keypad_menu_autoplay_off ->
                listOf(R.string.keypad_menu_autoplay_on)
            R.string.keypad_menu_popup_windows_on ->
                listOf(R.string.keypad_menu_popup_windows_off)
            R.string.keypad_menu_popup_windows_off ->
                listOf(R.string.keypad_menu_popup_windows_on)
            R.string.keypad_menu_scroll_bars_on ->
                listOf(R.string.keypad_menu_scroll_bars_off)
            R.string.keypad_menu_scroll_bars_off ->
                listOf(R.string.keypad_menu_scroll_bars_on)
            R.string.keypad_menu_edge_glow_on ->
                listOf(R.string.keypad_menu_edge_glow_off)
            R.string.keypad_menu_edge_glow_off ->
                listOf(R.string.keypad_menu_edge_glow_on)
            else -> emptyList()
        }

    /** Row a group opens on: the last-picked row if it lives here. */
    private fun startRowIn(rows: List<Pair<Int, () -> Unit>>): Int =
        menuRowCandidates()
            .map { candidate -> rows.indexOfFirst { it.first == candidate } }
            .firstOrNull { it >= 0 }
            ?: 0

    /**
     * One menu list, main or group: the first twelve rows carry their
     * keypad shortcut (1-9, then 0, *, # — see listShortcutLabel),
     * that key picks at once, D-pad wraps and pages (focusListItem),
     * and Back — right softkey included, since RIGHT is Back on this
     * phone — cancels. A group's cancel returns to the main menu
     * instead of dropping the user back on the page mid-errand.
     */
    private fun showMenuList(
        title: Int,
        entries: List<Pair<Int, () -> Unit>>,
        startRow: Int,
        onBack: (() -> Unit)? = null,
    ) {
        // The menu is the way to everything on this phone, so it must
        // fail soft at both ends: showing it can throw if the window
        // went away under the softkey press (BadTokenException), and
        // a row action that throws — Settings failing to start, a
        // WebView call on a torn-down page — must say so and leave
        // the user on the page, not close the app with the menu.
        if (activity.isFinishing || activity.isDestroyed) return
        fun pick(which: Int) {
            val entry = entries.getOrNull(which) ?: return
            try {
                entry.second()
            } catch (t: Throwable) {
                Log.e(SiteConfig.LOG_TAG, "menu action failed", t)
                toast(activity.getString(R.string.keypad_menu_failed))
            }
        }
        try {
            val items = numberedListItems(entries.map { activity.getString(it.first) })
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setItems(items) { _, which -> pick(which) }
                .show()
            if (onBack != null) {
                dialog.setOnCancelListener {
                    try {
                        onBack.invoke()
                    } catch (t: Throwable) {
                        Log.e(SiteConfig.LOG_TAG, "menu return failed", t)
                        toast(activity.getString(R.string.keypad_menu_failed))
                    }
                }
            }
            dialog.pickListRowByKey(entries.size) { which -> pick(which) }
            dialog.focusListItem(startRow)
        } catch (t: Throwable) {
            Log.e(SiteConfig.LOG_TAG, "menu failed to open", t)
            toast(activity.getString(R.string.keypad_menu_failed))
        }
    }

    /**
     * Alt+Left: history Back on the visible page. A popup with no
     * history of its own closes, like the right softkey; the main
     * page at the start of its history says so instead of exiting —
     * leaving the app stays the right softkey's job alone.
     */
    private fun backPage() {
        val webView = activeView() ?: return
        when {
            webView.canGoBack() -> webView.goBack()
            activity.popups.hasOpenPopup() -> activity.handleBackKey()
            else -> toast(activity.getString(R.string.keypad_no_back))
        }
    }

    /** Menu Forward for the visible page; says so when there is nowhere ahead. */
    private fun forwardPage() {
        val webView = activeView() ?: return
        if (webView.canGoForward()) {
            webView.goForward()
        } else {
            toast(activity.getString(R.string.keypad_no_forward))
        }
    }

    /**
     * Menu Page history for the visible page: every back/forward entry in
     * order, current page marked and focused, Center jumps straight there
     * instead of stepping Back/Forward page by page. Chat pages often all
     * carry the same title, so a repeated title gets its address appended
     * to tell the rows apart; a page with no title shows its address.
     */
    private fun showHistory() {
        val webView = activeView() ?: return
        val history = webView.copyBackForwardList()
        if (history.size <= 1) {
            toast(activity.getString(R.string.keypad_history_none))
            return
        }
        val current = history.currentIndex.coerceIn(0, history.size - 1)
        val titles = (0 until history.size).map { index ->
            history.getItemAtIndex(index)?.title
                ?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        }
        val urls = (0 until history.size).map { index ->
            history.getItemAtIndex(index)?.url.orEmpty()
        }
        // Numbered like the menu (1-9, 0, *, #): jumping several pages
        // back is the whole point of this list, and it had no shortcut
        // but a D-pad walk from the current row.
        val items = numberedListItems(titles.mapIndexed { index, title ->
            val address = shortAddress(urls[index])
            val label = when {
                title.isEmpty() ->
                    address.ifEmpty { activity.getString(R.string.keypad_history_untitled) }
                titles.count { it == title } > 1 && address.isNotEmpty() ->
                    "$title — $address"
                else -> title
            }
            if (index == current) {
                activity.getString(R.string.keypad_history_current, label)
            } else {
                label
            }
        })
        fun pick(which: Int) {
            val delta = which - current
            when {
                delta == 0 ->
                    toast(activity.getString(R.string.keypad_history_here))
                // The page can navigate itself under the open dialog;
                // jumping by a stale offset would land somewhere the
                // row never named, so re-check before moving.
                webView.parent == null || !historyStillMatches(webView, urls, current) ->
                    toast(activity.getString(R.string.keypad_history_changed))
                else -> {
                    if (findView === webView) clearFind()
                    webView.goBackOrForward(delta)
                }
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_history)
            .setItems(items) { _, which -> pick(which) }
            .showOrNull() ?: run { dialogFailed(); return }
        dialog.pickListRowByKey(items.size) { which -> pick(which) }
        dialog.focusListItem(current)
    }

    /** True while the visible page's history is still the list shown. */
    private fun historyStillMatches(
        webView: WebView,
        urls: List<String>,
        current: Int,
    ): Boolean {
        val now = webView.copyBackForwardList()
        if (now.size != urls.size || now.currentIndex != current) return false
        return urls.indices.all { index ->
            now.getItemAtIndex(index)?.url.orEmpty() == urls[index]
        }
    }

    /** Address short enough for one history row: no scheme, no query. */
    private fun shortAddress(url: String): String {
        val bare = url.substringBefore('?').substringBefore('#')
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("www.").trimEnd('/')
        return if (bare.length <= 48) bare else bare.take(47) + "…"
    }

    /**
     * Find in page without Ctrl+F: type the words, matches highlight on
     * the visible page, then # and * step through them (see [findView]).
     */
    private fun findInPage() {
        val webView = activeView() ?: return
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.keypad_find_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(pad, pad, pad, pad)
            // D-pad Down from the field lands on the dialog's Find button.
            nextFocusDownId = android.R.id.button1
        }
        // One submit path for the Find button and Enter in the field
        // (the field declares IME_ACTION_SEARCH, which did nothing
        // without a listener). Enter with an empty field keeps the
        // dialog open so the words can still be typed; the button
        // dismisses either way, as before.
        var submitted = false
        fun submitFind(dismiss: () -> Unit) {
            if (submitted) return
            val query = input.text.toString().trim()
            if (query.isEmpty()) {
                toast(activity.getString(R.string.keypad_find_empty))
            } else {
                submitted = true
                dismiss()
                startFind(webView, query)
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_find)
            .setView(input)
            .setPositiveButton(R.string.keypad_find_search) { _, _ -> submitFind {} }
            .setNegativeButton(android.R.string.cancel, null)
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        input.onEnterSubmit { submitFind { runCatching { dialog.dismiss() } } }
        // Typing is the point: focus the field, not the button, and bind
        // the IME to it the same way the composer path does.
        input.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(input)
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun startFind(webView: WebView, query: String) {
        clearFind()
        webView.setFindListener { _, numberOfMatches, isDoneCounting ->
            if (!isDoneCounting) return@setFindListener
            // The searched popup may have closed while counting.
            if (webView.parent == null) {
                webView.setFindListener(null)
                return@setFindListener
            }
            // One-shot: findNext would re-enter this listener, so drop it
            // before the user starts stepping with #/*.
            webView.setFindListener(null)
            if (numberOfMatches == 0) {
                webView.clearMatches()
                toast(activity.getString(R.string.keypad_find_none))
            } else {
                findView = webView
                toast(
                    activity.getString(R.string.keypad_find_matches, numberOfMatches)
                )
            }
        }
        webView.findAllAsync(query)
    }

    /** Drops find highlights and hands # and * back to typing. */
    private fun clearFind() {
        findView?.clearMatches()
        findView = null
    }

    /** Image share/save without long-press: focused/largest visible image. */
    private fun imageActionsFromMenu() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.currentImageSrc();") { value ->
            val src = parseJsString(value)
            if (src.isNullOrEmpty()) {
                toast(activity.getString(R.string.keypad_no_image))
            } else {
                imageActions.showDialog(src)
            }
        }
    }

    /**
     * Menu Copy highlighted: the keypad replacement for long-press copy.
     * While typing, it copies the selection in the box, or the whole
     * draft when nothing is selected — the orange highlight is gone
     * then, so without this the draft was unreachable until the user
     * left the box and highlighted it again. Otherwise a highlighted
     * link/image copies its address and anything else copies its text
     * (a button label). Nothing to copy says so instead of copying air.
     */
    private fun copyHighlighted() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.highlightedCopy();") { value ->
            val result = parseJsString(value)
            val isLink = result != null && result.startsWith("link:")
            val payload = when {
                result == null -> null
                isLink -> result.removePrefix("link:")
                result.startsWith("text:") -> result.removePrefix("text:")
                else -> null
            }
            when {
                payload.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_nothing_to_copy))
                activity.copyText(payload) -> toast(
                    activity.getString(
                        if (isLink) R.string.keypad_copied_link
                        else R.string.keypad_copied_text
                    )
                )
                else -> toast(activity.getString(R.string.keypad_copy_failed))
            }
        }
    }

    /**
     * Menu Paste: the keypad replacement for long-press paste. The text
     * goes into the box being typed in, else the highlighted box, else
     * the composer (or a sign-in field) on the visible page, at the
     * caret, replacing any selection there. An empty clipboard and a
     * page with no box to paste into both say so instead of failing
     * silently. JSONObject.quote makes the clipboard text a safe JS
     * string literal whatever quotes or newlines it carries.
     */
    private fun pasteFromClipboard() {
        val webView = activeView() ?: return
        val read = activity.readClipboard()
        val text = read.text
        if (text.isNullOrEmpty()) {
            toast(
                activity.getString(
                    if (read.tooLong) R.string.keypad_clipboard_too_long
                    else R.string.keypad_clipboard_empty
                )
            )
            return
        }
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.pasteText(" + JSONObject.quote(text) + ");"
        ) { value ->
            when (parseJsString(value)) {
                "pasted" -> {
                    clearFind()
                    showKeyboard()
                    toast(activity.getString(R.string.keypad_pasted))
                }
                "readonly" -> toast(activity.getString(R.string.keypad_paste_readonly))
                else -> toast(activity.getString(R.string.keypad_no_paste_box))
            }
        }
    }

    /**
     * Menu Select all text: the third long-press staple, beside Copy
     * highlighted and Paste. Selects everything in the box being typed
     * in, else the highlighted box, else the composer (or a sign-in
     * field) on the visible page, so Copy highlighted then copies the
     * selection, typing replaces it, and the clear key deletes it —
     * clearing a long draft key by key on a keypad is the alternative.
     * An empty box and a page with no box both say so.
     */
    private fun selectAllText() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.selectAllText();"
        ) { value ->
            when (parseJsString(value)) {
                "selected" -> {
                    clearFind()
                    showKeyboard()
                    toast(activity.getString(R.string.keypad_selected_all))
                }
                "empty" -> toast(activity.getString(R.string.keypad_select_empty))
                else -> toast(activity.getString(R.string.keypad_no_text_box))
            }
        }
    }

    /**
     * Menu Cut text: the last long-press staple, beside Select all.
     * Cuts the selection in the box being typed in (or the highlighted
     * box), or the whole draft when nothing is selected, so a draft
     * can be moved instead of retyped. Unlike Paste it never falls
     * back to the composer on its own: cutting is destructive, so the
     * box has to be the one the user is in or has highlighted, and a
     * password field is refused outright rather than put on the
     * clipboard. Two phases on purpose: the helper hands the text
     * over first and only deletes it in confirmCut, after the
     * clipboard has accepted it, so a failed copy loses nothing.
     */
    private fun cutText() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.cutText();"
        ) { value ->
            val result = parseJsString(value)
            val payload = result?.takeIf { it.startsWith("text:") }
                ?.removePrefix("text:")
            when {
                result == "readonly" ->
                    toast(activity.getString(R.string.keypad_paste_readonly))
                result == "password" ->
                    toast(activity.getString(R.string.keypad_cut_password))
                result == "empty" ->
                    toast(activity.getString(R.string.keypad_cut_empty))
                payload.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_cut_none))
                activity.copyText(payload) -> {
                    webView.evaluateJavascript(
                        HELPER_JS + "\nwindow.__flipgpt.confirmCut();"
                    ) { confirmValue ->
                        if (parseJsString(confirmValue) == "cut") {
                            clearFind()
                            showKeyboard()
                            toast(activity.getString(R.string.keypad_cut_done))
                        } else {
                            toast(activity.getString(R.string.keypad_cut_stale))
                        }
                    }
                }
                else -> {
                    webView.evaluateJavascript(
                        HELPER_JS + "\nwindow.__flipgpt.cancelCut();",
                        null
                    )
                    toast(activity.getString(R.string.keypad_copy_failed))
                }
            }
        }
    }

    /**
     * Menu Undo/Redo edit: no Ctrl+Z on a keypad, and Select all plus
     * the clear key can wipe a long draft in two presses. Acts only on
     * the box being typed in or highlighted (like Cut, no composer
     * fallback — the edit history belongs to a specific box), and says
     * so when there is nothing to take back instead of doing nothing.
     */
    private fun editHistory(redo: Boolean) {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.editHistory(" + redo + ");"
        ) { value ->
            when (parseJsString(value)) {
                "undone", "redone" -> {
                    clearFind()
                    showKeyboard()
                    toast(
                        activity.getString(
                            if (redo) R.string.keypad_redone
                            else R.string.keypad_undone
                        )
                    )
                }
                "readonly" ->
                    toast(activity.getString(R.string.keypad_paste_readonly))
                "nothing" -> toast(
                    activity.getString(
                        if (redo) R.string.keypad_redo_nothing
                        else R.string.keypad_undo_nothing
                    )
                )
                else -> toast(activity.getString(R.string.keypad_undo_none))
            }
        }
    }

    /**
     * Menu Larger/Smaller text: steps the remembered text size and
     * applies it to the main page and every open popup at once, saying
     * the new size (or that it is already at that end). Unlike page
     * zoom it survives restarts, so reading size is set once.
     */
    private fun adjustTextSize(larger: Boolean) {
        val percent = TextSize.step(activity, larger)
        if (percent == null) {
            toast(
                activity.getString(
                    if (larger) R.string.keypad_text_max else R.string.keypad_text_min
                )
            )
            return
        }
        activity.webViewOrNull?.settings?.textZoom = percent
        activity.popups.applyTextZoom(percent)
        toast(activity.getString(R.string.keypad_text_size, percent))
    }

    /**
     * Menu Reset text size (only shown while the size is off normal):
     * straight back to 100% on the main page and every open popup, no
     * reload, so a draft or sign-in survives. The remembered size is
     * reset too — that is the point, since an overshoot otherwise
     * follows every restart until stepped back down by hand.
     */
    private fun resetTextSize() {
        val percent = TextSize.reset(activity)
        activity.webViewOrNull?.settings?.textZoom = percent
        activity.popups.applyTextZoom(percent)
        toast(activity.getString(R.string.keypad_text_reset))
    }

    /**
     * Menu Desktop site / Mobile site: flips the saved user agent,
     * applies it to the main page and every popup, and reloads the main
     * page so the site serves the other form. During a popup it explains
     * instead: swapping the browser identity mid-sign-in can break the
     * chain, and the reload would land on the hidden main page anyway.
     * Find highlights belong to the form being left, so they clear.
     */
    private fun toggleDesktopSite() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val desktop = SiteMode.toggle(activity)
        val userAgent = SiteMode.userAgent(activity)
        val webView = activity.webViewOrNull
        webView?.settings?.userAgentString = userAgent
        activity.popups.applyUserAgent(userAgent)
        if (findView === webView) clearFind()
        webView?.reload()
        toast(
            activity.getString(
                if (desktop) R.string.keypad_desktop_site_on
                else R.string.keypad_desktop_site_off
            )
        )
    }

    /**
     * Menu Images off / Images on: flips the saved choice and applies it
     * to the main page and every popup at once, with no reload either
     * way — turning images back on loads the ones the page deferred, so
     * a draft or half-finished sign-in survives; turning them off stops
     * new pages fetching images, and ones already on screen stay until
     * the next page (the toast says so). Safe during a popup for the
     * same reason, unlike Desktop site.
     */
    private fun togglePageImages() {
        val enabled = PageImages.toggle(activity)
        activity.webViewOrNull?.settings?.loadsImagesAutomatically = enabled
        activity.popups.applyPageImages(enabled)
        toast(
            activity.getString(
                if (enabled) R.string.keypad_images_on
                else R.string.keypad_images_off
            )
        )
    }

    /**
     * Menu Dark pages on / Dark pages off: flips the saved choice
     * and applies it to the main page and every popup at once, with
     * no reload, so a draft or half-finished sign-in survives. A
     * WebView provider that cannot darken pages says so and the
     * choice is not flipped, instead of a row that claims a change
     * nothing on screen made.
     */
    private fun toggleDarkPages() {
        if (!DarkPages.isSupported()) {
            toast(activity.getString(R.string.keypad_dark_unsupported))
            return
        }
        val enabled = DarkPages.toggle(activity)
        activity.webViewOrNull?.settings?.let { settings ->
            DarkPages.applyTo(activity, settings)
        }
        activity.popups.applyDarkPages()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_dark_on
                else R.string.keypad_dark_off
            )
        )
    }

    /**
     * Menu Fit page to width on / Fit page to width off: flips
     * the saved choice and applies it to the main page and every
     * popup at once, with no reload, so a draft or half-finished
     * sign-in survives. A page already loaded keeps the layout
     * it loaded with until it reloads or the next page opens;
     * the toast says so instead of claiming the screen changed.
     */
    private fun toggleFitWidth() {
        val enabled = FitWidth.toggle(activity)
        activity.webViewOrNull?.settings?.let { settings ->
            FitWidth.applyTo(activity, settings)
        }
        activity.popups.applyFitWidth()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_fit_width_on
                else R.string.keypad_fit_width_off
            )
        )
    }

    /**
     * Menu Autoplay media on / Autoplay media off: flips the
     * saved choice and applies it to the main page and every
     * popup at once, with no reload, so a draft or half-finished
     * sign-in survives. Media already playing keeps playing
     * until it is paused; the toast says so instead of claiming
     * the sound stopped.
     */
    private fun toggleAutoplayMedia() {
        val enabled = AutoplayMedia.toggle(activity)
        activity.webViewOrNull?.settings?.let { settings ->
            AutoplayMedia.applyTo(activity, settings)
        }
        activity.popups.applyAutoplayMedia()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_autoplay_on
                else R.string.keypad_autoplay_off
            )
        )
    }

    /**
     * Menu Pop-up windows on / Pop-up windows off: flips the
     * saved choice and applies it to the main page and every
     * popup at once, with no reload, so a draft or half-finished
     * sign-in survives. A window already open stays open until
     * it is closed; the toast says so instead of claiming the
     * screen cleared.
     */
    private fun togglePopupWindows() {
        val enabled = PopupWindows.toggle(activity)
        activity.webViewOrNull?.settings?.let { settings ->
            PopupWindows.applyTo(activity, settings)
        }
        activity.popups.applyPopupWindows()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_popup_windows_on
                else R.string.keypad_popup_windows_off
            )
        )
    }

    /**
     * Menu Scroll bars on / Scroll bars off: flips the saved
     * choice and applies it to the main page and every popup
     * at once, with no reload, so a draft or half-finished
     * sign-in survives. Reading position still names how far
     * through the page the reader is with the bar hidden;
     * the toast says so instead of leaving that to guess.
     */
    private fun toggleScrollBars() {
        val enabled = ScrollBars.toggle(activity)
        activity.webViewOrNull?.let { view ->
            ScrollBars.applyTo(activity, view)
        }
        activity.popups.applyScrollBars()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_scroll_bars_on
                else R.string.keypad_scroll_bars_off
            )
        )
    }

    /**
     * Menu Edge glow on / Edge glow off: flips the saved
     * choice and applies it to the main page and every popup
     * at once, with no reload, so a draft or half-finished
     * sign-in survives. The page stops at the same place
     * either way; only the edge lighting changes, and the
     * toast says so instead of leaving that to guess.
     */
    private fun toggleEdgeGlow() {
        val enabled = EdgeGlow.toggle(activity)
        activity.webViewOrNull?.let { view ->
            EdgeGlow.applyTo(activity, view)
        }
        activity.popups.applyEdgeGlow()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_edge_glow_on
                else R.string.keypad_edge_glow_off
            )
        )
    }

    /**
     * Hard reload (Ctrl+Shift+R, Ctrl+F5, Shift+F5): clear the
     * per-app page cache, then reload the page on screen, so a page
     * stuck on an old version refetches its files instead of serving
     * the saved copies again — the one-press form of Clear page
     * cache followed by Reload, for a keyboard user who already
     * knows the page is stale. Cookies and site data stay, so the
     * sign-in survives; find highlights die with the old page, so
     * they clear first. No page yet says so instead of clearing the
     * cache for nothing.
     */
    private fun hardReload() {
        val webView = activeView()
        if (webView == null) {
            toast(activity.getString(R.string.keypad_cache_unavailable))
            return
        }
        if (findView === webView) clearFind()
        webView.clearCache(true)
        webView.reload()
        toast(activity.getString(R.string.keypad_hard_reload))
    }

    /**
     * Menu Clear page cache: throws away the WebView resource cache
     * (copies of page files kept to load faster), for a page stuck on
     * an old version or to free space on a small phone. The cache is
     * per-app, so one call covers the main page and every popup.
     * Cookies and DOM storage are deliberately untouched — clearing
     * those would sign the user out, and persistent login is the
     * point — and the page on screen is not reloaded, so a draft or
     * half-finished sign-in survives. It asks first, landing D-pad
     * focus on Keep cache: the cost is real (next pages load slower
     * and use more data while the cache rebuilds), so an accidental
     * Center must not spend it.
     */
    private fun clearPageCache() {
        val webView = activeView()
        if (webView == null) {
            toast(activity.getString(R.string.keypad_cache_unavailable))
            return
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_clear_cache)
            .setMessage(R.string.keypad_cache_clear_body)
            .setPositiveButton(R.string.keypad_cache_clear_confirm) { _, _ ->
                webView.clearCache(true)
                toast(activity.getString(R.string.keypad_cache_cleared))
            }
            .setNegativeButton(R.string.keypad_cache_keep, null)
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { button ->
            button.post { button.requestFocus() }
        }
    }

    /**
     * Menu Clear page history: empties the main page's back/forward
     * list, so Page history, Back and Forward have nowhere to walk
     * until the user moves to another page. The privacy tidy-up that
     * does not cost a sign-in: cookies, site data, the page cache,
     * saved pages and downloads are all untouched, and the page on
     * screen is not reloaded, so a draft survives. Sign out remains
     * the row for actually leaving the account. It asks first,
     * landing D-pad focus on Keep history, because the list cannot
     * be rebuilt once cleared and an accidental Center must not
     * spend it. During a popup it explains instead: the history
     * being cleared is the hidden main page's, and clearing under a
     * half-finished sign-in helps nobody. With only the current
     * page in the list there is nothing to clear, and it says so
     * instead of asking a pointless question.
     */
    private fun clearPageHistory() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull
        if (webView == null) {
            toast(activity.getString(R.string.keypad_history_clear_unavailable))
            return
        }
        if (webView.copyBackForwardList().size <= 1) {
            toast(activity.getString(R.string.keypad_history_clear_none))
            return
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_clear_history)
            .setMessage(R.string.keypad_history_clear_body)
            .setPositiveButton(R.string.keypad_history_clear_confirm) { _, _ ->
                webView.clearHistory()
                toast(activity.getString(R.string.keypad_history_cleared))
            }
            .setNegativeButton(R.string.keypad_history_keep, null)
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { button ->
            button.post { button.requestFocus() }
        }
    }

    /**
     * Menu Keep screen on / Let screen sleep: flips the saved choice
     * and applies it to the window at once, no reload, so a draft or
     * sign-in survives either way. Safe during a popup — it is the
     * window, not the page, that stays awake. The toast names the
     * battery cost when turning it on, since a held-awake screen is
     * the one menu toggle that spends power while doing nothing.
     */
    private fun toggleKeepScreenOn() {
        val enabled = KeepScreenOn.toggle(activity)
        activity.applyKeepScreenOn()
        toast(
            activity.getString(
                if (enabled) R.string.keypad_screen_on
                else R.string.keypad_screen_off
            )
        )
    }

    /**
     * Menu Hide phone bars / Show phone bars (F11 on a keyboard):
     * flips the window bars at once, no reload, so a draft or a
     * sign-in survives either way, and safe during a popup for the
     * same reason Keep screen on is. The toast names the way back
     * when hiding, since a screen with no bars and no named exit
     * would read as the phone breaking; a fresh launch always
     * shows the bars again.
     */
    private fun toggleImmersiveBars() {
        val hidden = activity.toggleImmersiveBars()
        toast(
            activity.getString(
                if (hidden) R.string.keypad_bars_hidden
                else R.string.keypad_bars_shown
            )
        )
    }

    /**
     * Menu Sign out: the deliberate way out of a login that is meant
     * to persist. Clearing the app's storage in Android Settings was
     * the only route before, and it also throws away saved pages and
     * every remembered choice; this clears only what holds the
     * sign-in — cookies (Muse and the sign-in providers alike, so a
     * provider cannot silently sign the same account straight back
     * in), DOM storage, saved form entries and HTTP-auth passwords —
     * then loads muse.ai fresh for the next sign-in. Saved pages,
     * downloads, settings and text size stay. Page history clears
     * too, so Back cannot walk into the signed-in pages just left.
     * It asks first, landing D-pad focus on Stay signed in: signing
     * back in on a keypad is the expensive mistake here, so an
     * accidental Center must not spend it. During a popup it
     * explains instead, like Home: a half-finished sign-in is not
     * the place to tear the session down under it.
     */
    private fun signOut() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull
        if (webView == null) {
            toast(activity.getString(R.string.keypad_sign_out_unavailable))
            return
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_sign_out)
            .setMessage(R.string.keypad_sign_out_body)
            .setPositiveButton(R.string.keypad_sign_out_confirm) { _, _ ->
                if (findView === webView) clearFind()
                WebStorage.getInstance().deleteAllData()
                WebViewDatabase.getInstance(activity).apply {
                    clearFormData()
                    clearHttpAuthUsernamePassword()
                }
                webView.clearHistory()
                // Cookie removal is asynchronous: load home from its
                // callback, so the fresh page cannot start under the
                // old cookies and land signed in after all.
                val cookies = CookieManager.getInstance()
                cookies.removeAllCookies {
                    cookies.flush()
                    webView.loadSiteUrl(SiteConfig.HOME_URL)
                    toast(activity.getString(R.string.keypad_signed_out))
                }
            }
            .setNegativeButton(R.string.keypad_sign_out_keep, null)
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.let { button ->
            button.post { button.requestFocus() }
        }
    }

    /** Menu zoom for the visible page; says so at either limit instead of silently doing nothing. */
    private fun zoomPage(inward: Boolean) {
        val webView = activeView() ?: return
        val moved = if (inward) {
            if (webView.canZoomIn()) webView.zoomIn() else false
        } else {
            if (webView.canZoomOut()) webView.zoomOut() else false
        }
        if (!moved) {
            toast(
                activity.getString(
                    if (inward) R.string.keypad_zoom_max else R.string.keypad_zoom_min
                )
            )
        }
    }

    /** Menu Top/Bottom for the visible page; says so when already there. */
    private fun scrollToEdge(bottom: Boolean) {
        val webView = activeView() ?: return
        val dir = if (bottom) 1 else -1
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.scrollEdge(" + dir + ");"
        ) { value ->
            if (value != "true") {
                toast(
                    activity.getString(
                        if (bottom) R.string.keypad_already_bottom
                        else R.string.keypad_already_top
                    )
                )
            }
        }
    }

    /**
     * Menu Page address for the visible page: its title and full address
     * in a D-pad-scrollable dialog, with Copy address on the positive
     * button. There is no address bar to glance at on this phone, and a
     * sign-in hop that lands somewhere unexpected is only diagnosable if
     * the user can see (and copy) where they actually are. The address
     * copied is the one shown, even if the page navigates itself under
     * the open dialog.
     */
    private fun showPageAddress() {
        val webView = activeView() ?: return
        val url = webView.url?.trim().orEmpty()
        if (url.isEmpty()) {
            toast(activity.getString(R.string.keypad_address_none))
            return
        }
        val title = webView.title
            ?.replace(Regex("\\s+"), " ")?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: activity.getString(R.string.keypad_history_untitled)
        val body = scrollableDialogMessage(
            activity,
            activity.getString(R.string.keypad_address_body, title, url),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_address)
            .setView(body)
            .setPositiveButton(R.string.keypad_address_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(url)) R.string.keypad_address_copied
                        else R.string.keypad_copy_failed
                    )
                )
            }
            .setNegativeButton(R.string.keypad_address_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Go to address: the address bar a keypad phone does not have.
     * A Muse link copied from a message or another app otherwise has
     * nowhere to go — Share can send it out, Saved pages can only keep
     * pages already visited. The field starts with the clipboard's
     * address when it holds one (selected, so typing replaces it and
     * Enter just goes), because pasting on this phone means the menu
     * Paste row into a text box, and this dialog is that box. A bare
     * path opens on muse.ai; a full address follows the same rules
     * as a tapped link — Muse and sign-in hosts load here, anything
     * else goes to the phone's browser, and on a phone with no
     * browser it loads here instead of stranding the user (Joe,
     * Dec 24, 2026). Only http/https ever loads: a typed javascript:,
     * file: or data: address is refused, never run. An address that
     * does not parse keeps the dialog open with the text still in it,
     * so a long link typed on a keypad is never thrown away by one
     * wrong press. It navigates the main page, so during a popup it
     * explains instead, like Home.
     */
    private fun goToAddress() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull
        if (webView == null) {
            toast(activity.getString(R.string.keypad_go_unavailable))
            return
        }
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        // Only an address-shaped clipboard starts the field: a copied
        // word or draft must not turn into a muse.ai path unasked.
        val copied = activity.clipboardText()
            ?.takeIf { clip ->
                val trimmed = clip.trim()
                "://" in trimmed ||
                    '.' in trimmed.substringBefore('/').substringBefore(' ')
            }
            ?.let { normalizeTypedAddress(it) }
        val input = EditText(activity).apply {
            if (copied != null) {
                setText(copied)
                setSelection(0, text.length)
            }
            hint = activity.getString(R.string.keypad_go_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(pad, pad, pad, pad)
            // D-pad Down from the field lands on the dialog's Go button.
            nextFocusDownId = android.R.id.button1
        }
        var submitted = false
        fun submit(dismiss: () -> Unit) {
            if (submitted) return
            val raw = input.text.toString().trim()
            if (raw.isEmpty()) {
                toast(activity.getString(R.string.keypad_go_empty))
                return
            }
            val url = normalizeTypedAddress(raw)
            if (url == null) {
                toast(activity.getString(R.string.keypad_go_invalid))
                return
            }
            if (url.trimEnd('/') == webView.url?.trim()?.trimEnd('/')) {
                toast(activity.getString(R.string.keypad_go_here))
                return
            }
            submitted = true
            dismiss()
            when (NavigationPolicy.decideMainFrame(url, signInContext = false)) {
                NavigationPolicy.Decision.LOAD -> {
                    if (findView === webView) clearFind()
                    webView.loadSiteUrl(url)
                }
                NavigationPolicy.Decision.OPEN_EXTERNALLY -> {
                    if (activity.openInBrowser(url, showToastIfMissing = false)) {
                        toast(activity.getString(R.string.keypad_go_browser))
                    } else {
                        // No browser on this phone: the address was
                        // typed on purpose, so load it here rather
                        // than refuse it outright.
                        toast(activity.getString(R.string.no_browser_opening_here))
                        if (findView === webView) clearFind()
                        webView.loadSiteUrl(url)
                    }
                }
                // normalizeTypedAddress only returns http/https, so
                // BLOCK (file:/content:) cannot reach here; refuse
                // rather than load if that ever changes.
                NavigationPolicy.Decision.BLOCK ->
                    toast(activity.getString(R.string.keypad_go_invalid))
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_go_address)
            .setView(input)
            .setPositiveButton(R.string.keypad_go_confirm, null)
            .setNegativeButton(android.R.string.cancel, null)
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        // The button must not auto-dismiss on a bad address (see the
        // KDoc above), so its click goes through submit like Enter.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            submit { runCatching { dialog.dismiss() } }
        }
        input.onEnterSubmit { submit { runCatching { dialog.dismiss() } } }
        // Typing is the point: focus the field, not the button, and bind
        // the IME to it the same way the composer path does.
        input.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
        imm?.restartInput(input)
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * Turns what was typed or copied into an http/https address, or
     * null when it is not one. A link buried in a copied message is
     * pulled out of the words around it; a bare host gains https://;
     * a bare path (or word) opens on muse.ai, since that is the site
     * this app is for and typing the host on a keypad every time is
     * the cost this row exists to remove. Anything with another
     * scheme, embedded credentials, spaces, or no host is refused.
     */
    private fun normalizeTypedAddress(raw: String): String? {
        var text = raw.trim()
            .trim('<', '>', '"', '\'', '(', ')', '[', ']', '{', '}')
        if (text.isEmpty()) return null
        // A copied message around a link: take the link itself.
        if (text.any { it.isWhitespace() }) {
            text = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
                .find(text)?.value ?: return null
        }
        // Sentence punctuation a shared link picks up on its tail.
        while (text.isNotEmpty() && text.last() in ".,;:!?)]}") {
            text = text.dropLast(1)
        }
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        // A dotted prefix before the colon is a host with a port
        // (muse.ai:443/...), not a scheme.
        val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(text)
            ?.groupValues?.get(1)?.lowercase()
            ?.takeIf { '.' !in it }
        val url = when {
            scheme == "http" || scheme == "https" -> text
            // Any other scheme (javascript:, file:, data:, intent:)
            // is machinery, not an address to open.
            scheme != null -> return null
            text.startsWith("/") || text.startsWith("?") ||
                text.startsWith("#") ->
                SiteConfig.HOME_URL.trimEnd('/') + text
            else -> {
                val firstSegment = text.substringBefore('/')
                    .substringBefore('?').substringBefore('#')
                if ('.' in firstSegment &&
                    firstSegment.all { it.isLetterOrDigit() || it in ".-:" }
                ) {
                    "https://$text"
                } else {
                    // A bare path or word: a page on muse.ai.
                    SiteConfig.HOME_URL + text
                }
            }
        }
        val uri = try {
            Uri.parse(url)
        } catch (t: Throwable) {
            null
        } ?: return null
        val host = uri.host
        if (host.isNullOrEmpty() || !uri.userInfo.isNullOrEmpty()) return null
        return url
    }

    /**
     * Menu Open in browser for the visible page, popup included: the
     * deliberate version of the browser bounce, for a page that will not
     * work in the WebView. Only http/https addresses go out — about:,
     * data: and friends have nothing a browser can open, and handing
     * them to another app would be a surprise. A phone with no browser
     * gets the fail-soft toast from openInBrowser and stays here; this
     * row must never be the crash Joe reported on Dec 24, 2026.
     */
    private fun openPageInBrowser() {
        val webView = activeView() ?: return
        val url = webView.url?.trim().orEmpty()
        if (url.isEmpty()) {
            toast(activity.getString(R.string.keypad_address_none))
            return
        }
        if (!url.startsWith("https://", ignoreCase = true) &&
            !url.startsWith("http://", ignoreCase = true)
        ) {
            toast(activity.getString(R.string.keypad_browser_not_web))
            return
        }
        activity.openInBrowser(url)
    }

    /**
     * Menu Downloads: hand off to the phone's downloads list, where the
     * images and files this app saved (Download folder) can be opened
     * again. A stripped keypad phone may have no downloads app at all,
     * so like Open in browser this fails soft with a toast naming where
     * the files live instead of crashing (Joe, Dec 24, 2026).
     */
    private fun openDownloads() {
        try {
            activity.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        } catch (t: Throwable) {
            toast(activity.getString(R.string.keypad_downloads_none))
        }
    }

    /**
     * Menu Print / save as PDF (Ctrl+P on a Bluetooth keyboard): hand
     * the main page to Android's print framework, whose preview can
     * send it to a printer or save it as a PDF file — the way to keep
     * a whole chat as a file from this phone. Main page only, like
     * Save this page: a popup is a sign-in hop or share sheet, never
     * the page worth keeping, and printing one could put sign-in
     * details on paper. A stripped keypad phone may have no print
     * service at all, so this fails soft with a toast instead of
     * crashing (Joe, Dec 24, 2026).
     */
    private fun printPage() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull ?: return
        val jobName = webView.title
            ?.replace(Regex("\\s+"), " ")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: activity.getString(R.string.app_name)
        try {
            val printManager =
                activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager
            if (printManager == null) {
                toast(activity.getString(R.string.keypad_print_none))
                return
            }
            printManager.print(
                jobName,
                webView.createPrintDocumentAdapter(jobName),
                null,
            )
        } catch (t: Throwable) {
            toast(activity.getString(R.string.keypad_print_none))
        }
    }

    /**
     * Menu Link actions: the long-press link menu a keypad phone cannot
     * do. Center opens the highlighted link here; this row is for the
     * other things a browser offers on a link — share it, hand it to
     * the phone's browser, or copy its address — without leaving the
     * page being read. A highlighted image inside a link counts as that
     * link. Only http/https links get actions: a javascript:/data: href
     * is page machinery, not an address to share or hand to another app,
     * and Copy highlighted already covers plain copying.
     */
    private fun linkActionsFromMenu() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(
            HELPER_JS + "\nwindow.__flipgpt.highlightedLink();"
        ) { value ->
            val result = parseJsString(value)
            when {
                result.isNullOrEmpty() ->
                    toast(activity.getString(R.string.keypad_link_none))
                result == "nonweb" ->
                    toast(activity.getString(R.string.keypad_link_not_web))
                else -> {
                    // Helper returns the address, a newline, then the
                    // link's label (possibly empty); the address itself
                    // never carries a newline.
                    val url = result.substringBefore('\n').trim()
                    val label = result.substringAfter('\n', "").trim()
                    if (url.isEmpty()) {
                        toast(activity.getString(R.string.keypad_link_none))
                    } else {
                        showLinkActions(url, label)
                    }
                }
            }
        }
    }

    /** Link-actions dialog: label + full address, D-pad-scrollable. */
    private fun showLinkActions(url: String, label: String) {
        val shownLabel = label.ifEmpty {
            activity.getString(R.string.keypad_link_untitled)
        }
        val body = scrollableDialogMessage(
            activity,
            activity.getString(R.string.keypad_link_body, shownLabel, url),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_link)
            .setView(body)
            .setPositiveButton(R.string.keypad_link_share) { _, _ ->
                activity.shareText(label.takeIf { it.isNotEmpty() }, url)
            }
            .setNeutralButton(R.string.keypad_link_browser) { _, _ ->
                activity.openInBrowser(url)
            }
            .setNegativeButton(R.string.keypad_link_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(url)) R.string.keypad_copied_link
                        else R.string.keypad_copy_failed
                    )
                )
            }
            .showOrNull()
            // 1 shares, 2 opens in the browser and 3 copies,
            // matching the numbers in the button labels; right
            // softkey still cancels, doing none of them.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEUTRAL,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /** True while the main page's address is in the saved list. */
    private fun mainPageIsSaved(): Boolean {
        val url = activity.webViewOrNull?.url?.trim().orEmpty()
        return url.isNotEmpty() && SavedPages.contains(activity, url)
    }

    /**
     * Menu Save this page / Remove saved page (and Ctrl+D, which
     * toggles the same way; Ctrl+S passes removeIfSaved = false so a
     * save chord can never remove), acting on the main page:
     * a popup is a sign-in hop or share sheet, never the page worth
     * keeping, so during one this explains instead of saving the hidden
     * page behind it. Only http/https addresses are saved — about: and
     * data: pages have nothing to reopen later.
     */
    private fun toggleSavedPage(removeIfSaved: Boolean = true) {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull ?: return
        val url = webView.url?.trim().orEmpty()
        if (!url.startsWith("https://", ignoreCase = true) &&
            !url.startsWith("http://", ignoreCase = true)
        ) {
            toast(activity.getString(R.string.keypad_saved_not_web))
            return
        }
        if (SavedPages.contains(activity, url)) {
            if (removeIfSaved) {
                SavedPages.remove(activity, url)
                toast(activity.getString(R.string.keypad_saved_removed))
            } else {
                toast(activity.getString(R.string.keypad_saved_already))
            }
        } else {
            val title = webView.title
                ?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            SavedPages.add(activity, SavedPages.Page(title, url))
            toast(activity.getString(R.string.keypad_saved_added))
        }
    }

    /**
     * Row labels for the saved-pages dialogs, shared by all three.
     * Numbered like the menu (1-9, 0, *, #) so a saved chat opens by
     * its key instead of a D-pad walk down the list.
     */
    private fun savedPageItems(pages: List<SavedPages.Page>): Array<String> =
        numberedListItems(pages.map { page ->
            val address = shortAddress(page.url)
            when {
                page.title.isEmpty() ->
                    address.ifEmpty {
                        activity.getString(R.string.keypad_history_untitled)
                    }
                pages.count { it.title == page.title } > 1 &&
                    address.isNotEmpty() -> "${page.title} — $address"
                else -> page.title
            }
        })

    /**
     * Menu Saved pages: newest first, Center reopens the page in the
     * main view. Chat pages often share one title, so a repeated title
     * gets its address appended, like Page history. Picking the page
     * already on screen says so instead of reloading under a draft.
     * Rename/Remove buttons sit under the list (D-pad Down past the
     * last row reaches them): without them a stale saved page could
     * only be dropped by visiting it first, and a chat saved under a
     * shared title could never get a name of its own.
     */
    private fun showSavedPages() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val pages = SavedPages.list(activity)
        if (pages.isEmpty()) {
            toast(activity.getString(R.string.keypad_saved_none))
            return
        }
        fun pick(which: Int) {
            val webView = activity.webViewOrNull ?: return
            val target = pages.getOrNull(which)?.url ?: return
            if (webView.url?.trim() == target) {
                toast(activity.getString(R.string.keypad_saved_here))
            } else {
                if (findView === webView) clearFind()
                webView.loadSiteUrl(target)
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_saved_pages)
            .setItems(savedPageItems(pages)) { _, which -> pick(which) }
            .setPositiveButton(R.string.keypad_saved_rename) { _, _ ->
                pickSavedPage(remove = false)
            }
            .setNeutralButton(R.string.keypad_saved_remove) { _, _ ->
                pickSavedPage(remove = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showOrNull() ?: run { dialogFailed(); return }
        // Explicit focus chain: Down past the last row lands on the
        // buttons instead of dying at the list edge, Up from a button
        // returns to the list. Left/Right walks the buttons.
        dialog.listView?.nextFocusDownId = android.R.id.button1
        listOf(
            DialogInterface.BUTTON_POSITIVE,
            DialogInterface.BUTTON_NEUTRAL,
            DialogInterface.BUTTON_NEGATIVE,
        ).forEach { which ->
            dialog.getButton(which)?.nextFocusUpId = android.R.id.list
        }
        dialog.pickListRowByKey(pages.size) { which -> pick(which) }
        // No Down wrap here: Down past the last row must reach the
        // Rename/Remove/Cancel buttons, not jump back to the top.
        dialog.focusListItem(0, wrapDown = false)
    }

    /**
     * Second step of Rename/Remove: pick which saved page. The list is
     * read again here, so a page dropped since the first dialog opened
     * is never acted on from a stale row. Back returns to the saved
     * list instead of dropping the user on the page.
     */
    private fun pickSavedPage(remove: Boolean) {
        val pages = SavedPages.list(activity)
        if (pages.isEmpty()) {
            toast(activity.getString(R.string.keypad_saved_none))
            return
        }
        fun pick(which: Int) {
            val page = pages.getOrNull(which) ?: return
            if (remove) {
                if (SavedPages.remove(activity, page.url)) {
                    toast(activity.getString(R.string.keypad_saved_removed))
                } else {
                    toast(activity.getString(R.string.keypad_saved_gone))
                }
                // Back to the list: removing several stale pages in
                // a row should not mean reopening the menu each time.
                // An emptied list says so instead of opening blank.
                showSavedPages()
            } else {
                renameSavedPage(page)
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(
                if (remove) R.string.keypad_saved_remove_title
                else R.string.keypad_saved_rename_title
            )
            .setItems(savedPageItems(pages)) { _, which -> pick(which) }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                showSavedPages()
            }
            .setOnCancelListener { showSavedPages() }
            .showOrNull() ?: run { dialogFailed(); return }
        dialog.pickListRowByKey(pages.size) { which -> pick(which) }
        // No Down wrap: Down past the last row still reaches Cancel.
        dialog.focusListItem(0, wrapDown = false)
    }

    /**
     * Rename one saved page. The field starts focused with the current
     * name selected, Enter saves like the Save button, and an empty
     * name is allowed (the list then shows the address). Saving
     * returns to the saved list so the new name is visible at once.
     */
    private fun renameSavedPage(page: SavedPages.Page) {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val input = EditText(activity).apply {
            setText(page.title)
            setSelection(text.length)
            hint = activity.getString(R.string.keypad_saved_rename_hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(pad, pad, pad, pad)
            nextFocusDownId = android.R.id.button1
        }
        var saved = false
        fun save(dismiss: () -> Unit) {
            if (saved) return
            saved = true
            val title = input.text.toString()
                .replace(Regex("\\s+"), " ").trim().take(120)
            dismiss()
            if (SavedPages.rename(activity, page.url, title)) {
                toast(activity.getString(R.string.keypad_saved_renamed))
            } else {
                toast(activity.getString(R.string.keypad_saved_gone))
            }
            showSavedPages()
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_saved_rename_title)
            .setView(input)
            .setPositiveButton(R.string.keypad_saved_rename_save) { _, _ ->
                save {}
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                showSavedPages()
            }
            .setOnCancelListener { showSavedPages() }
            .showOrNull()?.cancelOnRightSoftkey()
            ?: run { dialogFailed(); return }
        input.onEnterSubmit { save { runCatching { dialog.dismiss() } } }
        input.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
        imm?.restartInput(input)
        imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /**
     * Menu Home: load muse.ai in the main page again. Already-home is
     * said out loud instead of reloading under the user (a reload could
     * drop a half-typed draft for nothing); Reload is its own row for
     * when that is what is wanted. Find highlights belong to the page
     * being left, so they clear before the jump.
     */
    private fun goHome() {
        if (activity.popups.hasOpenPopup()) {
            toast(activity.getString(R.string.keypad_finish_popup_first))
            return
        }
        val webView = activity.webViewOrNull ?: return
        val url = webView.url?.trim().orEmpty()
        val atHome = url == SiteConfig.HOME_URL ||
            url == SiteConfig.HOME_URL.trimEnd('/')
        if (atHome) {
            toast(activity.getString(R.string.keypad_already_home))
            return
        }
        if (findView === webView) clearFind()
        webView.loadSiteUrl(SiteConfig.HOME_URL)
    }

    /**
     * Settings from the menu row, a dedicated Settings key, or
     * Ctrl+comma. Fail-soft like the menu itself: a start that throws
     * (window gone under the press) says so and stays on the page
     * instead of closing the app with the key press.
     */
    private fun openSettings() {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            activity.startActivity(Intent(activity, SettingsActivity::class.java))
        } catch (t: Throwable) {
            Log.e(SiteConfig.LOG_TAG, "settings failed to open", t)
            toast(activity.getString(R.string.keypad_settings_failed))
        }
    }

    private fun showHelp() {
        // The help text is far taller than a 480x800 screen: give it a
        // D-pad-scrollable body and land focus on the text, not OK, so
        // Up/Down reads it and Down past the end reaches OK.
        val body = scrollableDialogMessage(
            activity,
            activity.getString(R.string.keypad_help_body),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_help_title)
            .setView(body)
            .setPositiveButton(R.string.dialog_ok_first, null)
            .showOrNull()
            // 1 closes help from wherever the reading stopped;
            // right softkey still cancels, in the same listener.
            ?.buttonsByNumber(DialogInterface.BUTTON_POSITIVE)
            ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu App details: the facts a bug report needs — app version
     * and build, package, Android release and SDK, device, the
     * WebView provider actually in use and its version, the page
     * host, and the view choices in force — in one D-pad-scrollable
     * dialog, with Copy details on the positive button so the whole
     * bundle pastes into a report in one go. Settings shows version
     * and package alone, and the WebView provider (the part most
     * likely to explain a page misbehaving on this phone) was
     * nowhere readable at all. Only the page host is named, never
     * the full address, account details or page text, so a copied
     * bundle carries nothing private. Every lookup fails soft to
     * "unknown" instead of closing the app over a missing fact, and
     * the text copied is the text shown, even if the page navigates
     * itself under the open dialog.
     */
    private fun showAppDetails() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val info = runCatching {
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        }.getOrNull()
        val versionName =
            info?.versionName?.takeIf { it.isNotBlank() } ?: unknown
        @Suppress("DEPRECATION")
        val versionCode = info?.versionCode?.toString() ?: unknown
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val device = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() ||
                model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }.ifEmpty { unknown }
        val webView = runCatching {
            WebViewCompat.getCurrentWebViewPackage(activity)
        }.getOrNull()?.let { provider ->
            val name = provider.packageName?.takeIf { it.isNotBlank() }
                ?: return@let null
            val providerVersion =
                provider.versionName?.takeIf { it.isNotBlank() }
            if (providerVersion == null) name else "$name $providerVersion"
        } ?: unknown
        val host = activeView()?.url?.let { url ->
            runCatching { Uri.parse(url).host }.getOrNull()
        }?.takeIf { it.isNotBlank() }
            ?: activity.getString(R.string.keypad_app_details_no_page)
        fun onOff(enabled: Boolean): String = activity.getString(
            if (enabled) {
                R.string.keypad_app_details_on
            } else {
                R.string.keypad_app_details_off
            }
        )
        val details = activity.getString(
            R.string.keypad_app_details_body,
            versionName,
            versionCode,
            activity.packageName,
            Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: unknown,
            Build.VERSION.SDK_INT,
            device,
            webView,
            host,
            TextSize.current(activity),
            activity.getString(
                if (SiteMode.isDesktop(activity)) {
                    R.string.keypad_app_details_desktop
                } else {
                    R.string.keypad_app_details_mobile
                }
            ),
            onOff(PageImages.isEnabled(activity)),
            onOff(DarkPages.isEnabled(activity)),
            onOff(FitWidth.isEnabled(activity)),
            onOff(AutoplayMedia.isEnabled(activity)),
            onOff(PopupWindows.isEnabled(activity)),
            onOff(ScrollBars.isEnabled(activity)),
            onOff(EdgeGlow.isEnabled(activity)),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_app_details_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_app_details)
            .setView(body)
            .setPositiveButton(R.string.keypad_app_details_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_app_details_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_app_details_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Storage used: how much room MuseFlip itself takes on
     * this phone — app files, cache, and the shared-storage pair —
     * plus how much room is free, in one D-pad-scrollable dialog
     * with Copy on the positive button. On a small phone that is
     * always nearly full, Clear page cache asked for trust blind:
     * nothing said whether the cache was the problem or a rounding
     * error beside everything else. Only sizes are named, never a
     * file name or path, so a copied bundle carries nothing
     * private. Downloads saved to the phone Download folder are
     * not counted: they belong to the phone, not the app, and the
     * hint says so. Every lookup fails soft — a folder that cannot
     * be read says so instead of closing the app over a size — and
     * the text copied is the text shown.
     */
    private fun showStorageUsed() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val unavailable =
            activity.getString(R.string.keypad_storage_unavailable)
        // One folder tree, counted without following a folder into
        // itself twice. The count stops after a generous number of
        // entries so a pathological folder cannot hold the menu
        // hostage; a stopped count is reported as at least that
        // much, never as exact. Null means the folder could not be
        // read at all.
        fun folderSize(root: File?): Pair<Long, Boolean>? {
            if (root == null) return null
            return runCatching {
                var total = 0L
                var seen = 0
                var capped = false
                val visited = mutableSetOf<String>()
                val stack = ArrayDeque<File>()
                stack.addLast(root)
                while (stack.isNotEmpty()) {
                    val entry = stack.removeLast()
                    seen++
                    if (seen > 50_000) {
                        capped = true
                        break
                    }
                    if (entry.isDirectory) {
                        val key = runCatching { entry.canonicalPath }
                            .getOrNull() ?: entry.absolutePath
                        if (!visited.add(key)) continue
                        entry.listFiles()?.forEach { stack.addLast(it) }
                    } else if (entry.isFile) {
                        total += entry.length()
                    }
                }
                total to capped
            }.getOrNull()
        }
        fun sizeText(root: File?, present: Boolean): Pair<String, Long> {
            if (!present) return unavailable to 0L
            val counted = folderSize(root) ?: return unknown to 0L
            val formatted = Formatter.formatFileSize(activity, counted.first)
            val text = if (counted.second) {
                activity.getString(R.string.keypad_storage_at_least, formatted)
            } else {
                formatted
            }
            return text to counted.first
        }
        val files = sizeText(activity.filesDir, present = true)
        val cache = sizeText(activity.cacheDir, present = true)
        val externalFilesDir = runCatching {
            activity.getExternalFilesDir(null)
        }.getOrNull()
        val externalCacheDir = runCatching { activity.externalCacheDir }
            .getOrNull()
        val externalFiles =
            sizeText(externalFilesDir, present = externalFilesDir != null)
        val externalCache =
            sizeText(externalCacheDir, present = externalCacheDir != null)
        val total = files.second + cache.second +
            externalFiles.second + externalCache.second
        val free = runCatching {
            StatFs(activity.filesDir.absolutePath).availableBytes
        }.getOrNull()?.let { Formatter.formatFileSize(activity, it) }
            ?: unknown
        val details = activity.getString(
            R.string.keypad_storage_body,
            files.first,
            cache.first,
            externalFiles.first,
            externalCache.first,
            Formatter.formatFileSize(activity, total),
            free,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_storage_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_storage)
            .setView(body)
            .setPositiveButton(R.string.keypad_storage_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_storage_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_storage_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Permissions: whether Android lets MuseFlip use the
     * microphone (voice), camera (photo attach), Download folder
     * (saving files, Android 9 and below) and install updates, in
     * one D-pad-scrollable dialog, with Android app settings on
     * the positive button. Until now the only way to learn a
     * denied microphone was a dead voice button and a walk through
     * Android Settings, Apps, MuseFlip, Permissions by hand --
     * exactly the hunt the menu exists to save. Nothing here asks
     * for a permission or changes one: the ask still happens at
     * first voice or camera use, and changing a choice stays in
     * Android app settings, one press away. Every lookup fails
     * soft: a check that cannot run reads not allowed, the safe
     * side, instead of closing the app over a status.
     */
    private fun showPermissions() {
        fun state(allowed: Boolean): String = activity.getString(
            if (allowed) {
                R.string.keypad_permissions_allowed
            } else {
                R.string.keypad_permissions_not_allowed
            }
        )
        val notNeeded =
            activity.getString(R.string.keypad_permissions_not_needed)
        val details = activity.getString(
            R.string.keypad_permissions_body,
            state(activity.hasPermission(Manifest.permission.RECORD_AUDIO)),
            state(activity.hasPermission(Manifest.permission.CAMERA)),
            // WRITE_EXTERNAL_STORAGE stops at Android 9 (maxSdk 28
            // in the manifest); newer Android saves through
            // MediaStore and never asks.
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                state(
                    activity.hasPermission(
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    )
                )
            } else {
                notNeeded
            },
            // Installing updates is gated per app from Android 8;
            // before that there is no per-app choice to report.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                state(
                    runCatching {
                        activity.packageManager.canRequestPackageInstalls()
                    }.getOrDefault(false)
                )
            } else {
                notNeeded
            },
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_permissions_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_permissions)
            .setView(body)
            .setPositiveButton(R.string.keypad_permissions_open) { _, _ ->
                try {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${activity.packageName}"),
                        )
                    )
                } catch (t: Throwable) {
                    toast(
                        activity.getString(
                            R.string.keypad_permissions_open_failed
                        )
                    )
                }
            }
            .setNegativeButton(R.string.keypad_permissions_ok, null)
            .showOrNull()
            // 1 opens Android app settings and 2 closes, matching
            // the numbers in the button labels; right softkey
            // still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Connection: how this phone is reaching the internet
     * right now -- Wi-Fi, mobile data, Ethernet or a VPN (more
     * than one can be named, as a VPN over Wi-Fi is both) --
     * whether Android has checked that the connection actually
     * reaches the internet, whether it is metered, what Data
     * Saver is doing to this app, and whether airplane mode is
     * on, in one D-pad-scrollable dialog with Copy on the
     * positive button. A page that will not load otherwise says
     * nothing about which of those is the reason, and on a
     * keypad phone the hunt through Android Settings for each
     * one is the long way round. Only the kind of connection is
     * named, never a network name, an address or a carrier, so a
     * copied bundle carries nothing private. Nothing here turns
     * anything on or off. Every lookup fails soft to unknown
     * instead of closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showConnection() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        val manager = runCatching {
            activity.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager
        }.getOrNull()
        var connection = unknown
        var internet = unknown
        var hasConnection: Boolean? = null
        if (manager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val capabilities = runCatching {
                    manager.activeNetwork?.let { network ->
                        manager.getNetworkCapabilities(network)
                    }
                }.getOrNull()
                if (capabilities == null) {
                    hasConnection = false
                    connection = text(R.string.keypad_connection_none)
                    internet = text(R.string.keypad_connection_none)
                } else {
                    hasConnection = true
                    val kinds = mutableListOf<String>()
                    if (capabilities.hasTransport(
                            NetworkCapabilities.TRANSPORT_WIFI
                        )
                    ) {
                        kinds += text(R.string.keypad_connection_wifi)
                    }
                    if (capabilities.hasTransport(
                            NetworkCapabilities.TRANSPORT_CELLULAR
                        )
                    ) {
                        kinds += text(R.string.keypad_connection_mobile)
                    }
                    if (capabilities.hasTransport(
                            NetworkCapabilities.TRANSPORT_ETHERNET
                        )
                    ) {
                        kinds += text(R.string.keypad_connection_ethernet)
                    }
                    if (capabilities.hasTransport(
                            NetworkCapabilities.TRANSPORT_VPN
                        )
                    ) {
                        kinds += text(R.string.keypad_connection_vpn)
                    }
                    connection = if (kinds.isEmpty()) {
                        text(R.string.keypad_connection_other)
                    } else {
                        kinds.joinToString(" + ")
                    }
                    internet = when {
                        capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_VALIDATED
                        ) -> text(R.string.keypad_connection_validated)
                        capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET
                        ) -> text(R.string.keypad_connection_not_validated)
                        else -> text(R.string.keypad_connection_no_internet)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val info = runCatching {
                    manager.activeNetworkInfo
                }.getOrNull()
                if (info == null || !info.isConnected) {
                    hasConnection = false
                    connection = text(R.string.keypad_connection_none)
                    internet = text(R.string.keypad_connection_none)
                } else {
                    hasConnection = true
                    connection = text(
                        when (info.type) {
                            ConnectivityManager.TYPE_WIFI ->
                                R.string.keypad_connection_wifi
                            ConnectivityManager.TYPE_MOBILE ->
                                R.string.keypad_connection_mobile
                            ConnectivityManager.TYPE_ETHERNET ->
                                R.string.keypad_connection_ethernet
                            ConnectivityManager.TYPE_VPN ->
                                R.string.keypad_connection_vpn
                            else -> R.string.keypad_connection_other
                        }
                    )
                }
            }
        }
        val metered = when {
            hasConnection == false ->
                text(R.string.keypad_connection_not_applicable)
            manager == null -> unknown
            else -> runCatching { manager.isActiveNetworkMetered }
                .getOrNull()?.let { isMetered ->
                    text(
                        if (isMetered) {
                            R.string.keypad_connection_yes
                        } else {
                            R.string.keypad_connection_no
                        }
                    )
                } ?: unknown
        }
        val dataSaver = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.N ->
                text(R.string.keypad_connection_not_on_this_android)
            manager == null -> unknown
            else -> runCatching { manager.restrictBackgroundStatus }
                .getOrNull()?.let { status ->
                    text(
                        when (status) {
                            ConnectivityManager
                                .RESTRICT_BACKGROUND_STATUS_ENABLED ->
                                R.string.keypad_connection_saver_restricted
                            ConnectivityManager
                                .RESTRICT_BACKGROUND_STATUS_WHITELISTED ->
                                R.string.keypad_connection_saver_allowed
                            else -> R.string.keypad_connection_saver_off
                        }
                    )
                } ?: unknown
        }
        val airplane = runCatching {
            Settings.Global.getInt(
                activity.contentResolver,
                Settings.Global.AIRPLANE_MODE_ON,
                0,
            ) != 0
        }.getOrNull()?.let { isOn ->
            text(
                if (isOn) {
                    R.string.keypad_app_details_on
                } else {
                    R.string.keypad_app_details_off
                }
            )
        } ?: unknown
        val details = activity.getString(
            R.string.keypad_connection_body,
            connection,
            internet,
            metered,
            dataSaver,
            airplane,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_connection_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_connection)
            .setView(body)
            .setPositiveButton(R.string.keypad_connection_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_connection_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_connection_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Battery: how much charge is left, whether the phone
     * is charging, full, running on battery or plugged in but
     * not charging, what it is plugged into, battery health and
     * temperature, whether Battery Saver is on, and whether
     * MuseFlip is exempt from battery limits, in one
     * D-pad-scrollable dialog with Copy on the positive button.
     * A flip phone dying mid-reply otherwise gives no readable
     * warning here, and Battery Saver quietly throttling the app
     * looks exactly like a slow page. Read from the sticky
     * battery intent, so nothing is registered and nothing
     * keeps listening. Nothing here changes a power setting.
     * Every lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text shown.
     */
    private fun showBattery() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        val battery = runCatching {
            activity.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
        }.getOrNull()
        fun extra(name: String): Int? = battery?.let { intent ->
            runCatching {
                intent.getIntExtra(name, Int.MIN_VALUE)
                    .takeIf { it != Int.MIN_VALUE }
            }.getOrNull()
        }
        val level = extra(BatteryManager.EXTRA_LEVEL)
        val scale = extra(BatteryManager.EXTRA_SCALE)
        val charge = if (level != null && scale != null &&
            level >= 0 && scale > 0
        ) {
            activity.getString(
                R.string.keypad_battery_percent,
                (level * 100 / scale).coerceIn(0, 100),
            )
        } else {
            unknown
        }
        val state = when (extra(BatteryManager.EXTRA_STATUS)) {
            BatteryManager.BATTERY_STATUS_CHARGING ->
                text(R.string.keypad_battery_charging)
            BatteryManager.BATTERY_STATUS_FULL ->
                text(R.string.keypad_battery_full)
            BatteryManager.BATTERY_STATUS_DISCHARGING ->
                text(R.string.keypad_battery_on_battery)
            BatteryManager.BATTERY_STATUS_NOT_CHARGING ->
                text(R.string.keypad_battery_not_charging)
            else -> unknown
        }
        val source = when (extra(BatteryManager.EXTRA_PLUGGED)) {
            BatteryManager.BATTERY_PLUGGED_AC ->
                text(R.string.keypad_battery_source_ac)
            BatteryManager.BATTERY_PLUGGED_USB ->
                text(R.string.keypad_battery_source_usb)
            BatteryManager.BATTERY_PLUGGED_WIRELESS ->
                text(R.string.keypad_battery_source_wireless)
            0 -> text(R.string.keypad_battery_source_none)
            else -> unknown
        }
        val health = when (extra(BatteryManager.EXTRA_HEALTH)) {
            BatteryManager.BATTERY_HEALTH_GOOD ->
                text(R.string.keypad_battery_health_good)
            BatteryManager.BATTERY_HEALTH_OVERHEAT ->
                text(R.string.keypad_battery_health_overheat)
            BatteryManager.BATTERY_HEALTH_DEAD ->
                text(R.string.keypad_battery_health_dead)
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE ->
                text(R.string.keypad_battery_health_over_voltage)
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE ->
                text(R.string.keypad_battery_health_failure)
            BatteryManager.BATTERY_HEALTH_COLD ->
                text(R.string.keypad_battery_health_cold)
            else -> unknown
        }
        // Temperature arrives in tenths of a degree Celsius.
        val temperature = extra(BatteryManager.EXTRA_TEMPERATURE)
            ?.let { tenths ->
                val sign = if (tenths < 0) "-" else ""
                val whole = kotlin.math.abs(tenths) / 10
                val fraction = kotlin.math.abs(tenths) % 10
                activity.getString(
                    R.string.keypad_battery_temperature_value,
                    "$sign$whole.$fraction",
                )
            } ?: unknown
        val power = runCatching {
            activity.getSystemService(Context.POWER_SERVICE)
                as? PowerManager
        }.getOrNull()
        val saver = power?.let { manager ->
            runCatching { manager.isPowerSaveMode }.getOrNull()
        }?.let { isOn ->
            text(
                if (isOn) {
                    R.string.keypad_app_details_on
                } else {
                    R.string.keypad_app_details_off
                }
            )
        } ?: unknown
        val exempt = if (Build.VERSION.SDK_INT <
            Build.VERSION_CODES.M
        ) {
            text(R.string.keypad_connection_not_on_this_android)
        } else {
            power?.let { manager ->
                runCatching {
                    manager.isIgnoringBatteryOptimizations(
                        activity.packageName
                    )
                }.getOrNull()
            }?.let { isExempt ->
                text(
                    if (isExempt) {
                        R.string.keypad_battery_exempt_yes
                    } else {
                        R.string.keypad_battery_exempt_no
                    }
                )
            } ?: unknown
        }
        val details = activity.getString(
            R.string.keypad_battery_body,
            charge,
            state,
            source,
            health,
            temperature,
            saver,
            exempt,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_battery_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_battery)
            .setView(body)
            .setPositiveButton(R.string.keypad_battery_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_battery_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_battery_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Screen: the pixel size and density pages are laid
     * out for, which way up the screen is, its refresh rate,
     * brightness and whether it adjusts itself, how soon the
     * screen sleeps, whether rotation is locked, the system
     * text size and night mode, and whether MuseFlip is
     * keeping the screen on, in one D-pad-scrollable dialog
     * with Copy on the positive button. Why text wraps the
     * way it does and why the display goes dark mid-reply are
     * otherwise guesses on a phone this small. Nothing here
     * changes a display setting. Every lookup fails soft to
     * unknown instead of closing the app over a status, and
     * the text copied is the text shown.
     */
    private fun showScreen() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        fun onOff(value: Boolean?): String = value?.let { isOn ->
            text(
                if (isOn) {
                    R.string.keypad_app_details_on
                } else {
                    R.string.keypad_app_details_off
                }
            )
        } ?: unknown
        val metrics = runCatching {
            activity.resources.displayMetrics
        }.getOrNull()
        val size = metrics?.let { display ->
            if (display.widthPixels > 0 && display.heightPixels > 0) {
                activity.getString(
                    R.string.keypad_screen_size_value,
                    display.widthPixels,
                    display.heightPixels,
                )
            } else {
                null
            }
        } ?: unknown
        val density = metrics?.densityDpi?.takeIf { it > 0 }?.let { dpi ->
            activity.getString(R.string.keypad_screen_density_value, dpi)
        } ?: unknown
        val configuration = runCatching {
            activity.resources.configuration
        }.getOrNull()
        val wayUp = when (configuration?.orientation) {
            Configuration.ORIENTATION_PORTRAIT ->
                text(R.string.keypad_screen_portrait)
            Configuration.ORIENTATION_LANDSCAPE ->
                text(R.string.keypad_screen_landscape)
            else -> unknown
        }
        val refresh = runCatching {
            val display = if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.R
            ) {
                activity.display
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay
            }
            display?.refreshRate
        }.getOrNull()?.takeIf { it > 0f }?.let { rate ->
            activity.getString(
                R.string.keypad_screen_refresh_value,
                rate.toInt().coerceAtLeast(1),
            )
        } ?: unknown
        fun systemInt(name: String): Int? = runCatching {
            Settings.System.getInt(activity.contentResolver, name)
        }.getOrNull()
        val brightnessLevel = systemInt(Settings.System.SCREEN_BRIGHTNESS)
            ?.takeIf { it in 0..255 }
        val brightnessMode = systemInt(
            Settings.System.SCREEN_BRIGHTNESS_MODE
        )
        val brightness = when {
            brightnessLevel == null -> unknown
            brightnessMode ==
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ->
                activity.getString(
                    R.string.keypad_screen_brightness_auto,
                    brightnessLevel * 100 / 255,
                )
            else -> activity.getString(
                R.string.keypad_screen_brightness_manual,
                brightnessLevel * 100 / 255,
            )
        }
        val timeoutMs = systemInt(Settings.System.SCREEN_OFF_TIMEOUT)
        val sleeps = when {
            timeoutMs == null || timeoutMs < 0 -> unknown
            timeoutMs == Int.MAX_VALUE ->
                text(R.string.keypad_screen_sleep_never)
            timeoutMs < 60_000 -> activity.getString(
                R.string.keypad_screen_sleep_seconds,
                (timeoutMs / 1_000).coerceAtLeast(1),
            )
            else -> activity.getString(
                R.string.keypad_screen_sleep_minutes,
                timeoutMs / 60_000,
            )
        }
        val rotation = onOff(
            systemInt(Settings.System.ACCELEROMETER_ROTATION)
                ?.let { it != 0 }
        )
        val textSize = configuration?.fontScale
            ?.takeIf { it > 0f }?.let { scale ->
                activity.getString(
                    R.string.keypad_screen_text_size_value,
                    (scale * 100).toInt(),
                )
            } ?: unknown
        val night = configuration?.let { config ->
            when (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) {
                Configuration.UI_MODE_NIGHT_YES -> true
                Configuration.UI_MODE_NIGHT_NO -> false
                else -> null
            }
        }
        val keepsOn = runCatching {
            KeepScreenOn.isEnabled(activity)
        }.getOrNull()
        val details = activity.getString(
            R.string.keypad_screen_body,
            size,
            density,
            wayUp,
            refresh,
            brightness,
            sleeps,
            rotation,
            textSize,
            onOff(night),
            onOff(keepsOn),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_screen_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_screen)
            .setView(body)
            .setPositiveButton(R.string.keypad_screen_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_screen_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_screen_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Sound: ringer mode, Do Not Disturb, the ring,
     * notification, alarm, media and call volume levels, where
     * sound is going out and whether the microphone is muted,
     * in one D-pad-scrollable dialog with Copy on the positive
     * button. A phone that stays silent through a reply
     * notification or a voice note is otherwise a guess at
     * which switch did it. Nothing here changes a sound
     * setting. Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text copied is
     * the text shown.
     */
    private fun showSound() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        fun onOff(value: Boolean?): String = value?.let { isOn ->
            text(
                if (isOn) {
                    R.string.keypad_app_details_on
                } else {
                    R.string.keypad_app_details_off
                }
            )
        } ?: unknown
        val audio = runCatching {
            activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
        val ringer = when (runCatching { audio?.ringerMode }.getOrNull()) {
            AudioManager.RINGER_MODE_NORMAL ->
                text(R.string.keypad_sound_ringer_normal)
            AudioManager.RINGER_MODE_VIBRATE ->
                text(R.string.keypad_sound_ringer_vibrate)
            AudioManager.RINGER_MODE_SILENT ->
                text(R.string.keypad_sound_ringer_silent)
            else -> unknown
        }
        val doNotDisturb = if (Build.VERSION.SDK_INT <
            Build.VERSION_CODES.M
        ) {
            text(R.string.keypad_sound_dnd_old_android)
        } else {
            val filter = runCatching {
                (activity.getSystemService(
                    Context.NOTIFICATION_SERVICE
                ) as? NotificationManager)?.currentInterruptionFilter
            }.getOrNull()
            when (filter) {
                NotificationManager.INTERRUPTION_FILTER_ALL ->
                    text(R.string.keypad_sound_dnd_off)
                NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
                    text(R.string.keypad_sound_dnd_priority)
                NotificationManager.INTERRUPTION_FILTER_NONE ->
                    text(R.string.keypad_sound_dnd_none)
                NotificationManager.INTERRUPTION_FILTER_ALARMS ->
                    text(R.string.keypad_sound_dnd_alarms)
                else -> unknown
            }
        }
        fun volume(stream: Int): String {
            val manager = audio ?: return unknown
            val level = runCatching {
                manager.getStreamVolume(stream)
            }.getOrNull() ?: return unknown
            val top = runCatching {
                manager.getStreamMaxVolume(stream)
            }.getOrNull() ?: return unknown
            if (top <= 0 || level < 0) return unknown
            if (level == 0) return text(R.string.keypad_sound_volume_off)
            return activity.getString(
                R.string.keypad_sound_volume_value,
                level * 100 / top,
            )
        }
        @Suppress("DEPRECATION")
        val soundOut = when {
            audio == null -> unknown
            runCatching { audio.isBluetoothA2dpOn }.getOrNull() == true ->
                text(R.string.keypad_sound_out_bluetooth)
            runCatching { audio.isWiredHeadsetOn }.getOrNull() == true ->
                text(R.string.keypad_sound_out_headset)
            runCatching { audio.isSpeakerphoneOn }.getOrNull() == true ->
                text(R.string.keypad_sound_out_speakerphone)
            else -> text(R.string.keypad_sound_out_phone)
        }
        val micMuted = runCatching { audio?.isMicrophoneMute }.getOrNull()
        val details = activity.getString(
            R.string.keypad_sound_body,
            ringer,
            doNotDisturb,
            volume(AudioManager.STREAM_RING),
            volume(AudioManager.STREAM_NOTIFICATION),
            volume(AudioManager.STREAM_ALARM),
            volume(AudioManager.STREAM_MUSIC),
            volume(AudioManager.STREAM_VOICE_CALL),
            soundOut,
            onOff(micMuted),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_sound_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_sound)
            .setView(body)
            .setPositiveButton(R.string.keypad_sound_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_sound_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_sound_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Date and time: what the phone thinks the date, time
     * and time zone are, whether daylight saving is in force,
     * whether the date, time and time zone set themselves,
     * whether the clock runs 24-hour, which day the week starts
     * on and how long the phone has been on, in one
     * D-pad-scrollable dialog with Copy on the positive button.
     * A sign-in that keeps failing or a message stamped hours
     * out is otherwise a guess at which clock setting drifted.
     * Nothing here changes a date or time setting. Every lookup
     * fails soft to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showDateTime() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        fun onOff(value: Boolean?): String = value?.let { isOn ->
            text(
                if (isOn) {
                    R.string.keypad_app_details_on
                } else {
                    R.string.keypad_app_details_off
                }
            )
        } ?: unknown
        val now = Date()
        val zone = runCatching { TimeZone.getDefault() }.getOrNull()
        val nowText = runCatching {
            DateFormat.getDateTimeInstance(
                DateFormat.MEDIUM,
                DateFormat.MEDIUM,
            ).format(now)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: unknown
        val zoneText = runCatching { zone?.id }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: unknown
        val daylight = runCatching { zone?.inDaylightTime(now) }.getOrNull()
        fun automatic(name: String): Boolean? = runCatching {
            when (
                Settings.Global.getInt(
                    activity.contentResolver,
                    name,
                    -1,
                )
            ) {
                1 -> true
                0 -> false
                else -> null
            }
        }.getOrNull()
        val clock24 = runCatching {
            android.text.format.DateFormat.is24HourFormat(activity)
        }.getOrNull()
        val firstDay = runCatching {
            val day = Calendar.getInstance().firstDayOfWeek
            java.text.DateFormatSymbols().weekdays.getOrNull(day)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: unknown
        val uptime = runCatching {
            val minutes = SystemClock.elapsedRealtime() / 60000L
            if (minutes < 0L) {
                null
            } else {
                activity.getString(
                    R.string.keypad_datetime_uptime_value,
                    minutes / 1440L,
                    minutes % 1440L / 60L,
                    minutes % 60L,
                )
            }
        }.getOrNull() ?: unknown
        val details = activity.getString(
            R.string.keypad_datetime_body,
            nowText,
            zoneText,
            onOff(daylight),
            onOff(automatic(Settings.Global.AUTO_TIME)),
            onOff(automatic(Settings.Global.AUTO_TIME_ZONE)),
            onOff(clock24),
            firstDay,
            uptime,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_datetime_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_datetime)
            .setView(body)
            .setPositiveButton(R.string.keypad_datetime_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_datetime_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_datetime_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Language and keyboard: the phone language and region,
     * which way text runs, the keyboard in use and its language,
     * how many keyboards are turned on, the built-in keyboard
     * kind and whether a touchscreen is fitted, in one
     * D-pad-scrollable dialog with Copy on the positive button.
     * Typing that comes out in the wrong language or not at all
     * is otherwise a guess at which keyboard Android picked.
     * Nothing here changes a language or keyboard setting, and
     * nothing typed is named. Every lookup fails soft to
     * unknown instead of closing the app over a status, and the
     * text copied is the text shown.
     */
    private fun showLanguageKeyboard() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        val config = runCatching { activity.resources.configuration }.getOrNull()
        val locale = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                config?.locales?.takeIf { !it.isEmpty }?.get(0)
            } else {
                @Suppress("DEPRECATION")
                config?.locale
            }
        }.getOrNull() ?: runCatching { Locale.getDefault() }.getOrNull()
        val language = runCatching { locale?.getDisplayName(locale) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: unknown
        val region = runCatching { locale?.getDisplayCountry(locale) }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: text(R.string.keypad_language_no_region)
        val direction = when (
            runCatching { config?.layoutDirection }.getOrNull()
        ) {
            1 -> text(R.string.keypad_language_rtl)
            0 -> text(R.string.keypad_language_ltr)
            else -> unknown
        }
        val imm = runCatching {
            activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager
        }.getOrNull()
        val enabled = runCatching { imm?.enabledInputMethodList }
            .getOrNull().orEmpty()
        val currentId = runCatching {
            Settings.Secure.getString(
                activity.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
        }.getOrNull()
        val keyboard = runCatching {
            enabled.firstOrNull { it.id == currentId }
                ?.loadLabel(activity.packageManager)?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: unknown
        val keyboardLanguage = runCatching {
            imm?.currentInputMethodSubtype?.locale
                ?.takeIf { it.isNotBlank() }
                ?.let { Locale.forLanguageTag(it).getDisplayName(locale) }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: text(R.string.keypad_language_keyboard_not_named)
        val keyboardsOn = if (imm == null) {
            unknown
        } else {
            activity.getString(
                R.string.keypad_language_keyboards_value,
                enabled.size,
            )
        }
        val builtIn = when (
            runCatching { config?.keyboard }.getOrNull()
        ) {
            Configuration.KEYBOARD_QWERTY ->
                text(R.string.keypad_language_builtin_qwerty)
            Configuration.KEYBOARD_12KEY ->
                text(R.string.keypad_language_builtin_12key)
            Configuration.KEYBOARD_NOKEYS ->
                text(R.string.keypad_language_builtin_none)
            else -> unknown
        }
        val touchscreen = when (
            runCatching { config?.touchscreen }.getOrNull()
        ) {
            Configuration.TOUCHSCREEN_FINGER ->
                text(R.string.keypad_language_touch_finger)
            Configuration.TOUCHSCREEN_STYLUS ->
                text(R.string.keypad_language_touch_stylus)
            Configuration.TOUCHSCREEN_NOTOUCH ->
                text(R.string.keypad_language_touch_none)
            else -> unknown
        }
        val details = activity.getString(
            R.string.keypad_language_body,
            language,
            region,
            direction,
            keyboard,
            keyboardLanguage,
            keyboardsOn,
            builtIn,
            touchscreen,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_language_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_language)
            .setView(body)
            .setPositiveButton(R.string.keypad_language_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_language_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_language_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Memory: how much memory the phone has and has free,
     * whether Android calls memory low and where that line sits,
     * whether this is a low-memory phone, and how much room
     * MuseFlip itself has and is using, in one D-pad-scrollable
     * dialog with Copy on the positive button. A page that
     * reloads, a reply that vanishes or the app closing under a
     * long chat is otherwise a guess at memory. Nothing here
     * frees or changes anything, and no other app is named.
     * Every lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text shown.
     */
    private fun showMemory() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun text(id: Int): String = activity.getString(id)
        fun yesNo(value: Boolean?): String = value?.let { isYes ->
            text(
                if (isYes) {
                    R.string.keypad_memory_yes
                } else {
                    R.string.keypad_memory_no
                }
            )
        } ?: unknown
        fun size(bytes: Long?): String = runCatching {
            bytes?.takeIf { it >= 0L }
                ?.let { Formatter.formatFileSize(activity, it) }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: unknown
        val manager = runCatching {
            activity.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager
        }.getOrNull()
        val info = runCatching {
            ActivityManager.MemoryInfo().also { memory ->
                manager?.getMemoryInfo(memory)
            }
        }.getOrNull()?.takeIf { manager != null }
        val runtime = runCatching { Runtime.getRuntime() }.getOrNull()
        val heapMax = runCatching { runtime?.maxMemory() }.getOrNull()
        val heapUsed = runCatching {
            val total = runtime?.totalMemory()
            val free = runtime?.freeMemory()
            if (total == null || free == null) null else total - free
        }.getOrNull()
        val appLimit = runCatching { manager?.memoryClass }
            .getOrNull()?.takeIf { it > 0 }?.let { megabytes ->
                activity.getString(
                    R.string.keypad_memory_limit_value,
                    megabytes,
                )
            } ?: unknown
        val details = activity.getString(
            R.string.keypad_memory_body,
            size(info?.totalMem),
            size(info?.availMem),
            yesNo(info?.lowMemory),
            size(info?.threshold),
            yesNo(runCatching { manager?.isLowRamDevice }.getOrNull()),
            appLimit,
            size(heapMax),
            size(heapUsed),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_memory_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_memory)
            .setView(body)
            .setPositiveButton(R.string.keypad_memory_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_memory_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_memory_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Accessibility: whether accessibility is on, how many
     * accessibility services are turned on and how many of those
     * give spoken feedback, whether touch exploration,
     * high-contrast text, colour inversion, colour correction,
     * animations and touch vibration are on, in one
     * D-pad-scrollable dialog with Copy on the positive button.
     * Speech starting by itself, the highlight moving on its own
     * or colours turning inside out is otherwise a guess at which
     * switch did it. Nothing here changes an accessibility
     * setting, and services are only counted, never named: which
     * ones a person runs is theirs to say. Every lookup fails
     * soft to unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showAccessibility() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun onOff(value: Boolean?): String = value?.let { isOn ->
            activity.getString(
                if (isOn) {
                    R.string.keypad_accessibility_on
                } else {
                    R.string.keypad_accessibility_off
                }
            )
        } ?: unknown
        fun count(value: Int?): String = value?.let { services ->
            activity.getString(
                R.string.keypad_accessibility_count_value,
                services,
            )
        } ?: unknown
        val manager = runCatching {
            activity.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? AccessibilityManager
        }.getOrNull()
        fun services(feedback: Int): Int? = runCatching {
            manager?.getEnabledAccessibilityServiceList(feedback)?.size
        }.getOrNull()
        // The display helpers are read by their setting keys: an
        // absent key is the helper being off, and a failed read
        // still fails soft to unknown below.
        fun secure(key: String): Boolean? = runCatching {
            Settings.Secure.getInt(
                activity.contentResolver,
                key,
                0,
            ) != 0
        }.getOrNull()
        val animations = runCatching {
            Settings.Global.getFloat(
                activity.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) != 0f
        }.getOrNull()
        val touchVibration = runCatching {
            Settings.System.getInt(
                activity.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1,
            ) != 0
        }.getOrNull()
        val details = activity.getString(
            R.string.keypad_accessibility_body,
            onOff(runCatching { manager?.isEnabled }.getOrNull()),
            count(services(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)),
            count(services(AccessibilityServiceInfo.FEEDBACK_SPOKEN)),
            onOff(
                runCatching { manager?.isTouchExplorationEnabled }
                    .getOrNull()
            ),
            onOff(secure("high_text_contrast_enabled")),
            onOff(secure("accessibility_display_inversion_enabled")),
            onOff(secure("accessibility_display_daltonizer_enabled")),
            onOff(animations),
            onOff(touchVibration),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_accessibility_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_accessibility)
            .setView(body)
            .setPositiveButton(R.string.keypad_accessibility_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_accessibility_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_accessibility_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Sensors: how many sensors this phone has in all,
     * and whether motion, gyroscope, light, proximity, compass,
     * air pressure, step counter, room temperature and humidity
     * sensors are fitted, in one D-pad-scrollable dialog with
     * Copy on the positive button. A page or an app waiting on
     * motion, light or steps that never come is otherwise a
     * guess at a switch. Nothing here turns a sensor on or
     * reads one; only the kinds fitted are named, never a
     * reading. Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text copied is
     * the text shown.
     */
    private fun showSensors() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun fitted(value: Boolean?): String = value?.let { isFitted ->
            activity.getString(
                if (isFitted) {
                    R.string.keypad_sensors_present
                } else {
                    R.string.keypad_sensors_absent
                }
            )
        } ?: unknown
        val manager = runCatching {
            activity.getSystemService(Context.SENSOR_SERVICE)
                as? SensorManager
        }.getOrNull()
        fun has(type: Int): Boolean? = runCatching {
            manager?.getDefaultSensor(type) != null
        }.getOrNull()?.takeIf { manager != null }
        val total = runCatching {
            manager?.getSensorList(Sensor.TYPE_ALL)?.size
        }.getOrNull()?.let { sensors ->
            activity.getString(
                R.string.keypad_sensors_count_value,
                sensors,
            )
        } ?: unknown
        val details = activity.getString(
            R.string.keypad_sensors_body,
            total,
            fitted(has(Sensor.TYPE_ACCELEROMETER)),
            fitted(has(Sensor.TYPE_GYROSCOPE)),
            fitted(has(Sensor.TYPE_LIGHT)),
            fitted(has(Sensor.TYPE_PROXIMITY)),
            fitted(has(Sensor.TYPE_MAGNETIC_FIELD)),
            fitted(has(Sensor.TYPE_PRESSURE)),
            fitted(has(Sensor.TYPE_STEP_COUNTER)),
            fitted(has(Sensor.TYPE_AMBIENT_TEMPERATURE)),
            fitted(has(Sensor.TYPE_RELATIVE_HUMIDITY)),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_sensors_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_sensors)
            .setView(body)
            .setPositiveButton(R.string.keypad_sensors_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_sensors_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_sensors_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Location: whether location is turned on on this
     * phone, whether GPS and network location providers are
     * fitted and turned on, and that MuseFlip does not share
     * location with pages, in one D-pad-scrollable dialog
     * with Copy on the positive button. A page asking for a
     * place and getting nothing is otherwise a guess at a
     * switch. Nothing here reads a position, asks for a
     * location permission or changes a setting; only the
     * switches and fitted providers are named. Every lookup
     * fails soft to unknown instead of closing the app over
     * a status, and the text copied is the text shown.
     */
    private fun showLocation() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun onOff(value: Boolean?): String = value?.let { isOn ->
            activity.getString(
                if (isOn) {
                    R.string.keypad_location_on
                } else {
                    R.string.keypad_location_off
                }
            )
        } ?: unknown
        fun fitted(value: Boolean?): String = value?.let { isFitted ->
            activity.getString(
                if (isFitted) {
                    R.string.keypad_sensors_present
                } else {
                    R.string.keypad_sensors_absent
                }
            )
        } ?: unknown
        val manager = runCatching {
            activity.getSystemService(Context.LOCATION_SERVICE)
                as? LocationManager
        }.getOrNull()
        val locationOn = runCatching {
            when {
                manager == null -> null
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    manager.isLocationEnabled
                else -> Settings.Secure.getInt(
                    activity.contentResolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF,
                ) != Settings.Secure.LOCATION_MODE_OFF
            }
        }.getOrNull()
        fun provider(name: String): String {
            val providers = runCatching {
                manager?.allProviders
            }.getOrNull() ?: return unknown
            if (name !in providers) {
                return activity.getString(R.string.keypad_location_absent)
            }
            return onOff(
                runCatching { manager?.isProviderEnabled(name) }.getOrNull()
            )
        }
        fun feature(name: String): Boolean? = runCatching {
            activity.packageManager.hasSystemFeature(name)
        }.getOrNull()
        val details = activity.getString(
            R.string.keypad_location_body,
            onOff(locationOn),
            provider(LocationManager.GPS_PROVIDER),
            provider(LocationManager.NETWORK_PROVIDER),
            fitted(feature(PackageManager.FEATURE_LOCATION_GPS)),
            fitted(feature(PackageManager.FEATURE_LOCATION_NETWORK)),
            activity.getString(R.string.keypad_location_not_shared),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_location_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_location)
            .setView(body)
            .setPositiveButton(R.string.keypad_location_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_location_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_location_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Security: whether a screen lock is set on this
     * phone and whether the phone is locked right now,
     * whether fingerprint, face and iris unlock hardware are
     * fitted, and whether phone storage is encrypted, in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. Handing the phone over, or leaving it somewhere,
     * is otherwise a guess at whether a lock stands in the
     * way. Nothing here asks for a PIN, pattern or password,
     * tries a fingerprint, face or iris, unlocks anything or
     * changes a setting; only the lock and fitted hardware
     * are named, never a credential or a biometric record.
     * Every lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is the text
     * shown.
     */
    private fun showSecurity() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun fitted(value: Boolean?): String = value?.let { isFitted ->
            activity.getString(
                if (isFitted) {
                    R.string.keypad_sensors_present
                } else {
                    R.string.keypad_sensors_absent
                }
            )
        } ?: unknown
        val keyguard = runCatching {
            activity.getSystemService(Context.KEYGUARD_SERVICE)
                as? KeyguardManager
        }.getOrNull()
        val lockSet = runCatching {
            when {
                keyguard == null -> null
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    keyguard.isDeviceSecure
                else -> keyguard.isKeyguardSecure
            }
        }.getOrNull()
        val lockedNow = runCatching {
            keyguard?.isKeyguardLocked
        }.getOrNull()
        fun feature(name: String): Boolean? = runCatching {
            activity.packageManager.hasSystemFeature(name)
        }.getOrNull()
        val policy = runCatching {
            activity.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as? DevicePolicyManager
        }.getOrNull()
        val encryption = runCatching {
            policy?.storageEncryptionStatus
        }.getOrNull()?.let { status ->
            activity.getString(
                when (status) {
                    DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE,
                    DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_DEFAULT_KEY,
                    DevicePolicyManager.ENCRYPTION_STATUS_ACTIVE_PER_USER ->
                        R.string.keypad_security_encryption_on
                    DevicePolicyManager.ENCRYPTION_STATUS_ACTIVATING ->
                        R.string.keypad_security_encryption_activating
                    DevicePolicyManager.ENCRYPTION_STATUS_INACTIVE ->
                        R.string.keypad_security_encryption_off
                    DevicePolicyManager.ENCRYPTION_STATUS_UNSUPPORTED ->
                        R.string.keypad_security_encryption_unsupported
                    else -> R.string.keypad_app_details_unknown
                }
            )
        } ?: unknown
        val details = activity.getString(
            R.string.keypad_security_body,
            lockSet?.let { isSet ->
                activity.getString(
                    if (isSet) {
                        R.string.keypad_security_lock_set
                    } else {
                        R.string.keypad_security_lock_not_set
                    }
                )
            } ?: unknown,
            lockedNow?.let { isLocked ->
                activity.getString(
                    if (isLocked) {
                        R.string.keypad_security_locked
                    } else {
                        R.string.keypad_security_not_locked
                    }
                )
            } ?: unknown,
            fitted(feature(PackageManager.FEATURE_FINGERPRINT)),
            fitted(feature(PackageManager.FEATURE_FACE)),
            fitted(feature(PackageManager.FEATURE_IRIS)),
            encryption,
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_security_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_security)
            .setView(body)
            .setPositiveButton(R.string.keypad_security_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_security_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_security_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Bluetooth: whether Bluetooth and its Low Energy
     * kind are fitted on this phone and whether Bluetooth is
     * on, off or still turning one way or the other, in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A headset or keyboard that will not connect is
     * otherwise a guess at a switch. Nothing here turns
     * Bluetooth on or off, looks for nearby devices, pairs
     * or connects to anything, or changes a setting; only
     * the fitted kinds and the switch are named, never a
     * device name or address. Every lookup fails soft to
     * unknown instead of closing the app over a status, and
     * the text copied is the text shown.
     */
    private fun showBluetooth() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun fitted(value: Boolean?): String = value?.let { isFitted ->
            activity.getString(
                if (isFitted) {
                    R.string.keypad_sensors_present
                } else {
                    R.string.keypad_sensors_absent
                }
            )
        } ?: unknown
        fun feature(name: String): Boolean? = runCatching {
            activity.packageManager.hasSystemFeature(name)
        }.getOrNull()
        val adapter = runCatching {
            (activity.getSystemService(Context.BLUETOOTH_SERVICE)
                as? BluetoothManager)?.adapter
        }.getOrNull()
        val state = if (adapter == null) {
            activity.getString(R.string.keypad_bluetooth_absent)
        } else {
            runCatching { adapter.state }.getOrNull()?.let { value ->
                activity.getString(
                    when (value) {
                        BluetoothAdapter.STATE_ON ->
                            R.string.keypad_bluetooth_on
                        BluetoothAdapter.STATE_OFF ->
                            R.string.keypad_bluetooth_off
                        BluetoothAdapter.STATE_TURNING_ON ->
                            R.string.keypad_bluetooth_turning_on
                        BluetoothAdapter.STATE_TURNING_OFF ->
                            R.string.keypad_bluetooth_turning_off
                        else -> R.string.keypad_app_details_unknown
                    }
                )
            } ?: unknown
        }
        val details = activity.getString(
            R.string.keypad_bluetooth_body,
            fitted(feature(PackageManager.FEATURE_BLUETOOTH)),
            state,
            fitted(feature(PackageManager.FEATURE_BLUETOOTH_LE)),
            activity.getString(R.string.keypad_bluetooth_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_bluetooth_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_bluetooth)
            .setView(body)
            .setPositiveButton(R.string.keypad_bluetooth_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_bluetooth_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_bluetooth_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Camera: how many cameras this phone has and
     * whether a front camera, flash and autofocus are
     * fitted, in one D-pad-scrollable dialog with Copy on
     * the positive button. Attaching a photo that fails is
     * otherwise a guess between the camera and the
     * permission (Permissions in this menu names that
     * half). Nothing here opens a camera, takes a photo,
     * asks for the camera permission or changes a
     * setting; only the count and the fitted kinds are
     * named, never a camera name or a photo. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is the
     * text shown.
     */
    private fun showCamera() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun fitted(value: Boolean?): String = value?.let { isFitted ->
            activity.getString(
                if (isFitted) {
                    R.string.keypad_sensors_present
                } else {
                    R.string.keypad_sensors_absent
                }
            )
        } ?: unknown
        fun feature(name: String): Boolean? = runCatching {
            activity.packageManager.hasSystemFeature(name)
        }.getOrNull()
        val count = runCatching {
            (activity.getSystemService(Context.CAMERA_SERVICE)
                as? CameraManager)?.cameraIdList?.size?.toString()
        }.getOrNull() ?: unknown
        val details = activity.getString(
            R.string.keypad_camera_body,
            count,
            fitted(feature(PackageManager.FEATURE_CAMERA_ANY)),
            fitted(feature(PackageManager.FEATURE_CAMERA_FRONT)),
            fitted(feature(PackageManager.FEATURE_CAMERA_FLASH)),
            fitted(feature(PackageManager.FEATURE_CAMERA_AUTOFOCUS)),
            activity.getString(R.string.keypad_camera_not_taken),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_camera_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_camera)
            .setView(body)
            .setPositiveButton(R.string.keypad_camera_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_camera_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_camera_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Notifications: whether MuseFlip may post
     * notifications, how loudly Android lets them through,
     * and how many of its notification channels exist and
     * are silenced, in one D-pad-scrollable dialog with
     * Copy on the positive button. A reply alert that
     * never comes is otherwise a guess between the app,
     * the notification switch and a silenced channel.
     * Nothing here posts, cancels or changes a
     * notification or a setting; only the switches and
     * the channel counts are named, never a notification
     * or its words. Every lookup fails soft to unknown
     * (or not on this Android where the switch itself is
     * newer than the phone) instead of closing the app
     * over a status, and the text copied is the text
     * shown.
     */
    private fun showNotifications() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val oldAndroid = activity.getString(
            R.string.keypad_notifications_old_android
        )
        val manager = runCatching {
            activity.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager
        }.getOrNull()
        val allowed = if (Build.VERSION.SDK_INT < 24) {
            oldAndroid
        } else {
            runCatching { manager?.areNotificationsEnabled() }
                .getOrNull()?.let { isAllowed ->
                    activity.getString(
                        if (isAllowed) {
                            R.string.keypad_notifications_allowed
                        } else {
                            R.string.keypad_notifications_not_allowed
                        }
                    )
                } ?: unknown
        }
        val loudness = if (Build.VERSION.SDK_INT < 24) {
            oldAndroid
        } else {
            runCatching { manager?.importance }.getOrNull()?.let { level ->
                activity.getString(
                    when (level) {
                        NotificationManager.IMPORTANCE_NONE ->
                            R.string.keypad_notifications_level_none
                        NotificationManager.IMPORTANCE_MIN ->
                            R.string.keypad_notifications_level_min
                        NotificationManager.IMPORTANCE_LOW ->
                            R.string.keypad_notifications_level_low
                        NotificationManager.IMPORTANCE_DEFAULT ->
                            R.string.keypad_notifications_level_default
                        NotificationManager.IMPORTANCE_HIGH ->
                            R.string.keypad_notifications_level_high
                        NotificationManager.IMPORTANCE_MAX ->
                            R.string.keypad_notifications_level_max
                        else -> R.string.keypad_app_details_unknown
                    }
                )
            } ?: unknown
        }
        val channels = if (Build.VERSION.SDK_INT < 26) {
            null
        } else {
            runCatching { manager?.notificationChannels }.getOrNull()
        }
        val channelCount = if (Build.VERSION.SDK_INT < 26) {
            oldAndroid
        } else {
            channels?.size?.toString() ?: unknown
        }
        val silencedCount = if (Build.VERSION.SDK_INT < 26) {
            oldAndroid
        } else {
            channels?.count { channel ->
                channel.importance == NotificationManager.IMPORTANCE_NONE
            }?.toString() ?: unknown
        }
        val details = activity.getString(
            R.string.keypad_notifications_body,
            allowed,
            loudness,
            channelCount,
            silencedCount,
            activity.getString(R.string.keypad_notifications_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_notifications_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_notifications)
            .setView(body)
            .setPositiveButton(R.string.keypad_notifications_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_notifications_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_notifications_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Links open in: where a Muse link and a web link
     * tapped in another app would open -- MuseFlip, asks
     * each time, another app, or no app at all -- and how
     * many apps could take a Muse link, in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A link landing in the wrong app is otherwise
     * a guess about which default Android holds. Nothing
     * here opens a link, asks Android to choose, or
     * changes a default; only the kind of destination and
     * the count are named, never another app. Every lookup
     * fails soft to unknown instead of closing the app over
     * a status, and the text copied is the text shown.
     */
    private fun showLinksOpenIn() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun destination(uri: String): String {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    intent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return unknown
            val resolved = lookup.getOrNull()
                ?: return activity.getString(
                    R.string.keypad_links_open_in_none
                )
            val info = resolved.activityInfo ?: return unknown
            return activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_links_open_in_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_links_open_in_asks
                    else -> R.string.keypad_links_open_in_another
                }
            )
        }
        val museIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://muse.ai/"),
        ).addCategory(Intent.CATEGORY_BROWSABLE)
        val museApps = runCatching {
            activity.packageManager.queryIntentActivities(
                museIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).size.toString()
        }.getOrNull() ?: unknown
        val details = activity.getString(
            R.string.keypad_links_open_in_body,
            destination("https://muse.ai/"),
            destination("https://example.com/"),
            museApps,
            activity.getString(R.string.keypad_links_open_in_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_links_open_in_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_links_open_in)
            .setView(body)
            .setPositiveButton(R.string.keypad_links_open_in_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_links_open_in_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_links_open_in_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Voice services: whether this phone offers speech
     * recognition at all, how many recognition services and
     * text-to-speech engines it has, whether recognition can
     * run on the phone itself, and whether MuseFlip may use
     * the microphone, in one D-pad-scrollable dialog with
     * Copy on the positive button. A dead Call key is
     * otherwise a guess between a missing service, a refused
     * permission and the page itself. Nothing here listens,
     * records, speaks, asks for a permission or changes a
     * setting; services are counted, never named. Every
     * lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text
     * shown.
     */
    private fun showVoiceServices() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun yesNo(value: Boolean?): String = activity.getString(
            when (value) {
                true -> R.string.keypad_voice_services_yes
                false -> R.string.keypad_voice_services_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        fun serviceCount(action: String): String = runCatching {
            activity.packageManager.queryIntentServices(
                Intent(action),
                PackageManager.MATCH_ALL,
            ).size.toString()
        }.getOrNull() ?: unknown
        val recognition = runCatching {
            SpeechRecognizer.isRecognitionAvailable(activity)
        }.getOrNull()
        val onDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)
            }.getOrNull()?.let { yesNo(it) } ?: unknown
        } else {
            activity.getString(R.string.keypad_voice_services_old_android)
        }
        val microphone = runCatching {
            activity.hasPermission(Manifest.permission.RECORD_AUDIO)
        }.getOrNull()
        val details = activity.getString(
            R.string.keypad_voice_services_body,
            yesNo(recognition),
            serviceCount("android.speech.RecognitionService"),
            onDevice,
            serviceCount("android.intent.action.TTS_SERVICE"),
            activity.getString(
                when (microphone) {
                    true -> R.string.keypad_permissions_allowed
                    false -> R.string.keypad_permissions_not_allowed
                    null -> R.string.keypad_app_details_unknown
                }
            ),
            activity.getString(R.string.keypad_voice_services_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_voice_services_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_voice_services)
            .setView(body)
            .setPositiveButton(R.string.keypad_voice_services_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_voice_services_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_voice_services_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Sharing: how many apps could take shared text, a
     * shared image, or several images at once, and whether
     * MuseFlip itself can receive shared text and an image,
     * in one D-pad-scrollable dialog with Copy on the
     * positive button. A share sheet that comes up empty, or
     * one missing MuseFlip, is otherwise a guess about what
     * Android thinks can receive a share. Nothing here
     * shares, opens another app, or changes a default;
     * other apps are counted by package, never named, so an
     * app offering two share rows still counts once. Every
     * lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text
     * shown.
     */
    private fun showSharing() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun receivers(action: String, type: String): List<String>? =
            runCatching {
                activity.packageManager.queryIntentActivities(
                    Intent(action).setType(type),
                    PackageManager.MATCH_DEFAULT_ONLY,
                ).mapNotNull { it.activityInfo?.packageName }.distinct()
            }.getOrNull()
        fun count(packages: List<String>?): String =
            packages?.size?.toString() ?: unknown
        fun receives(packages: List<String>?): String =
            activity.getString(
                when {
                    packages == null ->
                        R.string.keypad_app_details_unknown
                    activity.packageName in packages ->
                        R.string.keypad_sharing_yes
                    else -> R.string.keypad_sharing_no
                }
            )
        val text = receivers(Intent.ACTION_SEND, "text/plain")
        val image = receivers(Intent.ACTION_SEND, "image/*")
        val severalImages =
            receivers(Intent.ACTION_SEND_MULTIPLE, "image/*")
        val details = activity.getString(
            R.string.keypad_sharing_body,
            count(text),
            count(image),
            count(severalImages),
            receives(text),
            receives(image),
            activity.getString(R.string.keypad_sharing_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_sharing_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_sharing)
            .setView(body)
            .setPositiveButton(R.string.keypad_sharing_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_sharing_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_sharing_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

/**
     * Menu Clipboard: whether anything is waiting to paste,
     * how many pieces it holds, and whether text, an image
     * or a link is among them, in one D-pad-scrollable
     * dialog with Copy on the positive button. Paste doing
     * nothing is otherwise a guess about an empty clipboard
     * versus one holding only an image. Nothing here pastes
     * or changes the clipboard by opening; the contents and
     * their label are never named, only the kinds waiting.
     * Copy is the one change, and the hint says first that
     * it puts this status in place of what was waiting.
     * Every lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is the
     * text shown.
     */
    private fun showClipboard() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val clipboard = runCatching {
            activity.getSystemService(Context.CLIPBOARD_SERVICE)
                as? ClipboardManager
        }.getOrNull()
        val hasClip = clipboard?.let {
            runCatching { it.hasPrimaryClip() }.getOrNull()
        }
        val description = if (hasClip == true) {
            runCatching { clipboard?.primaryClipDescription }.getOrNull()
        } else {
            null
        }
        val pieces = when (hasClip) {
            false -> "0"
            true -> runCatching {
                clipboard?.primaryClip?.itemCount?.toString()
            }.getOrNull() ?: unknown
            else -> unknown
        }
        fun yesNo(value: Boolean?): String =
            activity.getString(
                when (value) {
                    true -> R.string.keypad_clipboard_yes
                    false -> R.string.keypad_clipboard_no
                    null -> R.string.keypad_app_details_unknown
                }
            )
        fun kind(vararg mimeTypes: String): Boolean? = when {
            hasClip == false -> false
            description == null -> null
            else -> runCatching {
                mimeTypes.any { description.hasMimeType(it) }
            }.getOrNull()
        }
        val details = activity.getString(
            R.string.keypad_clipboard_body,
            yesNo(hasClip),
            pieces,
            yesNo(kind("text/plain", "text/html")),
            yesNo(kind("image/*")),
            yesNo(kind("text/uri-list")),
            activity.getString(R.string.keypad_clipboard_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_clipboard_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_clipboard)
            .setView(body)
            .setPositiveButton(R.string.keypad_clipboard_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_clipboard_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_clipboard_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Autofill: whether this phone has autofill,
     * whether it is turned on, whether a filling service
     * is chosen and how many filling services there are,
     * in one D-pad-scrollable dialog with Copy on the
     * positive button. Sign-in boxes that never offer to
     * fill are otherwise a guess between a phone without
     * autofill, one never turned on and a service never
     * chosen. Nothing here fills a box, shows a password,
     * asks for a permission or changes a setting; the
     * service is counted, never named. Every lookup fails
     * soft to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showAutofill() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun yesNo(value: Boolean?): String = activity.getString(
            when (value) {
                true -> R.string.keypad_autofill_yes
                false -> R.string.keypad_autofill_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val oldAndroid =
            activity.getString(R.string.keypad_autofill_old_android)
        // Autofill arrived with Android 8; older phones get
        // that named instead of a plain no.
        val manager: AutofillManager? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    activity.getSystemService(AutofillManager::class.java)
                }.getOrNull()
            } else {
                null
            }
        val fitted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                yesNo(manager != null)
            } else {
                oldAndroid
            }
        val turnedOn =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                yesNo(
                    manager?.let {
                        runCatching { it.isEnabled }.getOrNull()
                    }
                )
            } else {
                oldAndroid
            }
        val chosen =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                yesNo(
                    manager?.let {
                        runCatching {
                            it.hasEnabledAutofillServices()
                        }.getOrNull()
                    }
                )
            } else {
                oldAndroid
            }
        val services =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    activity.packageManager.queryIntentServices(
                        Intent("android.service.autofill.AutofillService"),
                        PackageManager.MATCH_ALL,
                    ).map { it.serviceInfo.packageName }
                        .distinct().size.toString()
                }.getOrNull() ?: unknown
            } else {
                oldAndroid
            }
        val details = activity.getString(
            R.string.keypad_autofill_body,
            fitted,
            turnedOn,
            chosen,
            services,
            activity.getString(R.string.keypad_autofill_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_autofill_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_autofill)
            .setView(body)
            .setPositiveButton(R.string.keypad_autofill_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_autofill_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_autofill_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu File picker: how many apps could pick an image,
     * pick any file, save a file a page offers, or take a
     * photo for an attachment, in one D-pad-scrollable
     * dialog with Copy on the positive button. Attach
     * coming up empty is otherwise a guess between a phone
     * with no picker app and a page that never asked.
     * Nothing here picks, saves, photographs, opens another
     * app or changes a default; other apps are counted by
     * package, never named, so an app offering two picker
     * rows still counts once. The lookups mirror the
     * intents FileChooser actually launches. Every lookup
     * fails soft to unknown instead of closing the app over
     * a status, and the text copied is the text shown.
     */
    private fun showFilePicker() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun count(intent: Intent): String = runCatching {
            activity.packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }
                .distinct().size.toString()
        }.getOrNull() ?: unknown
        fun pick(type: String): Intent =
            Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type)
        val details = activity.getString(
            R.string.keypad_file_picker_body,
            count(pick("image/*")),
            count(pick("*/*")),
            count(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
            ),
            count(Intent(MediaStore.ACTION_IMAGE_CAPTURE)),
            activity.getString(R.string.keypad_file_picker_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_file_picker_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_file_picker)
            .setView(body)
            .setPositiveButton(R.string.keypad_file_picker_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_file_picker_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_file_picker_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Printing: whether this phone has printing, how
     * many print services it has, and whether a MuseFlip
     * print job is still going, in one D-pad-scrollable
     * dialog with Copy on the positive button. A print
     * that never comes out is otherwise a guess between a
     * phone with no print service fitted and a job still
     * waiting on one. Nothing here prints, cancels a job
     * or changes a setting; services are counted by
     * package, never named, and print jobs are counted
     * only while they are still going, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text copied
     * is the text shown.
     */
    private fun showPrinting() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun yesNo(value: Boolean): String = activity.getString(
            if (value) {
                R.string.keypad_printing_yes
            } else {
                R.string.keypad_printing_no
            }
        )
        val manager = runCatching {
            activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager
        }.getOrNull()
        val services = runCatching {
            activity.packageManager.queryIntentServices(
                Intent("android.printservice.PrintService"),
                PackageManager.MATCH_ALL,
            ).map { it.serviceInfo.packageName }
                .distinct().size.toString()
        }.getOrNull() ?: unknown
        val going = manager?.let {
            runCatching {
                it.printJobs.count { job ->
                    !job.isCompleted && !job.isFailed &&
                        !job.isCancelled
                }.toString()
            }.getOrNull()
        } ?: unknown
        val details = activity.getString(
            R.string.keypad_printing_body,
            yesNo(manager != null),
            services,
            going,
            activity.getString(R.string.keypad_printing_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_printing_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_printing)
            .setView(body)
            .setPositiveButton(R.string.keypad_printing_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_printing_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_printing_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Spell checker: whether spell checking is turned
     * on, whether a checker is chosen and how many checker
     * services there are, in one D-pad-scrollable dialog
     * with Copy on the positive button. Words never being
     * checked are otherwise a guess between spell checking
     * turned off, no checker chosen and no checker fitted.
     * Nothing here checks spelling, shows typed words or
     * changes a setting; services are counted by package,
     * never named, and the chosen checker is only ever
     * asked whether one is set, never read out. Every
     * lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text
     * shown.
     */
    private fun showSpellChecker() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        fun yesNo(value: Boolean?): String = activity.getString(
            when (value) {
                true -> R.string.keypad_spell_checker_yes
                false -> R.string.keypad_spell_checker_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        // The setting names are not public constants, so
        // they are spelled out; reading them is all that
        // happens here, and only presence is ever shown
        // for the chosen checker, never its value.
        val turnedOn = yesNo(
            runCatching {
                Settings.Secure.getInt(
                    activity.contentResolver,
                    "spell_checker_enabled",
                ) != 0
            }.getOrNull()
        )
        val chosen = yesNo(
            runCatching {
                !Settings.Secure.getString(
                    activity.contentResolver,
                    "selected_spell_checker",
                ).isNullOrEmpty()
            }.getOrNull()
        )
        val services = runCatching {
            activity.packageManager.queryIntentServices(
                Intent("android.service.textservice.SpellCheckerService"),
                PackageManager.MATCH_ALL,
            ).map { it.serviceInfo.packageName }
                .distinct().size.toString()
        }.getOrNull() ?: unknown
        val details = activity.getString(
            R.string.keypad_spell_checker_body,
            turnedOn,
            chosen,
            services,
            activity.getString(R.string.keypad_spell_checker_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_spell_checker_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_spell_checker)
            .setView(body)
            .setPositiveButton(R.string.keypad_spell_checker_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_spell_checker_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_spell_checker_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Text selection: how many apps could take selected
     * text, and whether MuseFlip is among them, in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A selection menu missing an app is otherwise
     * a guess between no app fitted and one Android hides.
     * Nothing here selects text, shows selected words,
     * opens another app or changes a default; other apps
     * are counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing the
     * app over a status, and the text copied is the text
     * shown.
     */
    private fun showTextSelection() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                Intent("android.intent.action.PROCESS_TEXT")
                    .setType("text/plain"),
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_text_selection_yes
                false -> R.string.keypad_text_selection_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val details = activity.getString(
            R.string.keypad_text_selection_body,
            count,
            own,
            activity.getString(R.string.keypad_text_selection_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_text_selection_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_text_selection)
            .setView(body)
            .setPositiveButton(R.string.keypad_text_selection_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_text_selection_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_text_selection_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Home screen: how many apps could be the home
     * screen, whether MuseFlip is among them, and where
     * the Home key goes -- MuseFlip, asks each time,
     * another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A Home press landing somewhere unexpected
     * is otherwise a guess about which default Android
     * holds. Nothing here opens a home screen, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text copied
     * is the text shown.
     */
    private fun showHomeScreen() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val homeIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_HOME)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                homeIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_home_screen_yes
                false -> R.string.keypad_home_screen_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    homeIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_home_screen_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_home_screen_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_home_screen_asks
                    else -> R.string.keypad_home_screen_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_home_screen_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_home_screen_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_home_screen_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_home_screen)
            .setView(body)
            .setPositiveButton(R.string.keypad_home_screen_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_home_screen_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_home_screen_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }


    /**
     * Menu Email app: how many apps could write an email,
     * whether MuseFlip is among them, and where an email
     * address tapped in a reply would open -- MuseFlip,
     * asks each time, another app, or no app at all -- in
     * one D-pad-scrollable dialog with Copy on the
     * positive button. A tap on an address landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here writes or sends an email, opens another app,
     * asks Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text copied
     * is the text shown.
     */
    private fun showEmailApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val emailIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                emailIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_email_app_yes
                false -> R.string.keypad_email_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    emailIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_email_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_email_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_email_app_asks
                    else -> R.string.keypad_email_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_email_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_email_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_email_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_email_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_email_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_email_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_email_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }


    /**
     * Menu Phone app: how many apps could dial a phone
     * number, whether MuseFlip is among them, and where
     * a phone number tapped in a reply would open --
     * MuseFlip, asks each time, another app, or no app
     * at all -- in one D-pad-scrollable dialog with Copy
     * on the positive button. A tap on a number landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here dials or calls a number, opens another app,
     * asks Android to choose, or changes a default;
     * other apps are counted once by package, never
     * named. Every lookup fails soft to unknown instead
     * of closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showPhoneApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val phoneIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                phoneIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_phone_app_yes
                false -> R.string.keypad_phone_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    phoneIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_phone_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_phone_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_phone_app_asks
                    else -> R.string.keypad_phone_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_phone_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_phone_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_phone_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_phone_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_phone_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_phone_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_phone_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Text message app: how many apps could write a
     * text message, whether MuseFlip is among them, and
     * where a text-message link tapped in a reply would
     * open -- MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable dialog
     * with Copy on the positive button. A tap on such a
     * link landing nowhere, or in an app never chosen,
     * is otherwise a guess about which default Android
     * holds. Nothing here writes or sends a text
     * message, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is
     * the text shown.
     */
    private fun showTextMessageApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val textIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                textIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_text_message_app_yes
                false -> R.string.keypad_text_message_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    textIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_text_message_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_text_message_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_text_message_app_asks
                    else -> R.string.keypad_text_message_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_text_message_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_text_message_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_text_message_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_text_message_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_text_message_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_text_message_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_text_message_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Maps app: how many apps could show a place
     * on a map, whether MuseFlip is among them, and
     * where a place link tapped in a reply would open
     * -- MuseFlip, asks each time, another app, or no
     * app at all -- in one D-pad-scrollable dialog with
     * Copy on the positive button. A tap on such a link
     * landing nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here shows a map or a place, opens
     * another app, asks Android to choose, or changes a
     * default; other apps are counted once by package,
     * never named. Every lookup fails soft to unknown
     * instead of closing the app over a status, and the
     * text copied is the text shown.
     */
    private fun showMapsApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val mapsIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                mapsIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_maps_app_yes
                false -> R.string.keypad_maps_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    mapsIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_maps_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_maps_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_maps_app_asks
                    else -> R.string.keypad_maps_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_maps_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_maps_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_maps_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_maps_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_maps_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_maps_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_maps_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Calendar app: how many apps could add a
     * calendar event, whether MuseFlip is among them,
     * and where a new calendar event would open
     * -- MuseFlip, asks each time, another app, or no
     * app at all -- in one D-pad-scrollable dialog with
     * Copy on the positive button. An event landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here adds or shows an event, opens
     * another app, asks Android to choose, or changes a
     * default; other apps are counted once by package,
     * never named. Every lookup fails soft to unknown
     * instead of closing the app over a status, and the
     * text copied is the text shown.
     */
    private fun showCalendarApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val calendarIntent = Intent(Intent.ACTION_INSERT).apply {
            type = "vnd.android.cursor.dir/event"
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                calendarIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_calendar_app_yes
                false -> R.string.keypad_calendar_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    calendarIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_calendar_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_calendar_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_calendar_app_asks
                    else -> R.string.keypad_calendar_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_calendar_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_calendar_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_calendar_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_calendar_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_calendar_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_calendar_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_calendar_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu PDF app: how many apps could open a PDF
     * file, whether MuseFlip is among them, and where
     * a PDF file would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded PDF landing nowhere, or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here opens
     * or downloads a PDF, opens another app, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showPdfApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val pdfIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/file.pdf"),
                "application/pdf",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                pdfIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_pdf_app_yes
                false -> R.string.keypad_pdf_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    pdfIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_pdf_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_pdf_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_pdf_app_asks
                    else -> R.string.keypad_pdf_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_pdf_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_pdf_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_pdf_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_pdf_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_pdf_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_pdf_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_pdf_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Image app: how many apps could open an
     * image file, whether MuseFlip is among them, and
     * where an image file would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared image landing nowhere,
     * or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here opens
     * or downloads an image, opens another app, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showImageApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val imageIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/image.jpg"),
                "image/*",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                imageIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_image_app_yes
                false -> R.string.keypad_image_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    imageIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_image_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_image_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_image_app_asks
                    else -> R.string.keypad_image_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_image_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_image_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_image_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_image_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_image_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_image_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_image_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Audio app: how many apps could play an
     * audio file, whether MuseFlip is among them, and
     * where an audio file would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared recording landing nowhere,
     * or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here opens, downloads
     * or plays an audio file, opens another app, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showAudioApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val audioIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/audio.mp3"),
                "audio/*",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                audioIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_audio_app_yes
                false -> R.string.keypad_audio_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    audioIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_audio_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_audio_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_audio_app_asks
                    else -> R.string.keypad_audio_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_audio_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_audio_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_audio_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_audio_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_audio_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_audio_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_audio_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Video app: how many apps could play a
     * video file, whether MuseFlip is among them, and
     * where a video file would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared video landing nowhere,
     * or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here opens, downloads
     * or plays a video file, opens another app, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showVideoApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val videoIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/video.mp4"),
                "video/*",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                videoIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_video_app_yes
                false -> R.string.keypad_video_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    videoIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_video_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_video_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_video_app_asks
                    else -> R.string.keypad_video_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_video_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_video_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_video_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_video_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_video_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_video_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_video_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Text file app: how many apps could open a
     * text file, whether MuseFlip is among them, and
     * where a text file would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared text file landing nowhere,
     * or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here opens, downloads
     * or edits a text file, opens another app, asks
     * Android to choose, or changes a default; other
     * apps are counted once by package, never named.
     * Every lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showTextFileApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val textFileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/notes.txt"),
                "text/plain",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                textFileIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_text_file_app_yes
                false -> R.string.keypad_text_file_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    textFileIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_text_file_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_text_file_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_text_file_app_asks
                    else -> R.string.keypad_text_file_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_text_file_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_text_file_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_text_file_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_text_file_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_text_file_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_text_file_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_text_file_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Archive app: how many apps could open a zip
     * archive, whether MuseFlip is among them, and where
     * a zip archive would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared zip archive landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or unpacks a zip archive,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showArchiveApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val archiveIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/files.zip"),
                "application/zip",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                archiveIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_archive_app_yes
                false -> R.string.keypad_archive_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    archiveIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_archive_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_archive_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_archive_app_asks
                    else -> R.string.keypad_archive_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_archive_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_archive_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_archive_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_archive_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_archive_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_archive_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_archive_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu E-book app: how many apps could open an
     * e-book, whether MuseFlip is among them, and where
     * an e-book would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared e-book landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or reads an e-book,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showEbookApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val ebookIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/book.epub"),
                "application/epub+zip",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                ebookIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_ebook_app_yes
                false -> R.string.keypad_ebook_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    ebookIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_ebook_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_ebook_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_ebook_app_asks
                    else -> R.string.keypad_ebook_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_ebook_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_ebook_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_ebook_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_ebook_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_ebook_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_ebook_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_ebook_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Spreadsheet app: how many apps could open an
     * spreadsheet, whether MuseFlip is among them, and where
     * a spreadsheet would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared spreadsheet landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a spreadsheet,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showSpreadsheetApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val spreadsheetIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/sheet.xlsx"),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                spreadsheetIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_spreadsheet_app_yes
                false -> R.string.keypad_spreadsheet_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    spreadsheetIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_spreadsheet_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_spreadsheet_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_spreadsheet_app_asks
                    else -> R.string.keypad_spreadsheet_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_spreadsheet_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_spreadsheet_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_spreadsheet_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_spreadsheet_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_spreadsheet_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_spreadsheet_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_spreadsheet_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Document app: how many apps could open a
     * document, whether MuseFlip is among them, and where
     * a document would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared document landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a document,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showDocumentApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val documentIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/document.docx"),
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                documentIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_document_app_yes
                false -> R.string.keypad_document_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    documentIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_document_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_document_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_document_app_asks
                    else -> R.string.keypad_document_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_document_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_document_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_document_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_document_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_document_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_document_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_document_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }


    /**
     * Menu Presentation app: how many apps could open a
     * presentation, whether MuseFlip is among them, and
     * where a presentation would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared presentation landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a presentation,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showPresentationApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val presentationIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/presentation.pptx"),
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                presentationIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_presentation_app_yes
                false -> R.string.keypad_presentation_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    presentationIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_presentation_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_presentation_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_presentation_app_asks
                    else -> R.string.keypad_presentation_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_presentation_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_presentation_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_presentation_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_presentation_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_presentation_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_presentation_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_presentation_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu CSV file app: how many apps could open a
     * CSV file, whether MuseFlip is among them, and
     * where a CSV file would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared CSV file landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a CSV file,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showCsvApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val csvIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/table.csv"),
                "text/csv",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                csvIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_csv_app_yes
                false -> R.string.keypad_csv_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    csvIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_csv_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_csv_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_csv_app_asks
                    else -> R.string.keypad_csv_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_csv_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_csv_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_csv_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_csv_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_csv_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_csv_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_csv_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Calendar file app: how many apps could open a
     * calendar file, whether MuseFlip is among them, and
     * where a calendar file would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared calendar file landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a calendar file,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showCalendarFileApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val calendarFileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/event.ics"),
                "text/calendar",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                calendarFileIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_calendar_file_app_yes
                false -> R.string.keypad_calendar_file_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    calendarFileIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_calendar_file_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_calendar_file_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_calendar_file_app_asks
                    else -> R.string.keypad_calendar_file_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_calendar_file_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_calendar_file_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_calendar_file_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_calendar_file_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_calendar_file_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_calendar_file_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_calendar_file_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Contact file app: how many apps could open a
     * contact file, whether MuseFlip is among them, and
     * where a contact file would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared contact file landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits a contact file,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showContactFileApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val contactFileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/contact.vcf"),
                "text/vcard",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                contactFileIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_contact_file_app_yes
                false -> R.string.keypad_contact_file_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    contactFileIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_contact_file_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_contact_file_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_contact_file_app_asks
                    else -> R.string.keypad_contact_file_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_contact_file_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_contact_file_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_contact_file_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_contact_file_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_contact_file_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_contact_file_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_contact_file_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu HTML file app: how many apps could open a
     * HTML file, whether MuseFlip is among them, and
     * where an HTML file would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded or shared HTML file landing
     * nowhere, or in an app never chosen, is otherwise a
     * guess about which default Android holds. Nothing
     * here opens, downloads or edits an HTML file,
     * opens another app, asks Android to choose, or
     * changes a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showHtmlFileApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val htmlFileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/page.html"),
                "text/html",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                htmlFileIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_html_file_app_yes
                false -> R.string.keypad_html_file_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    htmlFileIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_html_file_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_html_file_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_html_file_app_asks
                    else -> R.string.keypad_html_file_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_html_file_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_html_file_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_html_file_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_html_file_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_html_file_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_html_file_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_html_file_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu APK file app: how many apps could open an
     * APK file, whether MuseFlip is among them, and
     * where an APK file would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A downloaded update landing nowhere, or
     * in an app never chosen, is otherwise a guess
     * about which default Android holds. Nothing here
     * opens, downloads or installs an APK file, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft to
     * unknown instead of closing the app over a status,
     * and the text copied is the text shown.
     */
    private fun showApkFileApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val apkFileIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(
                Uri.parse("content://org.museflip.app/update.apk"),
                "application/vnd.android.package-archive",
            )
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                apkFileIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_apk_file_app_yes
                false -> R.string.keypad_apk_file_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    apkFileIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_apk_file_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_apk_file_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_apk_file_app_asks
                    else -> R.string.keypad_apk_file_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_apk_file_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_apk_file_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_apk_file_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_apk_file_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_apk_file_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_apk_file_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_apk_file_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Alarm app: how many apps could set an
     * alarm, whether MuseFlip is among them, and
     * where a new alarm would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in
     * one D-pad-scrollable dialog with Copy on the
     * positive button. An alarm landing nowhere, or
     * in an app never chosen, is otherwise a guess
     * about which default Android holds. Nothing here
     * sets, shows or dismisses an alarm, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showAlarmApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                alarmIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_alarm_app_yes
                false -> R.string.keypad_alarm_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    alarmIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_alarm_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_alarm_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_alarm_app_asks
                    else -> R.string.keypad_alarm_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_alarm_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_alarm_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_alarm_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_alarm_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_alarm_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_alarm_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_alarm_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Timer app: how many apps could set a
     * timer, whether MuseFlip is among them, and
     * where a new timer would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in
     * one D-pad-scrollable dialog with Copy on the
     * positive button. A timer landing nowhere, or
     * in an app never chosen, is otherwise a guess
     * about which default Android holds. Nothing here
     * sets, shows or dismisses a timer, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showTimerApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                timerIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_timer_app_yes
                false -> R.string.keypad_timer_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    timerIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_timer_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_timer_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_timer_app_asks
                    else -> R.string.keypad_timer_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_timer_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_timer_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_timer_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_timer_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_timer_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_timer_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_timer_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Voice recorder app: how many apps could
     * record a voice note, whether MuseFlip is among them, and
     * where a new recording would open -- MuseFlip, asks
     * each time, another app, or no app at all -- in
     * one D-pad-scrollable dialog with Copy on the
     * positive button. A recording landing nowhere, or
     * in an app never chosen, is otherwise a guess
     * about which default Android holds. Nothing here
     * starts or stops a recording, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showVoiceRecorderApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val recorderIntent = Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                recorderIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_voice_recorder_app_yes
                false -> R.string.keypad_voice_recorder_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    recorderIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_voice_recorder_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_voice_recorder_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_voice_recorder_app_asks
                    else -> R.string.keypad_voice_recorder_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_voice_recorder_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_voice_recorder_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_voice_recorder_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_voice_recorder_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_voice_recorder_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_voice_recorder_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_voice_recorder_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Camera app: how many apps could take a
     * photo, whether MuseFlip is among them, and where
     * a new photo would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the positive
     * button. A photo request landing nowhere, or in
     * an app never chosen, is otherwise a guess about
     * which default Android holds. Nothing here takes
     * a photo, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is
     * the text shown.
     */
    private fun showCameraApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                cameraIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_camera_app_yes
                false -> R.string.keypad_camera_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    cameraIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_camera_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_camera_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_camera_app_asks
                    else -> R.string.keypad_camera_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_camera_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_camera_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_camera_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_camera_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_camera_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_camera_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_camera_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Video camera app: how many apps could
     * record a video, whether MuseFlip is among
     * them, and where a new video would open --
     * MuseFlip, asks each time, another app, or no
     * app at all -- in one D-pad-scrollable dialog
     * with Copy on the positive button. A video
     * request landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here records a
     * video, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is
     * the text shown.
     */
    private fun showVideoCameraApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val videoIntent = Intent(MediaStore.ACTION_VIDEO_CAPTURE)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                videoIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_video_camera_app_yes
                false -> R.string.keypad_video_camera_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    videoIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_video_camera_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_video_camera_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_video_camera_app_asks
                    else -> R.string.keypad_video_camera_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_video_camera_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_video_camera_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_video_camera_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_video_camera_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_video_camera_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_video_camera_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_video_camera_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

/**
     * Menu Gallery app: how many apps could pick a
     * photo, whether MuseFlip is among them, and
     * where picking a photo would open -- MuseFlip,
     * asks each time, another app, or no app at all
     * -- in one D-pad-scrollable dialog with Copy on
     * the positive button. A photo request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here picks a photo, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showGalleryApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val galleryIntent = Intent(Intent.ACTION_PICK).apply {
            type = "image/*"
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                galleryIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_gallery_app_yes
                false -> R.string.keypad_gallery_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    galleryIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_gallery_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_gallery_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_gallery_app_asks
                    else -> R.string.keypad_gallery_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_gallery_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_gallery_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_gallery_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_gallery_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_gallery_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_gallery_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_gallery_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }


/**
     * Menu File picker app: how many apps could pick
     * a file, whether MuseFlip is among them, and
     * where picking a file would open -- MuseFlip,
     * asks each time, another app, or no app at all
     * -- in one D-pad-scrollable dialog with Copy on
     * the positive button. An attach request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here picks a file, opens
     * another app, asks Android to choose, or changes
     * a default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showFilePickerApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val filePickerIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                filePickerIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_file_picker_app_yes
                false -> R.string.keypad_file_picker_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    filePickerIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_file_picker_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_file_picker_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_file_picker_app_asks
                    else -> R.string.keypad_file_picker_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_file_picker_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_file_picker_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_file_picker_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_file_picker_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_file_picker_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_file_picker_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_file_picker_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

/**
     * Menu Document picker app: how many apps could
     * pick a document, whether MuseFlip is among
     * them, and where picking a document would open
     * -- MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable
     * dialog with Copy on the positive button. A
     * document request landing nowhere, or in an app
     * never chosen, is otherwise a guess about which
     * default Android holds. Nothing here picks a
     * document, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is
     * the text shown.
     */
    private fun showDocumentPickerApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val documentPickerIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                documentPickerIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_document_picker_app_yes
                false -> R.string.keypad_document_picker_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    documentPickerIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_document_picker_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_document_picker_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_document_picker_app_asks
                    else -> R.string.keypad_document_picker_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_document_picker_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_document_picker_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_document_picker_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_document_picker_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_document_picker_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_document_picker_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_document_picker_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Menu Folder picker app: how many apps could
     * pick a folder, whether MuseFlip is among
     * them, and where picking a folder would open
     * -- MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable
     * dialog with Copy on the positive button. A
     * folder request landing nowhere, or in an app
     * never chosen, is otherwise a guess about which
     * default Android holds. Nothing here picks a
     * folder, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of closing
     * the app over a status, and the text copied is
     * the text shown.
     */
    private fun showFolderPickerApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val folderPickerIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                folderPickerIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_folder_picker_app_yes
                false -> R.string.keypad_folder_picker_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    folderPickerIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_folder_picker_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_folder_picker_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_folder_picker_app_asks
                    else -> R.string.keypad_folder_picker_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_folder_picker_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_folder_picker_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_folder_picker_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_folder_picker_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_folder_picker_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_folder_picker_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_folder_picker_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Music app status: how many apps could play
     * music, whether MuseFlip is among them, and
     * where music would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the
     * positive button. A music request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here plays music, opens another
     * app, asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showMusicApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val musicIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_MUSIC)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                musicIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_music_app_yes
                false -> R.string.keypad_music_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    musicIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_music_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_music_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_music_app_asks
                    else -> R.string.keypad_music_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_music_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_music_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_music_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_music_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_music_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_music_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_music_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Calculator app status: how many apps could
     * do sums, whether MuseFlip is among them,
     * and where a calculator would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the
     * positive button. A sums request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here does sums, opens another
     * app, asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showCalculatorApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val calculatorIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_CALCULATOR)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                calculatorIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_calculator_app_yes
                false -> R.string.keypad_calculator_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    calculatorIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_calculator_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_calculator_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_calculator_app_asks
                    else -> R.string.keypad_calculator_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_calculator_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_calculator_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_calculator_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_calculator_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_calculator_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_calculator_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_calculator_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }


    /**
     * Contacts app status: how many apps could
     * show contacts, whether MuseFlip is among
     * them, and where contacts would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the
     * positive button. A contacts request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here shows contacts, opens another
     * app, asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showContactsApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val contactsIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_CONTACTS)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                contactsIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_contacts_app_yes
                false -> R.string.keypad_contacts_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    contactsIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_contacts_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_contacts_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_contacts_app_asks
                    else -> R.string.keypad_contacts_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_contacts_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_contacts_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_contacts_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_contacts_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_contacts_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_contacts_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_contacts_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Browser app status: how many apps could browse
     * the web, whether MuseFlip is among them, and
     * where web pages would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the
     * positive button. A page handed to the browser
     * landing nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here browses the web, opens another
     * app, asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showBrowserApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val browserIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_BROWSER)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                browserIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_browser_app_yes
                false -> R.string.keypad_browser_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    browserIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_browser_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_browser_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_browser_app_asks
                    else -> R.string.keypad_browser_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_browser_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_browser_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_browser_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_browser_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_browser_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_browser_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_browser_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * App store app status: how many apps could offer
     * more apps to install, whether MuseFlip is
     * among them, and where an app store would open
     * -- MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable
     * dialog with Copy on the positive button. An
     * install request landing nowhere, or in an app
     * never chosen, is otherwise a guess about which
     * default Android holds, and on a phone with no
     * Play Store whether any store exists at all is
     * the first question. Nothing here installs or
     * updates an app, opens another
     * app, asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails soft
     * to unknown instead of closing the app over a
     * status, and the text copied is the text shown.
     */
    private fun showStoreApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val storeIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_MARKET)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                storeIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_store_app_yes
                false -> R.string.keypad_store_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    storeIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_store_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_store_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_store_app_asks
                    else -> R.string.keypad_store_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_store_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_store_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_store_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_store_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_store_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_store_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_store_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Web search app status: how many apps could
     * search the web, whether MuseFlip is among
     * them, and where a web search would open --
     * MuseFlip, asks each time, another app, or no
     * app at all -- in one D-pad-scrollable dialog
     * with Copy on the positive button. A web
     * search request landing nowhere, or in an app
     * never chosen, is otherwise a guess about
     * which default Android holds. Nothing here
     * searches the web, opens another app, asks
     * Android to choose, or changes a default;
     * other apps are counted once by package,
     * never named. Every lookup fails soft to
     * unknown instead of closing the app over a
     * status, and the text copied is the text
     * shown.
     */
    private fun showWebSearchApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val webSearchIntent = Intent(Intent.ACTION_WEB_SEARCH)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                webSearchIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_web_search_app_yes
                false -> R.string.keypad_web_search_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    webSearchIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_web_search_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_web_search_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_web_search_app_asks
                    else -> R.string.keypad_web_search_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_web_search_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_web_search_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_web_search_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_web_search_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_web_search_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_web_search_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_web_search_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Assist app status: how many apps could
     * assist you, whether MuseFlip is among
     * them, and where assist would open --
     * MuseFlip, asks each time, another app, or no
     * app at all -- in one D-pad-scrollable dialog
     * with Copy on the positive button. An assist
     * request landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here assists
     * you, opens another app, asks Android to
     * choose, or changes a default; other apps are
     * counted once by package, never named. Every
     * lookup fails soft to unknown instead of
     * closing the app over a status, and the text
     * copied is the text shown.
     */
    private fun showAssistApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val assistIntent = Intent(Intent.ACTION_ASSIST)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                assistIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_assist_app_yes
                false -> R.string.keypad_assist_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    assistIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_assist_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_assist_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_assist_app_asks
                    else -> R.string.keypad_assist_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_assist_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_assist_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_assist_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_assist_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_assist_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_assist_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_assist_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Voice command app status: how many apps
     * could take a voice command, whether
     * MuseFlip is among them, and where a voice
     * command would open -- MuseFlip, asks each
     * time, another app, or no app at all -- in
     * one D-pad-scrollable dialog with Copy on
     * the positive button. A voice command
     * landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here takes
     * a voice command, opens another app, asks
     * Android to choose, or changes a default;
     * other apps are counted once by package,
     * never named. Every lookup fails soft to
     * unknown instead of closing the app over a
     * status, and the text copied is the text
     * shown.
     */
    private fun showVoiceCommandApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val voiceCommandIntent = Intent(Intent.ACTION_VOICE_COMMAND)
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                voiceCommandIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_voice_command_app_yes
                false -> R.string.keypad_voice_command_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    voiceCommandIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_voice_command_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_voice_command_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_voice_command_app_asks
                    else -> R.string.keypad_voice_command_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_voice_command_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_voice_command_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_voice_command_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_voice_command_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_voice_command_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_voice_command_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_voice_command_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Messaging app status: how many apps could
     * show your messages, whether MuseFlip is
     * among them, and where your messages would
     * open -- MuseFlip, asks each time, another
     * app, or no app at all -- in one
     * D-pad-scrollable dialog with Copy on the
     * positive button. A messages request landing
     * nowhere, or in an app never chosen, is
     * otherwise a guess about which default Android
     * holds. Nothing here shows your messages,
     * opens another app, asks Android to choose,
     * or changes a default; other apps are counted
     * once by package, never named. Every lookup
     * fails soft to unknown instead of closing the
     * app over a status, and the text copied is
     * the text shown. The APP_MESSAGING category
     * is written out in full rather than named.
     */
    private fun showMessagingApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val messagingIntent = Intent(Intent.ACTION_MAIN)
            .addCategory("android.intent.category.APP_MESSAGING")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                messagingIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_messaging_app_yes
                false -> R.string.keypad_messaging_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    messagingIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_messaging_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_messaging_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_messaging_app_asks
                    else -> R.string.keypad_messaging_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_messaging_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_messaging_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_messaging_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_messaging_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_messaging_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_messaging_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_messaging_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Dictionary app status: how many apps could
     * define a word, whether MuseFlip is among
     * them, and where a definition would open --
     * MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable
     * dialog with Copy on the positive button. A
     * define request landing nowhere, or in an
     * app never chosen, is otherwise a guess
     * about which default Android holds. Nothing
     * here defines a word, opens another app,
     * asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails
     * soft to unknown instead of closing the app
     * over a status, and the text copied is the
     * text shown. The DEFINE action is written
     * out in full because the named constant
     * only exists on newer Android (API 29) than
     * this phone runs (SDK 27); the string
     * itself is what Android matches either way.
     */
    private fun showDictionaryApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val dictionaryIntent = Intent("android.intent.action.DEFINE")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                dictionaryIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_dictionary_app_yes
                false -> R.string.keypad_dictionary_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    dictionaryIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_dictionary_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_dictionary_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_dictionary_app_asks
                    else -> R.string.keypad_dictionary_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_dictionary_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_dictionary_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_dictionary_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_dictionary_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_dictionary_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_dictionary_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_dictionary_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Translate app status: how many apps could
     * translate text, whether MuseFlip is among
     * them, and where a translation would open --
     * MuseFlip, asks each time, another app, or
     * no app at all -- in one D-pad-scrollable
     * dialog with Copy on the positive button. A
     * translate request landing nowhere, or in an
     * app never chosen, is otherwise a guess
     * about which default Android holds. Nothing
     * here translates text, opens another app,
     * asks Android to choose, or changes a
     * default; other apps are counted once by
     * package, never named. Every lookup fails
     * soft to unknown instead of closing the app
     * over a status, and the text copied is the
     * text shown. The TRANSLATE action is written
     * out in full because the named constant
     * only exists on newer Android (API 29) than
     * this phone runs (SDK 27); the string
     * itself is what Android matches either way.
     */
    private fun showTranslateApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val translateIntent = Intent("android.intent.action.TRANSLATE")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                translateIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_translate_app_yes
                false -> R.string.keypad_translate_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    translateIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_translate_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_translate_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_translate_app_asks
                    else -> R.string.keypad_translate_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_translate_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_translate_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_translate_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_translate_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_translate_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_translate_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_translate_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Files app status: how many apps could browse
     * and manage files, whether MuseFlip is among
     * them, and where the files app would open -- MuseFlip,
     * asks each time, another app, or no app at
     * all -- in one D-pad-scrollable dialog with
     * Copy on the positive button. A files
     * request landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here browses
     * or manages files, opens another app, asks Android
     * to choose, or changes a default; other apps
     * are counted once by package, never named.
     * Every lookup fails soft to unknown instead
     * of closing the app over a status, and the
     * text copied is the text shown. The category
     * is written out in full because the named
     * constant only exists on newer Android than
     * this phone runs; the string itself is what
     * Android matches either way.
     */
    private fun showFilesApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val filesIntent = Intent(Intent.ACTION_MAIN)
            .addCategory("android.intent.category.APP_FILES")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                filesIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_files_app_yes
                false -> R.string.keypad_files_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    filesIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_files_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_files_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_files_app_asks
                    else -> R.string.keypad_files_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_files_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_files_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_files_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_files_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_files_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_files_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_files_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Fitness app status: how many apps could track
     * fitness, whether MuseFlip is among them,
     * and where fitness would open -- MuseFlip,
     * asks each time, another app, or no app at
     * all -- in one D-pad-scrollable dialog with
     * Copy on the positive button. A fitness
     * request landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here tracks
     * fitness, opens another app, asks Android
     * to choose, or changes a default; other apps
     * are counted once by package, never named.
     * Every lookup fails soft to unknown instead
     * of closing the app over a status, and the
     * text copied is the text shown. The category
     * is written out in full because the named
     * constant only exists on newer Android than
     * this phone runs; the string itself is what
     * Android matches either way.
     */
    private fun showFitnessApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val fitnessIntent = Intent(Intent.ACTION_MAIN)
            .addCategory("android.intent.category.APP_FITNESS")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                fitnessIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_fitness_app_yes
                false -> R.string.keypad_fitness_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    fitnessIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_fitness_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_fitness_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_fitness_app_asks
                    else -> R.string.keypad_fitness_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_fitness_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_fitness_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_fitness_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_fitness_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_fitness_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_fitness_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_fitness_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * Weather app status: how many apps could show
     * the weather, whether MuseFlip is among them,
     * and where the weather would open -- MuseFlip,
     * asks each time, another app, or no app at
     * all -- in one D-pad-scrollable dialog with
     * Copy on the positive button. A weather
     * request landing nowhere, or in an app never
     * chosen, is otherwise a guess about which
     * default Android holds. Nothing here shows
     * the weather, opens another app, asks Android
     * to choose, or changes a default; other apps
     * are counted once by package, never named.
     * Every lookup fails soft to unknown instead
     * of closing the app over a status, and the
     * text copied is the text shown. The category
     * is written out in full because the named
     * constant only exists on newer Android than
     * this phone runs; the string itself is what
     * Android matches either way.
     */
    private fun showWeatherApp() {
        val unknown = activity.getString(R.string.keypad_app_details_unknown)
        val weatherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory("android.intent.category.APP_WEATHER")
        val receivers = runCatching {
            activity.packageManager.queryIntentActivities(
                weatherIntent,
                PackageManager.MATCH_DEFAULT_ONLY,
            ).mapNotNull { it.activityInfo?.packageName }.distinct()
        }.getOrNull()
        val count = receivers?.size?.toString() ?: unknown
        val own = activity.getString(
            when (receivers?.contains(activity.packageName)) {
                true -> R.string.keypad_weather_app_yes
                false -> R.string.keypad_weather_app_no
                null -> R.string.keypad_app_details_unknown
            }
        )
        val destination = run {
            val lookup = runCatching {
                activity.packageManager.resolveActivity(
                    weatherIntent,
                    PackageManager.MATCH_DEFAULT_ONLY,
                )
            }
            if (lookup.isFailure) return@run unknown
            val resolved = lookup.getOrNull()
                ?: return@run activity.getString(
                    R.string.keypad_weather_app_none
                )
            val info = resolved.activityInfo ?: return@run unknown
            activity.getString(
                when {
                    info.packageName == activity.packageName ->
                        R.string.keypad_weather_app_museflip
                    info.packageName == "android" ||
                        info.name == "android.app.ResolverActivity" ->
                        R.string.keypad_weather_app_asks
                    else -> R.string.keypad_weather_app_another
                }
            )
        }
        val details = activity.getString(
            R.string.keypad_weather_app_body,
            count,
            own,
            destination,
            activity.getString(R.string.keypad_weather_app_not_named),
        )
        val body = scrollableDialogMessage(
            activity,
            details + "\n\n" +
                activity.getString(R.string.keypad_weather_app_hint),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_weather_app)
            .setView(body)
            .setPositiveButton(R.string.keypad_weather_app_copy) { _, _ ->
                toast(
                    activity.getString(
                        if (activity.copyText(details)) {
                            R.string.keypad_weather_app_copied
                        } else {
                            R.string.keypad_copy_failed
                        }
                    )
                )
            }
            .setNegativeButton(R.string.keypad_weather_app_ok, null)
            .showOrNull()
            // 1 copies and 2 closes, matching the numbers in the
            // button labels; right softkey still cancels.
            ?.buttonsByNumber(
                DialogInterface.BUTTON_POSITIVE,
                DialogInterface.BUTTON_NEGATIVE,
            ) ?: run { dialogFailed(); return }
        body.post { body.requestFocus() }
    }

    /**
     * A menu dialog that cannot open (window gone under the press)
     * says so and leaves the user on the page, like the menu itself
     * already does, instead of throwing out of the row that asked
     * for it. Nothing the dialog would have confirmed has happened
     * yet at that point, so staying put is always the safe answer.
     */
    private fun dialogFailed() {
        toast(activity.getString(R.string.keypad_dialog_failed))
    }

    private fun toast(message: String) {
        // A toast is how failures get reported; it must never become
        // one itself (dead window token, torn-down context).
        runCatching { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
    }

    /** evaluateJavascript hands back a JSON-encoded value ("null", "\"text\""). */
    private fun parseJsString(value: String?): String? {
        if (value.isNullOrEmpty() || value == "null") return null
        return try {
            JSONTokener(value).nextValue() as? String
        } catch (t: Throwable) {
            null
        }
    }

    private companion object {
        val HANDLED_KEYS = setOf(
            KeyEvent.KEYCODE_SOFT_LEFT,
            KeyEvent.KEYCODE_SOFT_RIGHT,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_CALL,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_POUND,
            KeyEvent.KEYCODE_STAR,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_SEARCH,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_BOOKMARK,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_GUIDE,
            KeyEvent.KEYCODE_EXPLORER,
            KeyEvent.KEYCODE_ENVELOPE,
            KeyEvent.KEYCODE_ASSIST,
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_ZOOM_IN,
            KeyEvent.KEYCODE_ZOOM_OUT,
            KeyEvent.KEYCODE_F1,
            KeyEvent.KEYCODE_F2,
            KeyEvent.KEYCODE_F3,
            KeyEvent.KEYCODE_F4,
            KeyEvent.KEYCODE_F5,
            KeyEvent.KEYCODE_F6,
            KeyEvent.KEYCODE_F7,
            KeyEvent.KEYCODE_F8,
            KeyEvent.KEYCODE_F9,
            KeyEvent.KEYCODE_F10,
            KeyEvent.KEYCODE_F11,
            KeyEvent.KEYCODE_F12,
            KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_G,
            KeyEvent.KEYCODE_L,
            KeyEvent.KEYCODE_K,
            KeyEvent.KEYCODE_E,
            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_T,
            KeyEvent.KEYCODE_N,
            KeyEvent.KEYCODE_W,
            KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_J,
            KeyEvent.KEYCODE_O,
            KeyEvent.KEYCODE_P,
            KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_COMMA,
            KeyEvent.KEYCODE_PERIOD,
            KeyEvent.KEYCODE_SLASH,
            KeyEvent.KEYCODE_EQUALS,
            KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_NUMPAD_ADD,
            KeyEvent.KEYCODE_MINUS,
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
            KeyEvent.KEYCODE_0,
            KeyEvent.KEYCODE_NUMPAD_0,
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_V,
            KeyEvent.KEYCODE_X,
            KeyEvent.KEYCODE_Z,
            KeyEvent.KEYCODE_Y,
            KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_INSERT,
        )

        /** Function keys borrowed bare or with Ctrl/Shift, never Alt/Meta. */
        val FUNCTION_KEYS = setOf(
            KeyEvent.KEYCODE_F1,
            KeyEvent.KEYCODE_F2,
            KeyEvent.KEYCODE_F3,
            KeyEvent.KEYCODE_F4,
            KeyEvent.KEYCODE_F5,
            KeyEvent.KEYCODE_F6,
            KeyEvent.KEYCODE_F7,
            KeyEvent.KEYCODE_F8,
            KeyEvent.KEYCODE_F9,
            KeyEvent.KEYCODE_F10,
            KeyEvent.KEYCODE_F11,
            KeyEvent.KEYCODE_F12,
        )

        /** Keys borrowed only with Ctrl held (see handle). */
        val CTRL_SHORTCUT_KEYS = setOf(
            KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_G,
            KeyEvent.KEYCODE_L,
            KeyEvent.KEYCODE_K,
            KeyEvent.KEYCODE_E,
            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_T,
            KeyEvent.KEYCODE_N,
            KeyEvent.KEYCODE_W,
            KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_J,
            KeyEvent.KEYCODE_O,
            KeyEvent.KEYCODE_P,
            KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_COMMA,
            KeyEvent.KEYCODE_PERIOD,
            KeyEvent.KEYCODE_SLASH,
            KeyEvent.KEYCODE_EQUALS,
            KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_NUMPAD_ADD,
            KeyEvent.KEYCODE_MINUS,
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
            KeyEvent.KEYCODE_0,
            KeyEvent.KEYCODE_NUMPAD_0,
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_V,
            KeyEvent.KEYCODE_X,
            KeyEvent.KEYCODE_Z,
            KeyEvent.KEYCODE_Y,
            // Forward-delete is not here: Shift+Delete cuts without
            // Ctrl, so its own guard in handle() sorts every Delete
            // combination instead of this Ctrl-only one.
        )

        /**
         * Idempotent page helper. Re-evaluated before every key action so it
         * survives SPA navigations without a document-start registration;
         * the guard makes repeat installs a no-op.
         */
        val HELPER_JS = """
            (function () {
              // Guard names the newest helper function, so a page still
              // running an older install gets the current one on next key.
              if (window.__flipgpt && window.__flipgpt.copyLastQuote) return;
              var cursor = null;
              // A cut waiting on the clipboard: cutText stashes what it
              // would remove, confirmCut removes it, cancelCut drops it.
              var pendingCut = null;
              function ensureStyle() {
                if (document.getElementById('flipgpt-key-style')) return;
                var s = document.createElement('style');
                s.id = 'flipgpt-key-style';
                s.textContent =
                  '.flipgpt-key-focus{outline:3px solid #F09609 !important;' +
                  'outline-offset:2px !important;border-radius:4px !important;}' +
                  /* Single indicator ownership (Joe, Dec 24 2026): while the
                     orange keypad highlight is up, the page/browser blue
                     focus ring must not show as a second highlighter. Real
                     focus (typing) removes keypad mode, so the composer's
                     own ring/caret is then the only indicator. */
                  'html.flipgpt-keypad-mode *:focus{outline:none !important;' +
                  'box-shadow:none !important;}' +
                  /* Hover-only controls (a reply action bar at opacity 0
                     until the mouse arrives) would take the orange
                     outline invisibly: opacity hides the outline too,
                     and on an ancestor it hides the whole subtree.
                     The highlighted element and its ancestors are forced
                     opaque while highlighted, so the one indicator is
                     actually seen; the classes come off when it moves. */
                  '.flipgpt-key-focus,.flipgpt-key-reveal{' +
                  'opacity:1 !important;}';
                (document.head || document.documentElement).appendChild(s);
              }
              function visible(el) {
                if (!el || !el.getBoundingClientRect) return false;
                var r = el.getBoundingClientRect();
                if (r.width < 4 || r.height < 4) return false;
                var st = window.getComputedStyle(el);
                // pointer-events:none marks a closed overlay's controls
                // (and other non-interactive decoration): stepping onto
                // one highlights something Center cannot really press.
                // Opacity is NOT excluded here: hover-only bars sit at
                // opacity 0 and are exactly what the keypad must reach;
                // mark() forces them opaque while highlighted instead.
                return st.display !== 'none' &&
                  st.visibility !== 'hidden' &&
                  st.pointerEvents !== 'none';
              }
              function isEditable(el) {
                if (!el) return false;
                var tag = (el.tagName || '').toLowerCase();
                if (tag === 'textarea') return true;
                if (tag === 'input') {
                  var t = (el.type || 'text').toLowerCase();
                  return ['text','search','email','password','url','tel','number'].indexOf(t) >= 0;
                }
                return el.isContentEditable === true;
              }
              function composer() {
                var sels = ['div[contenteditable="true"][role="textbox"]',
                  '[contenteditable="true"][aria-label*="message" i]',
                  '[role="textbox"][aria-label*="message" i]',
                  'div[contenteditable="true"]', 'textarea[placeholder]',
                  'textarea'];
                for (var i = 0; i < sels.length; i++) {
                  var el = document.querySelector(sels[i]);
                  if (el && visible(el)) return el;
                }
                return null;
              }
              function focusables() {
                var sel = 'a[href],button,input,textarea,select,img,video,audio,summary,' +
                  'label[for],[contenteditable="true"],[role="button"],' +
                  '[role="switch"],[role="checkbox"],[role="radio"],' +
                  '[role="menuitem"],[role="tab"],[role="link"],[tabindex]';
                var all = document.querySelectorAll(sel);
                var cands = [];
                for (var i = 0; i < all.length; i++) {
                  var el = all[i];
                  if (el.disabled) continue;
                  if ((el.type || '').toLowerCase() === 'hidden') continue;
                  if (el.getAttribute && el.getAttribute('tabindex') === '-1' &&
                      !isEditable(el)) continue;
                  if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue;
                  if (el.closest && el.closest('[aria-hidden="true"]')) continue;
                  if (!visible(el)) continue;
                  // Images are highlightable so Center can open share/save,
                  // but skip icons/avatars too small to be the point.
                  if ((el.tagName || '').toLowerCase() === 'img') {
                    var ir = el.getBoundingClientRect();
                    if (ir.width < 48 || ir.height < 48) continue;
                    if (!el.currentSrc && !el.src) continue;
                  }
                  // Players are highlightable so Center can play or
                  // pause them (their own controls are touch targets),
                  // but a player with no real size is a background
                  // sound or a tracking pixel with a soundtrack, not
                  // a stop. A sound player's bar is wide and short,
                  // so the height bar is lower than an image's.
                  var mediaTag = (el.tagName || '').toLowerCase();
                  if (mediaTag === 'video' || mediaTag === 'audio') {
                    var mr = el.getBoundingClientRect();
                    if (mr.width < 48 || mr.height < 24) continue;
                  }
                  cands.push(el);
                }
                // Cap the walk at 300 stops so a huge page stays
                // steppable, but keep BOTH ends: a long chat puts the
                // composer and the latest reply controls last in the
                // page, and a first-300 cap made exactly those
                // unreachable by D-pad. The head keeps the page's own
                // navigation; the tail, where the conversation now is,
                // gets the larger share.
                if (cands.length > 300) {
                  cands = cands.slice(0, 75).concat(cands.slice(-225));
                }
                var out = [];
                for (var j = 0; j < cands.length; j++) {
                  var cand = cands[j];
                  // One stop per control: skip elements nested inside an
                  // already-kept one (a span in a button, the input inside
                  // its label). Images stay even inside links, so Center
                  // can still offer share/save on them.
                  var nested = false;
                  if ((cand.tagName || '').toLowerCase() !== 'img') {
                    for (var k = 0; k < out.length; k++) {
                      if (out[k].contains && out[k].contains(cand)) { nested = true; break; }
                    }
                  }
                  if (!nested) out.push(cand);
                }
                return out;
              }
              function clearReveal() {
                var old = document.querySelectorAll('.flipgpt-key-reveal');
                for (var i = 0; i < old.length; i++) {
                  old[i].classList.remove('flipgpt-key-reveal');
                }
              }
              function mark(el) {
                ensureStyle();
                // Orange owns the indicator: drop any real DOM focus (the
                // blue ring) wherever it sits, including on el itself.
                // Stepping only runs while not editing, so this never
                // yanks focus out of a box the user is typing in; typing
                // entry goes through realFocus() instead.
                var ae = document.activeElement;
                if (ae && ae !== document.body &&
                    ae !== document.documentElement && ae.blur) {
                  try { ae.blur(); } catch (e) {}
                }
                var old = document.querySelectorAll('.flipgpt-key-focus');
                for (var i = 0; i < old.length; i++) {
                  if (old[i] !== el) old[i].classList.remove('flipgpt-key-focus');
                }
                cursor = el;
                clearReveal();
                if (el) {
                  document.documentElement.classList.add('flipgpt-keypad-mode');
                  el.classList.add('flipgpt-key-focus');
                  // Reveal hover-only ancestors (see ensureStyle): an
                  // opacity-0 action bar would otherwise swallow the
                  // highlight whole. Stops below body/html.
                  var anc = el.parentElement;
                  while (anc && anc !== document.body &&
                      anc !== document.documentElement) {
                    anc.classList.add('flipgpt-key-reveal');
                    anc = anc.parentElement;
                  }
                  try { el.scrollIntoView({block: 'center', inline: 'nearest'}); } catch (e) {}
                } else {
                  document.documentElement.classList.remove('flipgpt-keypad-mode');
                }
              }
              // Remove orange WITHOUT blurring: clearMark is how the
              // indicator is handed to real focus (typing), so blurring
              // here would yank focus straight back out of the box.
              function clearMark() {
                var old = document.querySelectorAll('.flipgpt-key-focus');
                for (var i = 0; i < old.length; i++) {
                  old[i].classList.remove('flipgpt-key-focus');
                }
                clearReveal();
                cursor = null;
                document.documentElement.classList.remove('flipgpt-keypad-mode');
              }
              // Hand the indicator to real focus for typing: if the focus
              // lands, orange and keypad mode go away so only the page's
              // own ring/caret shows; if it does not land (focus guard,
              // hidden field), orange stays as the sole indicator.
              function realFocus(el) {
                window.__flipgptKeyFocusUntil = Date.now() + 5000;
                try { el.focus(); } catch (e) {}
                if (document.activeElement === el) {
                  clearMark();
                  return true;
                }
                mark(el);
                return false;
              }
              // After a Center/voice/new-chat click: a click often leaves
              // real focus (blue ring) on the clicked control, or moves it
              // into a text box the page opened. If a text box took focus,
              // typing owns the indicator; otherwise blur and re-mark so
              // orange is the only highlighter and stepping resumes here.
              function afterClick(el) {
                var ae = document.activeElement;
                if (ae && isEditable(ae)) { clearMark(); return; }
                if (el && el.isConnected && visible(el)) { mark(el); return; }
                if (ae && ae.blur && ae !== document.body &&
                    ae !== document.documentElement) {
                  try { ae.blur(); } catch (e) {}
                }
                clearMark();
              }
              function liveCursor() {
                if (cursor && cursor.isConnected && visible(cursor)) return cursor;
                cursor = null;
                return null;
              }
              // The text box menu Paste / Select all act on: the box
              // being typed in, else the highlighted box, else the
              // composer, else the first sign-in field on the page.
              function editableTarget() {
                var ae = document.activeElement;
                if (isEditable(ae) && visible(ae)) return ae;
                var cur = liveCursor();
                if (cur && isEditable(cur)) return cur;
                var el = composer();
                if (el) return el;
                var inputs = document.querySelectorAll('input,textarea');
                for (var i = 0; i < inputs.length; i++) {
                  if (isEditable(inputs[i]) && visible(inputs[i])) {
                    return inputs[i];
                  }
                }
                return null;
              }
              // Scrollable regions, largest first: the page root plus any
              // big inner scroller (a chat transcript usually scrolls in
              // a div, not the document).
              function scrollCandidates() {
                var cands = [];
                var root = document.scrollingElement || document.documentElement;
                if (root) cands.push(root);
                var divs = document.querySelectorAll('main,div');
                for (var i = 0; i < divs.length; i++) {
                  var el = divs[i];
                  if (el.scrollHeight > el.clientHeight + 40 && el.clientHeight > 200) {
                    cands.push(el);
                  }
                }
                cands.sort(function (a, b) {
                  return (b.clientWidth * b.clientHeight) - (a.clientWidth * a.clientHeight);
                });
                return cands;
              }
              // Which player a menu row acts on: the highlighted
              // one first, else the one actually playing, else the
              // first player with a real size (the same bar the
              // stepping walk uses, so a background sound is never
              // the target). Shared by seek, mute, volume, speed,
              // restart, loop, captions, full screen and position.
              function playerTarget() {
                function isPlayer(el) {
                  var t = (el && el.tagName || '').toLowerCase();
                  return t === 'video' || t === 'audio';
                }
                var target = liveCursor();
                if (isPlayer(target)) return target;
                var players = document.querySelectorAll('video,audio');
                var first = null;
                for (var i = 0; i < players.length; i++) {
                  var p = players[i];
                  if (!visible(p)) continue;
                  var r = p.getBoundingClientRect();
                  if (r.width < 48 || r.height < 24) continue;
                  if (!first) first = p;
                  if (!p.paused && !p.ended) return p;
                }
                return first;
              }
              window.__flipgpt = {
                revealHighlight: true,
                mediaFullscreen: true,
                isEditing: function () { return isEditable(document.activeElement); },
                blurEditing: function () {
                  var el = document.activeElement;
                  if (!isEditable(el)) return false;
                  el.blur();
                  // Keep the highlight on the box just left, so Left/Right
                  // stepping resumes from there instead of from the top.
                  mark(el);
                  return true;
                },
                scrollPage: function (dir) {
                  var cands = scrollCandidates();
                  for (var j = 0; j < cands.length; j++) {
                    var c = cands[j];
                    var max = c.scrollHeight - c.clientHeight;
                    if (max <= 0) continue;
                    if (dir > 0 && c.scrollTop >= max - 2) continue;
                    if (dir < 0 && c.scrollTop <= 2) continue;
                    c.scrollTop = Math.max(0, Math.min(max,
                      c.scrollTop + dir * Math.round(c.clientHeight * 0.65)));
                    return true;
                  }
                  return false;
                },
                // Menu Top/Bottom: same scrollable the D-pad drives, taken
                // straight to its start (dir -1) or end (dir 1). False
                // when nothing scrolls or it is already at that edge, so
                // the menu can say so instead of silently doing nothing.
                scrollEdge: function (dir) {
                  var cands = scrollCandidates();
                  for (var j = 0; j < cands.length; j++) {
                    var c = cands[j];
                    var max = c.scrollHeight - c.clientHeight;
                    if (max <= 0) continue;
                    if (dir > 0 && c.scrollTop >= max - 2) continue;
                    if (dir < 0 && c.scrollTop <= 2) continue;
                    c.scrollTop = dir > 0 ? max : 0;
                    return true;
                  }
                  return false;
                },
                // Menu Previous/Next message: jump to the start of the
                // next message below the top of the screen, or the
                // previous one above it, so a long chat reads message
                // by message. Only blocks the page marks as messages
                // count (article, article role, message author role or
                // message test id); a guessed div could land anywhere,
                // so unmarked pages report 'none' and the user scrolls.
                // Nested marks keep the outermost block, and a block
                // holding the message box is the whole chat, not a
                // message. 'edge' means messages exist but none is
                // loaded in that direction. The orange outline lands on
                // the message (single indicator; mark blurs real
                // focus), scrolled to its start, not its middle.
                jumpMessage: function (dir) {
                  var sel = 'article,[role="article"],' +
                    '[data-message-author-role],[data-testid*="message" i]';
                  var all = document.querySelectorAll(sel);
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.getBoundingClientRect().height < 24) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var msgs = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) msgs.push(found[j]);
                  }
                  if (!msgs.length) return 'none';
                  msgs.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = null;
                  if (dir > 0) {
                    for (var m = 0; m < msgs.length; m++) {
                      if (msgs[m].getBoundingClientRect().top > 24) {
                        target = msgs[m]; break;
                      }
                    }
                  } else {
                    for (var n = msgs.length - 1; n >= 0; n--) {
                      if (msgs[n].getBoundingClientRect().top < -24) {
                        target = msgs[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  try {
                    target.scrollIntoView({block: 'start', inline: 'nearest'});
                  } catch (e) {}
                  return 'jumped';
                },
                // Menu Previous/Next heading: the same jump inside
                // one long reply, section by section. Only real
                // headings count (h1 to h6, or a heading role);
                // bold text is never guessed at. A heading holding
                // the message box is page chrome, not a section,
                // and nested heading marks keep the outermost one.
                // The answer names the heading landed on (capped,
                // so the toast stays a name and not a paragraph);
                // 'edge' means headings exist but none is loaded
                // in that direction, 'none' that there are none.
                jumpHeading: function (dir) {
                  var sel = 'h1,h2,h3,h4,h5,h6,[role="heading"]';
                  var all = document.querySelectorAll(sel);
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var heads = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) heads.push(found[j]);
                  }
                  if (!heads.length) return 'none';
                  heads.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = null;
                  if (dir > 0) {
                    for (var m = 0; m < heads.length; m++) {
                      if (heads[m].getBoundingClientRect().top > 24) {
                        target = heads[m]; break;
                      }
                    }
                  } else {
                    for (var n = heads.length - 1; n >= 0; n--) {
                      if (heads[n].getBoundingClientRect().top < -24) {
                        target = heads[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  try {
                    target.scrollIntoView({block: 'start', inline: 'nearest'});
                  } catch (e) {}
                  var title = (target.textContent || '')
                    .replace(/\s+/g, ' ').trim();
                  if (title.length > 80) {
                    title = title.slice(0, 79).trim() + '…';
                  }
                  return 'jumped:' + title;
                },
                // Menu Previous/Next code block: the same jump
                // between the code blocks in a reply. Only real
                // pre blocks count; inline code in a sentence is
                // never a stop. A block holding the message box
                // is page chrome, not code, and nested blocks
                // keep the outermost one. The answer names the
                // first line landed on (capped, so the toast
                // stays a name and not a listing); 'edge' means
                // blocks exist but none is loaded in that
                // direction, 'none' that there are none.
                jumpCodeBlock: function (dir) {
                  var all = document.querySelectorAll('pre');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var blocks = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) blocks.push(found[j]);
                  }
                  if (!blocks.length) return 'none';
                  blocks.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = null;
                  if (dir > 0) {
                    for (var m = 0; m < blocks.length; m++) {
                      if (blocks[m].getBoundingClientRect().top > 24) {
                        target = blocks[m]; break;
                      }
                    }
                  } else {
                    for (var n = blocks.length - 1; n >= 0; n--) {
                      if (blocks[n].getBoundingClientRect().top < -24) {
                        target = blocks[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  try {
                    target.scrollIntoView({block: 'start', inline: 'nearest'});
                  } catch (e) {}
                  var lines = (target.textContent || '').split(/\r?\n/);
                  var first = '';
                  for (var p = 0; p < lines.length; p++) {
                    first = lines[p].replace(/\s+/g, ' ').trim();
                    if (first) break;
                  }
                  if (first.length > 80) {
                    first = first.slice(0, 79).trim() + '…';
                  }
                  return 'jumped:' + first;
                },
                // Menu Previous/Next table: the same jump
                // between the tables in a reply. Only real
                // tables count (a table element or a table
                // role); layout is never guessed at. A table
                // holding the message box is page chrome, not
                // content, and nested tables keep the
                // outermost one. The answer names the table
                // landed on (its label, else its first words,
                // capped); 'edge' means tables exist but none
                // is loaded in that direction, 'none' that
                // there are none.
                jumpTable: function (dir) {
                  var all = document.querySelectorAll(
                    'table,[role="table"]');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var tables = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) tables.push(found[j]);
                  }
                  if (!tables.length) return 'none';
                  tables.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = null;
                  if (dir > 0) {
                    for (var m = 0; m < tables.length; m++) {
                      if (tables[m].getBoundingClientRect().top > 24) {
                        target = tables[m]; break;
                      }
                    }
                  } else {
                    for (var n = tables.length - 1; n >= 0; n--) {
                      if (tables[n].getBoundingClientRect().top < -24) {
                        target = tables[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  try {
                    target.scrollIntoView({block: 'start', inline: 'nearest'});
                  } catch (e) {}
                  var name = '';
                  if (target.getAttribute) {
                    name = (target.getAttribute('aria-label') || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  if (!name) {
                    name = (target.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  if (name.length > 80) {
                    name = name.slice(0, 79).trim() + '…';
                  }
                  return 'jumped:' + name;
                },
                // Menu Previous/Next list: the same jump
                // between the lists in a reply. Only real
                // lists count (a ul or ol element or a list
                // role) and only with at least two items, so
                // a lone bullet is never a stop. A list in
                // the page navigation, header, footer, sidebar
                // or a form is page chrome, not content, and
                // a list holding the message box is chrome
                // too; nested lists keep the outermost one.
                // The answer names the list landed on (its
                // label, else its first item, capped);
                // 'edge' means lists exist but none is loaded
                // in that direction, 'none' that there are
                // none.
                jumpList: function (dir) {
                  var all = document.querySelectorAll(
                    'ul,ol,[role="list"]');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    if (el.closest && el.closest(
                        'nav,header,footer,aside,form')) continue;
                    var items = el.querySelectorAll ?
                      el.querySelectorAll('li,[role="listitem"]') : [];
                    if (items.length < 2) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var lists = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) lists.push(found[j]);
                  }
                  if (!lists.length) return 'none';
                  lists.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = null;
                  if (dir > 0) {
                    for (var m = 0; m < lists.length; m++) {
                      if (lists[m].getBoundingClientRect().top > 24) {
                        target = lists[m]; break;
                      }
                    }
                  } else {
                    for (var n = lists.length - 1; n >= 0; n--) {
                      if (lists[n].getBoundingClientRect().top < -24) {
                        target = lists[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  try {
                    target.scrollIntoView({block: 'start', inline: 'nearest'});
                  } catch (e) {}
                  var name = '';
                  if (target.getAttribute) {
                    name = (target.getAttribute('aria-label') || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  if (!name && target.querySelectorAll) {
                    var firstItems = target.querySelectorAll(
                      'li,[role="listitem"]');
                    if (firstItems.length) {
                      name = (firstItems[0].textContent || '')
                        .replace(/\s+/g, ' ').trim();
                    }
                  }
                  if (!name) {
                    name = (target.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  if (name.length > 80) {
                    name = name.slice(0, 79).trim() + '…';
                  }
                  return 'jumped:' + name;
                },
                // Menu Reading position: how far through the
                // page the scroll sits, for a long reply with
                // no scrollbar thumb worth squinting at. It
                // reads the same scroller the D-pad drives
                // (the largest one that can actually scroll)
                // and only looks: nothing moves and the
                // highlight stays where it is. The answer is
                // the percent through that scroller, plus the
                // nearest real heading at or above the top of
                // the screen when there is one (page chrome
                // headings in a header or sidebar never count,
                // and the name is capped so the toast stays a
                // name). A page that fits on one screen says
                // 'fits' instead of inventing a percentage.
                readingPosition: function () {
                  var cands = scrollCandidates();
                  var scroller = null;
                  var max = 0;
                  for (var j = 0; j < cands.length; j++) {
                    var range = cands[j].scrollHeight -
                      cands[j].clientHeight;
                    if (range > 2) {
                      scroller = cands[j];
                      max = range;
                      break;
                    }
                  }
                  if (!scroller) return 'fits';
                  var top = Math.max(0, Math.min(max,
                    scroller.scrollTop || 0));
                  var pct = Math.round(top / max * 100);
                  var all = document.querySelectorAll(
                    'h1,h2,h3,h4,h5,h6,[role="heading"]');
                  var box = composer();
                  var name = '';
                  var nameTop = null;
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    if (el.closest && el.closest(
                        'nav,header,footer,aside,form')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    var headTop = el.getBoundingClientRect().top;
                    if (headTop > 24) continue;
                    if (nameTop === null || headTop > nameTop) {
                      nameTop = headTop;
                      name = text;
                    }
                  }
                  if (name.length > 60) {
                    name = name.slice(0, 59).trim() + '…';
                  }
                  return 'pos:' + pct + (name ? '|' + name : '');
                },
                // Menu Previous/Next text box: the same jump
                // between the boxes that can be typed in, for
                // sign-in forms whose email, password and code
                // boxes sit far apart in highlight steps. Only
                // editable, enabled, writable boxes count, and
                // a box nested inside another editable box is
                // the same stop, not a second one. Stepping is
                // from the box being typed in or highlighted
                // when there is one, else from the screen top
                // like the other jumps. The box landed on is
                // highlighted, not focused: Center starts
                // typing there, so orange stays the only
                // indicator until then. The answer names the
                // box by its label or placeholder, never by
                // anything typed in it; 'edge' means boxes
                // exist but none is earlier/later, 'none'
                // that there are none.
                jumpField: function (dir) {
                  var all = document.querySelectorAll(
                    'input,textarea,[contenteditable="true"]');
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!isEditable(el)) continue;
                    if (el.disabled || el.readOnly) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-disabled') === 'true') {
                      continue;
                    }
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    found.push(el);
                  }
                  var fields = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) fields.push(found[j]);
                  }
                  if (!fields.length) return 'none';
                  fields.sort(function (a, b) {
                    var ra = a.getBoundingClientRect();
                    var rb = b.getBoundingClientRect();
                    return (ra.top - rb.top) || (ra.left - rb.left);
                  });
                  var anchor = null;
                  var ae = document.activeElement;
                  if (ae && fields.indexOf(ae) >= 0) {
                    anchor = ae;
                  } else {
                    var cur = liveCursor();
                    if (cur && fields.indexOf(cur) >= 0) anchor = cur;
                  }
                  var target = null;
                  if (anchor) {
                    target = fields[fields.indexOf(anchor) +
                      (dir > 0 ? 1 : -1)] || null;
                  } else if (dir > 0) {
                    for (var m = 0; m < fields.length; m++) {
                      if (fields[m].getBoundingClientRect().top > 24) {
                        target = fields[m]; break;
                      }
                    }
                  } else {
                    for (var n = fields.length - 1; n >= 0; n--) {
                      if (fields[n].getBoundingClientRect().top < -24) {
                        target = fields[n]; break;
                      }
                    }
                  }
                  if (!target) return 'edge';
                  mark(target);
                  function clean(s) {
                    return (s || '').replace(/\s+/g, ' ').trim();
                  }
                  var name = '';
                  if (target.getAttribute) {
                    name = clean(target.getAttribute('aria-label'));
                    if (!name) {
                      var ids = clean(
                        target.getAttribute('aria-labelledby'));
                      if (ids) {
                        var parts = [];
                        var idList = ids.split(' ');
                        for (var p = 0; p < idList.length; p++) {
                          var lab = document.getElementById &&
                            document.getElementById(idList[p]);
                          if (lab) parts.push(clean(lab.textContent));
                        }
                        name = clean(parts.join(' '));
                      }
                    }
                  }
                  if (!name && target.labels && target.labels.length) {
                    name = clean(target.labels[0].textContent);
                  }
                  if (!name && target.getAttribute) {
                    name = clean(target.getAttribute('placeholder')) ||
                      clean(target.getAttribute('title')) ||
                      clean((target.getAttribute('name') || '')
                        .replace(/[_-]+/g, ' '));
                  }
                  if (name.length > 80) {
                    name = name.slice(0, 79).trim() + '…';
                  }
                  return 'jumped:' + name;
                },
                // Menu Caret to start/end of text box: no Home/End
                // key on this keypad, so the caret in a long draft
                // otherwise walks character by character. Acts on
                // the box being typed in or highlighted, else the
                // composer or first sign-in field (like Paste and
                // Select all; moving a caret changes nothing).
                // Typing takes the indicator (realFocus), so the
                // orange highlight never sits beside the caret.
                // Returns 'moved', 'unsupported' (a field that
                // refuses a caret position, such as a number
                // field), or 'none' (no box on this page). The
                // text in the box is never read into the answer.
                moveCaret: function (toEnd) {
                  var target = editableTarget();
                  if (!target || target.disabled) return 'none';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    var pos = toEnd ? value.length : 0;
                    try {
                      target.setSelectionRange(pos, pos);
                    } catch (e) {
                      return 'unsupported';
                    }
                    if (typeof target.selectionStart === 'number' &&
                        target.selectionStart !== pos) {
                      return 'unsupported';
                    }
                    return 'moved';
                  }
                  var done = false;
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (sel && document.createRange) {
                      var range = document.createRange();
                      range.selectNodeContents(target);
                      range.collapse(!toEnd);
                      sel.removeAllRanges();
                      sel.addRange(range);
                      done = true;
                    }
                  } catch (e) {}
                  return done ? 'moved' : 'unsupported';
                },
                // Menu Caret previous/next word: the
                // Ctrl+Left/Right step a keypad has no chord
                // for. Same box choice and indicator rule as
                // moveCaret; nothing is selected or changed.
                // A word is a run of non-space characters:
                // next skips spaces then lands at the end of
                // the next word, previous skips spaces back
                // then lands at the start of the word before
                // (or under) the caret. Returns 'moved',
                // 'edge' (already at that end of the text),
                // 'unsupported' (a field that refuses a caret
                // position, or a rich-text box whose selection
                // will not step by word), or 'none' (no box).
                // The text in the box is never read into the
                // answer.
                moveCaretWord: function (dir) {
                  var target = editableTarget();
                  if (!target || target.disabled) return 'none';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    var pos = typeof target.selectionStart === 'number' ?
                      target.selectionStart : null;
                    if (pos === null) return 'unsupported';
                    var next = pos;
                    if (dir > 0) {
                      while (next < value.length &&
                          /\s/.test(value.charAt(next))) next++;
                      while (next < value.length &&
                          !/\s/.test(value.charAt(next))) next++;
                    } else {
                      while (next > 0 &&
                          /\s/.test(value.charAt(next - 1))) next--;
                      while (next > 0 &&
                          !/\s/.test(value.charAt(next - 1))) next--;
                    }
                    if (next === pos) return 'edge';
                    try {
                      target.setSelectionRange(next, next);
                    } catch (e) {
                      return 'unsupported';
                    }
                    if (typeof target.selectionStart === 'number' &&
                        target.selectionStart !== next) {
                      return 'unsupported';
                    }
                    return 'moved';
                  }
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (sel && sel.modify && sel.rangeCount) {
                      var node = sel.anchorNode;
                      var offset = sel.anchorOffset;
                      sel.modify('move',
                        dir > 0 ? 'forward' : 'backward', 'word');
                      return (sel.anchorNode === node &&
                        sel.anchorOffset === offset) ?
                        'edge' : 'moved';
                    }
                  } catch (e) {}
                  return 'unsupported';
                },
                // Menu Delete previous/next word: the
                // Ctrl+Backspace and Ctrl+Delete steps a
                // keypad has no chord for. Deleting is
                // destructive, so like Cut and Undo there
                // is no composer fallback: only the box
                // being typed in or highlighted is touched.
                // A selection is deleted as itself. A word
                // is a run of non-space characters, with
                // the spaces on the caret side of it going
                // too, the way the chord behaves. The
                // native delete command is tried first so
                // undo history survives; the value setter
                // is the fallback, with an input event so
                // controlled fields notice. Returns
                // 'deleted', 'deleted-selection', 'edge'
                // (nothing on that side of the caret),
                // 'readonly', 'unsupported' (a field that
                // refuses a caret position, or a rich-text
                // box whose selection will not step by
                // word), or 'none' (no box). The text in
                // the box is never read into the answer.
                deleteWord: function (dir) {
                  var ae = document.activeElement;
                  var target = null;
                  if (isEditable(ae) && visible(ae)) {
                    target = ae;
                  } else {
                    var cur = liveCursor();
                    if (cur && isEditable(cur)) target = cur;
                  }
                  if (!target) return 'none';
                  if (target.disabled || target.readOnly) {
                    return 'readonly';
                  }
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    var start = typeof target.selectionStart === 'number' ?
                      target.selectionStart : null;
                    var end = typeof target.selectionEnd === 'number' ?
                      target.selectionEnd : null;
                    if (start === null || end === null) {
                      return 'unsupported';
                    }
                    var chosen = end > start;
                    var from = start;
                    var to = end;
                    if (!chosen && dir > 0) {
                      while (to < value.length &&
                          /\s/.test(value.charAt(to))) to++;
                      while (to < value.length &&
                          !/\s/.test(value.charAt(to))) to++;
                    } else if (!chosen) {
                      while (from > 0 &&
                          /\s/.test(value.charAt(from - 1))) from--;
                      while (from > 0 &&
                          !/\s/.test(value.charAt(from - 1))) from--;
                    }
                    if (to <= from) return 'edge';
                    var expected = value.slice(0, from) +
                      value.slice(to);
                    try {
                      target.setSelectionRange(from, to);
                    } catch (e) {
                      return 'unsupported';
                    }
                    var nativeDone = false;
                    try {
                      nativeDone = !!(document.execCommand &&
                        document.execCommand('delete', false, null));
                    } catch (e) {}
                    if (!nativeDone || target.value === value) {
                      try {
                        var proto = tag === 'textarea' ?
                          window.HTMLTextAreaElement.prototype :
                          window.HTMLInputElement.prototype;
                        var desc = Object.getOwnPropertyDescriptor(
                          proto, 'value');
                        if (desc && desc.set) {
                          desc.set.call(target, expected);
                        } else target.value = expected;
                      } catch (e) { target.value = expected; }
                      try {
                        target.setSelectionRange(from, from);
                      } catch (e) {}
                      try {
                        target.dispatchEvent(new InputEvent('input', {
                          bubbles: true,
                          inputType: dir > 0 ?
                            'deleteContentForward' :
                            'deleteContentBackward'
                        }));
                      } catch (e) {
                        target.dispatchEvent(
                          new Event('input', {bubbles: true}));
                      }
                    }
                    return chosen ? 'deleted-selection' : 'deleted';
                  }
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (!sel || !sel.rangeCount || !sel.anchorNode ||
                        !target.contains ||
                        !target.contains(sel.anchorNode)) {
                      return 'unsupported';
                    }
                    var hadSelection = !sel.isCollapsed;
                    if (!hadSelection) {
                      if (!sel.modify) return 'unsupported';
                      sel.modify('extend',
                        dir > 0 ? 'forward' : 'backward', 'word');
                      if (sel.isCollapsed) return 'edge';
                    }
                    var beforeText = target.textContent || '';
                    var done = false;
                    try {
                      done = !!(document.execCommand &&
                        document.execCommand('delete', false, null));
                    } catch (e) {}
                    if (!done ||
                        (target.textContent || '') === beforeText) {
                      var range = sel.rangeCount &&
                        sel.getRangeAt ? sel.getRangeAt(0) : null;
                      if (!range || !range.deleteContents) {
                        return 'unsupported';
                      }
                      range.deleteContents();
                      target.dispatchEvent(
                        new Event('input', {bubbles: true}));
                    }
                    return hadSelection ?
                      'deleted-selection' : 'deleted';
                  } catch (e) {}
                  return 'unsupported';
                },
                // Menu Select previous/next word: the
                // Ctrl+Shift+Left/Right step a keypad has
                // no chord for, beside the delete word
                // rows. Same box choice and indicator rule
                // as moveCaretWord; selecting changes
                // nothing, so the composer fallback is
                // safe. From a bare caret the word on
                // that side is picked (spaces between
                // caret and word are not); with text
                // already picked, the pick grows by one
                // word more on that side. A word is a run
                // of non-space characters. Returns
                // 'selected', 'edge' (nothing on that side
                // of the caret or pick), 'unsupported' (a
                // field that refuses a selection, or a
                // rich-text box whose selection will not
                // step by word), or 'none' (no box). The
                // text in the box is never read into the
                // answer.
                selectWord: function (dir) {
                  var target = editableTarget();
                  if (!target || target.disabled) return 'none';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    var start = typeof target.selectionStart === 'number' ?
                      target.selectionStart : null;
                    var end = typeof target.selectionEnd === 'number' ?
                      target.selectionEnd : null;
                    if (start === null || end === null) {
                      return 'unsupported';
                    }
                    var from = start;
                    var to = end;
                    if (dir > 0) {
                      var scan = to;
                      while (scan < value.length &&
                          /\s/.test(value.charAt(scan))) scan++;
                      var wordEnd = scan;
                      while (wordEnd < value.length &&
                          !/\s/.test(value.charAt(wordEnd))) wordEnd++;
                      if (wordEnd === scan) return 'edge';
                      if (from === to) from = scan;
                      to = wordEnd;
                    } else {
                      var back = from;
                      while (back > 0 &&
                          /\s/.test(value.charAt(back - 1))) back--;
                      var wordStart = back;
                      while (wordStart > 0 &&
                          !/\s/.test(value.charAt(wordStart - 1))) {
                        wordStart--;
                      }
                      if (wordStart === back) return 'edge';
                      if (from === to) to = back;
                      from = wordStart;
                    }
                    try {
                      target.setSelectionRange(from, to);
                    } catch (e) {
                      return 'unsupported';
                    }
                    if (typeof target.selectionStart === 'number' &&
                        (target.selectionStart !== from ||
                         target.selectionEnd !== to)) {
                      return 'unsupported';
                    }
                    return 'selected';
                  }
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (!sel || !sel.modify) return 'unsupported';
                    if (!sel.rangeCount || !sel.anchorNode ||
                        !target.contains ||
                        !target.contains(sel.anchorNode)) {
                      if (!document.createRange) {
                        return 'unsupported';
                      }
                      var range = document.createRange();
                      range.selectNodeContents(target);
                      range.collapse(dir < 0 ? false : true);
                      sel.removeAllRanges();
                      sel.addRange(range);
                    }
                    var focusNode = sel.focusNode;
                    var focusOffset = sel.focusOffset;
                    sel.modify('extend',
                      dir > 0 ? 'forward' : 'backward', 'word');
                    return (sel.focusNode === focusNode &&
                      sel.focusOffset === focusOffset) ?
                      'edge' : 'selected';
                  } catch (e) {}
                  return 'unsupported';
                },
                // Menu Select line: beside Select
                // previous/next word, for taking one
                // whole line with Copy or Cut instead
                // of picking it word by word or taking
                // the whole box. Same box choice and
                // indicator rule as selectWord;
                // selecting changes nothing, so the
                // composer fallback is safe. A line is
                // the text between line breaks around
                // the caret (the start of a pick, when
                // text is already picked); the line
                // break itself is not picked. Returns
                // 'selected', 'empty' (the caret sits
                // on an empty line), 'unsupported' (a
                // field that refuses a selection, or a
                // rich-text box whose selection will
                // not step to line ends), or 'none'
                // (no box). The text in the box is
                // never read into the answer.
                selectLine: function () {
                  var target = editableTarget();
                  if (!target || target.disabled) return 'none';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    var caret = typeof target.selectionStart === 'number' ?
                      target.selectionStart : null;
                    if (caret === null) return 'unsupported';
                    var from = value.lastIndexOf('\n', caret - 1) + 1;
                    var to = value.indexOf('\n', caret);
                    if (to < 0) to = value.length;
                    if (to <= from) return 'empty';
                    try {
                      target.setSelectionRange(from, to);
                    } catch (e) {
                      return 'unsupported';
                    }
                    if (typeof target.selectionStart === 'number' &&
                        (target.selectionStart !== from ||
                         target.selectionEnd !== to)) {
                      return 'unsupported';
                    }
                    return 'selected';
                  }
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (!sel || !sel.modify) return 'unsupported';
                    if (!sel.rangeCount || !sel.anchorNode ||
                        !target.contains ||
                        !target.contains(sel.anchorNode)) {
                      if (!document.createRange) {
                        return 'unsupported';
                      }
                      var range = document.createRange();
                      range.selectNodeContents(target);
                      range.collapse(true);
                      sel.removeAllRanges();
                      sel.addRange(range);
                    }
                    sel.modify('move', 'backward', 'lineboundary');
                    var focusNode = sel.focusNode;
                    var focusOffset = sel.focusOffset;
                    sel.modify('extend', 'forward', 'lineboundary');
                    return (sel.focusNode === focusNode &&
                      sel.focusOffset === focusOffset) ?
                      'empty' : 'selected';
                  } catch (e) {}
                  return 'unsupported';
                },
                stepFocus: function (dir) {
                  var list = focusables();
                  if (!list.length) return false;
                  var cur = liveCursor();
                  var idx = cur ? list.indexOf(cur) : -1;
                  if (idx < 0) {
                    // The highlight can sit on a message block after a
                    // Previous/Next jump, which is not itself a
                    // focusable: step to the first control past it (or
                    // the last before it) instead of restarting the
                    // walk at either end of the page.
                    var start = -1;
                    if (cur) {
                      var ct = cur.getBoundingClientRect().top;
                      if (dir > 0) {
                        // The message's own controls first, then the
                        // first control past its start.
                        for (var i = 0; i < list.length; i++) {
                          if ((cur.contains && cur.contains(list[i])) ||
                              list[i].getBoundingClientRect().top > ct + 4) {
                            start = i; break;
                          }
                        }
                      } else {
                        for (var j = list.length - 1; j >= 0; j--) {
                          if (list[j].getBoundingClientRect().top < ct - 4) {
                            start = j; break;
                          }
                        }
                      }
                    }
                    mark(start >= 0 ? list[start] :
                      (dir > 0 ? list[0] : list[list.length - 1]));
                  } else {
                    mark(list[(idx + dir + list.length) % list.length]);
                  }
                  return true;
                },
                activate: function () {
                  var cur = liveCursor();
                  if (!cur) {
                    return this.focusComposer() ? 'editable' : 'none';
                  }
                  if ((cur.tagName || '').toLowerCase() === 'img') {
                    var isrc = cur.currentSrc || cur.src;
                    return isrc ? 'image:' + isrc : 'none';
                  }
                  // A player's own controls are touch targets, and a
                  // plain click on the player only sometimes toggles
                  // it (a custom player may just show its chrome), so
                  // Center plays or pauses it outright. The answer
                  // names the state the player is actually in after
                  // the press: a play that stays paused (no source
                  // the phone can play) reports the failure instead
                  // of claiming it is playing. Playback needs no
                  // touch gesture in either WebView, so the keypad
                  // press is enough. The highlight stays on the
                  // player, so Center again pauses it.
                  var playerTag = (cur.tagName || '').toLowerCase();
                  if (playerTag === 'video' || playerTag === 'audio') {
                    var wasPaused = cur.paused || cur.ended;
                    try {
                      if (wasPaused) {
                        var started = cur.play();
                        if (started && started.catch) {
                          started.catch(function () {});
                        }
                      } else {
                        cur.pause();
                      }
                    } catch (e) {
                      mark(cur);
                      return 'media:failed';
                    }
                    mark(cur);
                    if (!wasPaused) return 'media:paused';
                    return cur.paused ? 'media:failed' : 'media:playing';
                  }
                  if (isEditable(cur)) {
                    realFocus(cur);
                    return 'editable';
                  }
                  // A label is often the visible target for a visually
                  // hidden checkbox/switch; drive its control instead.
                  var tag = (cur.tagName || '').toLowerCase();
                  if (tag === 'label') {
                    var ctl = cur.control ||
                      document.getElementById(cur.getAttribute('for') || '');
                    if (ctl && isEditable(ctl)) {
                      realFocus(ctl);
                      return 'editable';
                    }
                    if (ctl) cur = ctl;
                    else { cur.click(); afterClick(cur); return 'clicked'; }
                    tag = (cur.tagName || '').toLowerCase();
                  }
                  // No touch dropdown on a keypad phone: Center cycles a
                  // select to its next enabled option (wrapping), and
                  // steps a slider up by one step (wrapping to the low
                  // end). Both fire the events a real pick would.
                  if (tag === 'select' && cur.options && cur.options.length) {
                    var n = cur.options.length, next = -1;
                    for (var s = 1; s <= n; s++) {
                      var cand = (cur.selectedIndex + s) % n;
                      if (!cur.options[cand].disabled) { next = cand; break; }
                    }
                    if (next < 0) return 'none';
                    cur.selectedIndex = next;
                    cur.dispatchEvent(new Event('input', {bubbles: true}));
                    cur.dispatchEvent(new Event('change', {bubbles: true}));
                    mark(cur);
                    return 'select:' + (cur.options[next].text || cur.value || '');
                  }
                  if (tag === 'input' && (cur.type || '').toLowerCase() === 'range') {
                    var lo = parseFloat(cur.min), hi = parseFloat(cur.max);
                    if (isNaN(lo)) lo = 0;
                    if (isNaN(hi)) hi = 100;
                    var step = parseFloat(cur.step);
                    if (isNaN(step) || step <= 0) step = (hi - lo) / 10 || 1;
                    var val = parseFloat(cur.value);
                    if (isNaN(val)) val = lo;
                    val = val + step;
                    if (val > hi) val = lo;
                    cur.value = val;
                    cur.dispatchEvent(new Event('input', {bubbles: true}));
                    cur.dispatchEvent(new Event('change', {bubbles: true}));
                    mark(cur);
                    return 'range:' + cur.value;
                  }
                  // A Center press is user intent: if this click
                  // lands in the message box (edit-message and
                  // friends), the focus guard must let it focus
                  // instead of treating it as the page grabbing
                  // the keyboard by itself.
                  window.__flipgptKeyFocusUntil = Date.now() + 5000;
                  try { cur.focus({preventScroll: true}); } catch (e) {}
                  cur.click();
                  afterClick(cur);
                  return 'clicked';
                },
                mediaPlayPause: function () {
                  // The menu's Play/pause player. Center only reaches
                  // a highlighted player; this reaches the highlighted
                  // one, else the one playing, else the first real
                  // player (playerTarget, shared with the other player
                  // rows), so a clip playing off-highlight can be
                  // stopped without hunting it down first. The answer
                  // names the state landed in, so a player that would
                  // not play is reported instead of claimed.
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var wasPaused = target.paused || target.ended;
                  try {
                    if (wasPaused) {
                      var started = target.play();
                      if (started && started.catch) {
                        started.catch(function () {});
                      }
                    } else {
                      target.pause();
                    }
                  } catch (e) {
                    return 'media:failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  if (!wasPaused) {
                    return target.paused ? 'media:paused' : 'media:failed';
                  }
                  return target.paused ? 'media:failed' : 'media:playing';
                },
                mediaSeek: function (dir) {
                  // The menu's Back/Forward 10 seconds. Center plays
                  // or pauses a highlighted player, but its seek bar
                  // is a touch target. Act on the highlighted player
                  // first, else the one actually playing, else the
                  // first player with a real size (the same bar the
                  // stepping walk uses, so a background sound is
                  // never the target). The answer names where the
                  // press landed, in whole seconds, so the toast can
                  // confirm it; a live stream reports no total.
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.currentTime;
                  var total = target.duration;
                  if (typeof now !== 'number' || isNaN(now) ||
                      typeof total !== 'number' || isNaN(total)) {
                    return 'media:unready';
                  }
                  // Clamp inside what can actually be seeked: the
                  // seekable ranges when the player reports them
                  // (a live stream may only hold a window), else
                  // the whole recording. An unbounded live stream
                  // with no ranges keeps its position arithmetic
                  // and just never goes below zero.
                  var low = 0;
                  var high = isFinite(total) ? total : Infinity;
                  try {
                    var ranges = target.seekable;
                    if (ranges && ranges.length) {
                      low = ranges.start(0);
                      high = ranges.end(ranges.length - 1);
                      if (isFinite(total)) high = Math.min(high, total);
                    }
                  } catch (e) {}
                  var wanted = now + (dir < 0 ? -10 : 10);
                  var landed = Math.max(low, Math.min(high, wanted));
                  if (landed === now) {
                    return 'media:edge:' + (dir < 0 ? 'start' : 'end') +
                      ':' + Math.floor(now);
                  }
                  try {
                    target.currentTime = landed;
                  } catch (e) {
                    return 'media:seek-failed';
                  }
                  // Show which player moved, unless the user is
                  // typing: mark() would blur the box, and a seek
                  // from the menu must not cost the draft its caret.
                  if (!isEditable(document.activeElement)) mark(target);
                  var at = target.currentTime;
                  if (typeof at !== 'number' || isNaN(at)) at = landed;
                  return 'media:at:' + Math.floor(at) + ':' +
                    (isFinite(total) ? Math.floor(total) : 'live');
                },
                // Menu Mute/unmute player: the volume control is a
                // touch target like the seek bar. Unmuting a player
                // whose volume sits at zero would stay silent, so
                // that case brings the volume back up too. The
                // answer names the state actually landed in.
                mediaMute: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var want = !target.muted;
                  try {
                    target.muted = want;
                    if (!want && !(target.volume > 0)) target.volume = 1;
                  } catch (e) {
                    return 'media:control-failed';
                  }
                  if (!!target.muted !== want) {
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  return want ? 'media:muted' : 'media:unmuted';
                },
                // Menu Player volume up/down: ten percent a press
                // on the same target as mute, stepping from the
                // level the player holds. A volume press unmutes
                // (the way a television volume key does), stepping
                // down to nothing mutes, so the mute row and this
                // one never disagree about whether sound is on.
                // Either end is named instead of pressing into
                // the wall, and the answer carries the level
                // actually landed on.
                mediaVolume: function (dir) {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.volume;
                  if (typeof now !== 'number' || isNaN(now)) now = 1;
                  now = Math.max(0, Math.min(1, now));
                  var wanted = Math.round((now + (dir < 0 ? -0.1 : 0.1)) * 10) / 10;
                  wanted = Math.max(0, Math.min(1, wanted));
                  if (wanted === now && !!target.muted === (wanted === 0)) {
                    return 'media:volume-edge:' + (dir < 0 ? 'min' : 'max');
                  }
                  try {
                    target.volume = wanted;
                    target.muted = wanted === 0;
                  } catch (e) {
                    return 'media:control-failed';
                  }
                  var landed = target.volume;
                  if (typeof landed !== 'number' || isNaN(landed) ||
                      Math.abs(landed - wanted) > 0.01 ||
                      !!target.muted !== (wanted === 0)) {
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  return 'media:volume:' + Math.round(landed * 100);
                },
                // Menu Player speed: cycles the usual ladder and
                // wraps, like Center on a dropdown. The answer
                // carries the rate the player actually accepted,
                // trimmed the way a person would say it.
                mediaSpeed: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var rates = [0.5, 0.75, 1, 1.25, 1.5, 2];
                  var now = target.playbackRate;
                  if (typeof now !== 'number' || isNaN(now) || now <= 0) {
                    now = 1;
                  }
                  var next = rates[0];
                  for (var i = 0; i < rates.length; i++) {
                    if (rates[i] > now + 0.01) { next = rates[i]; break; }
                  }
                  try {
                    target.playbackRate = next;
                  } catch (e) {
                    return 'media:control-failed';
                  }
                  var landed = target.playbackRate;
                  if (typeof landed !== 'number' || isNaN(landed) ||
                      Math.abs(landed - now) < 0.01) {
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  var label = String(Math.round(landed * 100) / 100);
                  return 'media:speed:' + label;
                },
                // Menu Restart player: to the start and playing.
                // The start is the seekable window's low end when
                // the player reports one (a live stream holds only
                // a window), else zero. A player that will not
                // seek, or will not play from there, says so
                // instead of claiming a restart. The answer
                // carries where it landed, like the seek rows.
                mediaRestart: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.currentTime;
                  var total = target.duration;
                  if (typeof now !== 'number' || isNaN(now) ||
                      typeof total !== 'number' || isNaN(total)) {
                    return 'media:unready';
                  }
                  var low = 0;
                  try {
                    var ranges = target.seekable;
                    if (ranges && ranges.length) low = ranges.start(0);
                  } catch (e) {}
                  try {
                    target.currentTime = low;
                  } catch (e) {
                    return 'media:seek-failed';
                  }
                  try {
                    var started = target.play();
                    if (started && started.catch) {
                      started.catch(function () {});
                    }
                  } catch (e) {
                    return 'media:failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  if (target.paused) return 'media:failed';
                  var at = target.currentTime;
                  if (typeof at !== 'number' || isNaN(at)) at = low;
                  return 'media:restarted:' + Math.floor(at) + ':' +
                    (isFinite(total) ? Math.floor(total) : 'live');
                },
                // Menu Loop player on/off: the answer names the
                // state actually landed in, so a player that
                // refuses the change is reported, not claimed.
                mediaLoop: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var want = !target.loop;
                  try {
                    target.loop = want;
                  } catch (e) {
                    return 'media:control-failed';
                  }
                  if (!!target.loop !== want) {
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  return want ? 'media:loop-on' : 'media:loop-off';
                },
                // Menu Player captions: steps off, then through
                // the caption/subtitle tracks the player carries,
                // then off again, like Center on a dropdown. Only
                // caption and subtitle kinds count (a descriptions
                // or chapters track is not captions), and a track
                // with no kind named is a subtitle by default.
                // The answer names the track actually showing, so
                // a player with none, or one that refuses, is
                // reported instead of claimed.
                mediaCaptions: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var all = target.textTracks;
                  var tracks = [];
                  if (all) {
                    for (var i = 0; i < all.length; i++) {
                      var kind = (all[i].kind || '').toLowerCase();
                      if (kind === 'captions' || kind === 'subtitles' ||
                          kind === '') {
                        tracks.push(all[i]);
                      }
                    }
                  }
                  if (!tracks.length) return 'media:no-captions';
                  var showing = -1;
                  for (var j = 0; j < tracks.length; j++) {
                    if (tracks[j].mode === 'showing') { showing = j; break; }
                  }
                  var next = showing + 1;
                  try {
                    for (var k = 0; k < tracks.length; k++) {
                      tracks[k].mode = (k === next) ? 'showing' : 'disabled';
                    }
                  } catch (e) {
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  if (next >= tracks.length) {
                    for (var m = 0; m < tracks.length; m++) {
                      if (tracks[m].mode === 'showing') {
                        return 'media:control-failed';
                      }
                    }
                    return 'media:captions-off';
                  }
                  if (tracks[next].mode !== 'showing') {
                    return 'media:control-failed';
                  }
                  var label = String(tracks[next].label ||
                    tracks[next].language || 'captions')
                    .replace(/[:\r\n]+/g, ' ').trim().slice(0, 40);
                  return 'media:captions-on:' + (label || 'captions');
                },
                // Menu Player full screen: asks the page to fill
                // the screen with the player. Only a video has a
                // picture to fill it with, so a sound player is
                // named instead of asked. The answer is asked, not
                // done: full screen is the page's to grant, the
                // native view confirms itself when it shows, and
                // a refusal that arrives after this answer is
                // remembered for mediaFullscreenState to report.
                // Already full screen, the same row leaves it.
                mediaFullscreen: function () {
                  var showing = document.fullscreenElement ||
                    document.webkitFullscreenElement;
                  if (showing) {
                    var leave = document.exitFullscreen ||
                      document.webkitExitFullscreen;
                    if (!leave) return 'media:control-failed';
                    try {
                      var left = leave.call(document);
                      if (left && left.catch) {
                        left.catch(function () {});
                      }
                    } catch (e) {
                      return 'media:control-failed';
                    }
                    return 'media:fullscreen-off';
                  }
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  if ((target.tagName || '').toLowerCase() !== 'video') {
                    return 'media:no-picture';
                  }
                  var ask = target.requestFullscreen ||
                    target.webkitRequestFullscreen ||
                    target.webkitEnterFullscreen;
                  if (!ask) return 'media:control-failed';
                  window.__flipgptFullscreen = 'asked';
                  try {
                    var granted = ask.call(target);
                    if (granted && granted.then) {
                      granted.then(function () {
                        window.__flipgptFullscreen = 'on';
                      }, function () {
                        window.__flipgptFullscreen = 'refused';
                      });
                    }
                  } catch (e) {
                    window.__flipgptFullscreen = 'refused';
                    return 'media:control-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  return 'media:fullscreen-asked';
                },
                mediaFullscreenState: function () {
                  if (document.fullscreenElement ||
                      document.webkitFullscreenElement) {
                    return 'on';
                  }
                  return window.__flipgptFullscreen || '';
                },
                // Menu Player position: looks only, never moves the
                // player. The answer carries the state and whole
                // seconds found; a live stream reports no total.
                mediaPosition: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.currentTime;
                  var total = target.duration;
                  if (typeof now !== 'number' || isNaN(now) ||
                      typeof total !== 'number' || isNaN(total)) {
                    return 'media:unready';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  var state = target.ended ? 'ended' :
                    (target.paused ? 'paused' : 'playing');
                  return 'media:position:' + Math.floor(now) + ':' +
                    (isFinite(total) ? Math.floor(total) : 'live') +
                    ':' + state;
                },
                // Menu Player next/previous chapter: reads the
                // chapter track the player carries (the captions
                // row deliberately skips that kind) and jumps to
                // the chapter start asked for. Previous restarts
                // the chapter being heard when it is more than a
                // few seconds in, and only steps to the chapter
                // before from near a start, the way players
                // usually mean it. A disabled chapter track is
                // switched to hidden so its cues load without
                // showing. The answer names the chapter landed
                // on; no chapters, or already at the end asked
                // for, is reported instead of claimed.
                mediaChapterStep: function (previous) {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.currentTime;
                  if (typeof now !== 'number' || isNaN(now)) {
                    return 'media:unready';
                  }
                  var all = target.textTracks;
                  var cues = [];
                  if (all) {
                    for (var i = 0; i < all.length; i++) {
                      var kind = (all[i].kind || '').toLowerCase();
                      if (kind !== 'chapters') continue;
                      try {
                        if (all[i].mode === 'disabled') {
                          all[i].mode = 'hidden';
                        }
                      } catch (e) {}
                      var list = all[i].cues;
                      if (!list) continue;
                      for (var j = 0; j < list.length; j++) {
                        var start = list[j].startTime;
                        if (typeof start !== 'number' ||
                            isNaN(start) || start < 0) continue;
                        var title = String(list[j].text || '')
                          .replace(/<[^>]*>/g, ' ')
                          .replace(/[:\r\n]+/g, ' ')
                          .replace(/\s+/g, ' ').trim().slice(0, 40);
                        cues.push({start: start, title: title});
                      }
                    }
                  }
                  if (!cues.length) return 'media:no-chapters';
                  cues.sort(function (a, b) { return a.start - b.start; });
                  var next = null;
                  if (previous) {
                    var current = -1;
                    for (var p = 0; p < cues.length; p++) {
                      if (cues[p].start <= now) current = p;
                    }
                    if (current < 0) return 'media:first-chapter';
                    if (now - cues[current].start > 3) {
                      next = cues[current];
                      next.index = current;
                    } else if (current > 0) {
                      next = cues[current - 1];
                      next.index = current - 1;
                    } else {
                      return 'media:first-chapter';
                    }
                  } else {
                    for (var m = 0; m < cues.length; m++) {
                      if (cues[m].start > now + 1) {
                        next = cues[m];
                        next.index = m;
                        break;
                      }
                    }
                    if (!next) return 'media:last-chapter';
                  }
                  try {
                    target.currentTime = next.start;
                  } catch (e) {
                    return 'media:seek-failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  var at = target.currentTime;
                  if (typeof at !== 'number' || isNaN(at)) at = next.start;
                  return 'media:chapter:' + Math.floor(at) + ':' +
                    (next.title || ('chapter ' + (next.index + 1)));
                },
                // Menu Player go to end: Restart's opposite. The
                // end is the recording's total, or the seekable
                // window's high end on a live stream (the live
                // edge); a stream that reports neither is named
                // instead of guessed at. A live player is set
                // playing from the edge, so catching up is one
                // press; a recording is left as it was, since
                // playing from its end would only end or loop it.
                // Already there is reported, not re-seeked.
                mediaGoToEnd: function () {
                  var target = playerTarget();
                  if (!target) return 'media:none';
                  var now = target.currentTime;
                  var total = target.duration;
                  if (typeof now !== 'number' || isNaN(now) ||
                      typeof total !== 'number' || isNaN(total)) {
                    return 'media:unready';
                  }
                  var high = isFinite(total) ? total : Infinity;
                  try {
                    var ranges = target.seekable;
                    if (ranges && ranges.length) {
                      high = ranges.end(ranges.length - 1);
                      if (isFinite(total)) high = Math.min(high, total);
                    }
                  } catch (e) {}
                  if (!isFinite(high)) return 'media:no-end';
                  if (target.ended || now >= high - 1) {
                    return 'media:already-end:' + Math.floor(now);
                  }
                  try {
                    target.currentTime = high;
                  } catch (e) {
                    return 'media:seek-failed';
                  }
                  if (!isFinite(total)) {
                    try {
                      var started = target.play();
                      if (started && started.catch) {
                        started.catch(function () {});
                      }
                    } catch (e) {
                      return 'media:failed';
                    }
                    if (target.paused) return 'media:failed';
                  }
                  if (!isEditable(document.activeElement)) mark(target);
                  var at = target.currentTime;
                  if (typeof at !== 'number' || isNaN(at)) at = high;
                  return 'media:went-end:' + Math.floor(at) + ':' +
                    (isFinite(total) ? Math.floor(total) : 'live');
                },
                focusComposer: function () {
                  var el = composer();
                  if (!el) {
                    // Sign-in pages have no composer: fall back to the first
                    // visible text-like field (email/password/code) so the
                    // menu's typing entry and Center-with-no-highlight can
                    // still get the keypad into the form.
                    var inputs = document.querySelectorAll('input,textarea');
                    for (var i = 0; i < inputs.length; i++) {
                      if (isEditable(inputs[i]) && visible(inputs[i])) {
                        el = inputs[i];
                        break;
                      }
                    }
                  }
                  if (!el) return false;
                  realFocus(el);
                  return true;
                },
                // Menu Send message: send the draft without stepping the
                // highlight onto the page's send button. Only a control
                // positively named as send counts — "send feedback" or
                // "send code" elsewhere on the page must never fire with
                // the draft — and an empty box sends nothing. A matched
                // but disabled control (attachment still uploading, say)
                // is reported, not clicked around.
                sendMessage: function () {
                  var box = composer();
                  if (!box) return 'none';
                  var btag = (box.tagName || '').toLowerCase();
                  var draft = (btag === 'textarea' || btag === 'input')
                    ? (box.value || '')
                    : (box.innerText || box.textContent || '');
                  if (!draft.replace(/[\u200b\ufeff]/g, '').trim()) return 'empty';
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var br = box.getBoundingClientRect();
                  var bcx = (br.left || 0) + br.width / 2;
                  var bcy = (br.top || 0) + br.height / 2;
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var score = 0;
                    if (label === 'send message') score = 40;
                    else if (/^send message( |$)/.test(label)) score = 35;
                    else if (label === 'send') score = 30;
                    else if (/^send now( |$)/.test(label)) score = 20;
                    else if ((!label || /^send( |$)/.test(label)) &&
                        /(^|[-_])send($|[-_])|send[-_]?(button|message)/
                          .test(testid)) score = 25;
                    else if ((el.type || '').toLowerCase() === 'submit' &&
                        el.form && box.closest &&
                        box.closest('form') === el.form) score = 15;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = dx * dx + dy * dy;
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'sent';
                },
                // Menu Attach file: open the page's own attach control
                // without stepping the highlight onto its icon. Only a
                // control positively named as attach/upload counts —
                // "remove attachment", an attachment preview, or an
                // "add" for something else must never fire. A bare
                // Add or + counts only right beside the message box,
                // where that is what it means. A matched but disabled
                // control is reported, not clicked around.
                attachFile: function () {
                  var box = composer();
                  if (!box) return 'none';
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var br = box.getBoundingClientRect();
                  var bcx = (br.left || 0) + br.width / 2;
                  var bcy = (br.top || 0) + br.height / 2;
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    var raw = (el.textContent || '').replace(/\s+/g, '');
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = dx * dx + dy * dy;
                    var score = 0;
                    if (/^(attach|add|upload) (a )?(file|files|attachment|attachments|photo|photos|image|images)( |$)/.test(label) ||
                        label === 'attach' || label === 'upload') score = 40;
                    else if (/^(attach|upload)( |$)/.test(label) &&
                        !/^(attach|upload) (to|progress|complete|failed)/.test(label)) score = 30;
                    else if ((!label || /^(attach|add|upload)( |$)/.test(label)) &&
                        /(^|[-_])(attach|upload)($|[-_])|(attach|upload|add)[-_]?(file|attachment|button)/.test(testid)) score = 25;
                    else if ((label === 'add' || raw === '+' || raw === '＋') &&
                        dist < 260 * 260) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'opened';
                },
                // Menu Stop response: halt a reply being written without
                // stepping the highlight onto its stop button. Only a
                // control positively named as stopping the reply counts;
                // a bare Stop counts only right beside the message box,
                // where that is what it means, and stop-recording,
                // stop-voice and stop-loading controls never fire. No
                // composer is required: the stop control can outlive the
                // box on some layouts, and a strong label stands alone.
                stopResponse: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^stop (recording|voice|call|loading|listening|sharing|dictation|screen)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : 0;
                    var score = 0;
                    if (/^stop (generating|generation|response|reply|answering)$/.test(label)) score = 40;
                    else if (/^stop (generating|generation|response|reply|answering)( |$)/.test(label)) score = 35;
                    else if ((!label || /^stop( |$)/.test(label)) &&
                        /(^|[-_])stop($|[-_])|stop[-_]?(generating|generation|response|reply|button)/.test(testid) &&
                        !/stop[-_]?(recording|voice|call|loading|listening)/.test(testid)) score = 25;
                    else if (label === 'stop' && box && dist < 260 * 260) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'stopped';
                },
                // Menu Regenerate response: redo the latest reply without
                // stepping the highlight back onto its regenerate button.
                // Only a control positively named as regenerating the
                // reply counts; a bare Retry/Try again counts only right
                // beside the message box, where a failed reply puts it.
                // Regenerate-password/token/key and retry-sign-in/upload
                // controls never fire. Several replies can each carry a
                // button: the one nearest the box (the latest reply)
                // wins, and with no box the last one on the page does.
                regenerateResponse: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^(regenerate|retry) (password|token|key|code|secret|image|photo|sign|login|upload|download|loading|connection|payment)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^regenerate( (response|reply|answer|generation))?$/.test(label)) score = 40;
                    else if (/^(regenerate|retry) (response|reply|answer|generation)( |$)/.test(label)) score = 35;
                    else if ((!label || /^(regenerate|retry|try again)( |$)/.test(label)) &&
                        /(^|[-_])(regenerate|retry)($|[-_])|(regenerate|retry)[-_]?(response|reply|answer|generation|button)/.test(testid) &&
                        !/(regenerate|retry)[-_]?(password|token|key|code|secret|image|sign|login|upload|download|loading)/.test(testid)) score = 25;
                    else if ((label === 'retry' || label === 'try again') && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'started';
                },
                // Menu Edit last message: open the latest sent message
                // for editing without stepping the highlight back onto
                // its edit button. Only a control positively named as
                // editing the message counts; a bare Edit counts only
                // near the message box, where the latest sent message
                // sits. Edit-profile/settings/name/photo controls never
                // fire. Several messages can each carry a button: the
                // one nearest the box (the latest message) wins, and
                // with no box the last one on the page does.
                editLastMessage: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^edit (profile|settings|name|title|photo|image|password|account|details|preferences|in)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^edit (your )?(message|prompt)$/.test(label)) score = 40;
                    else if (/^edit (your )?(message|prompt)( |$)/.test(label)) score = 35;
                    else if ((!label || /^edit( |$)/.test(label)) &&
                        /(^|[-_])edit[-_]?(message|prompt)($|[-_])|(message|prompt)[-_]edit/.test(testid)) score = 25;
                    else if (label === 'edit' && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'editing';
                },
                // Menu Copy last reply: copy the latest reply without
                // stepping the highlight back onto its copy button.
                // Only a control positively named as copying the reply
                // counts; a bare Copy (or Copy to clipboard) counts
                // only near the message box, where the latest reply
                // sits. Copy-code/link/url/email/token controls never
                // fire. Several replies can each carry a button: the
                // one nearest the box (the latest reply) wins, and
                // with no box the last one on the page does.
                copyLastReply: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^copy (code|link|url|address|email|password|token|key|image|photo|id)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^copy (the )?(response|reply|answer|message)$/.test(label)) score = 40;
                    else if (/^copy (the )?(response|reply|answer|message)( |$)/.test(label)) score = 35;
                    else if ((!label || /^copy( |$)/.test(label)) &&
                        /(^|[-_])copy[-_]?(response|reply|answer|message)($|[-_])|(response|reply|answer|message)[-_]copy/.test(testid) &&
                        !/copy[-_]?(code|link|url|address|email|password|token|key|image|photo)/.test(testid)) score = 25;
                    else if ((label === 'copy' || label === 'copy to clipboard') && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'copied';
                },
                // Menu Read last reply aloud: hear the latest reply
                // without stepping the highlight back onto its speaker
                // button. Only a control positively named as reading
                // the reply aloud counts; a bare Listen counts only
                // near the message box, where the latest reply sits.
                // Voice-input, read-more, listen-to-music and
                // play-video controls never fire. A Stop/Pause reading
                // control is that same button toggled, so it stops
                // the reading. Several replies can each carry a
                // button: the one nearest the box (the latest reply)
                // wins, and with no box the last one on the page does.
                readLastReply: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var bestStop = false;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^(read (more|notification|notifications|email)|listen to (music|podcast|radio)|play (video|music|game|song)|voice|dictate|dictation|start voice|use voice)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    var stop = false;
                    if (/^(stop|pause) (reading|read aloud|listening)$/.test(label)) { score = 40; stop = true; }
                    else if (/^(read aloud|read (the )?(response|reply|answer|message)( aloud)?|listen to (the )?(response|reply|answer|message)|play (the )?(response|reply|answer|message)( audio)?|text to speech)$/.test(label)) score = 40;
                    else if (/^(read aloud|read (the )?(response|reply|answer|message)( aloud)?|listen to (the )?(response|reply|answer|message)|play (the )?(response|reply|answer|message)( audio)?)( |$)/.test(label)) score = 35;
                    else if ((!label || /^(read|listen|play)( |$)/.test(label)) &&
                        /(^|[-_])(read[-_]?aloud|listen|tts)($|[-_])|(read|listen|play)[-_]?(response|reply|answer|message)|text[-_]?to[-_]?speech/.test(testid) &&
                        !/(voice|dictat|music|podcast|video|notification)/.test(testid)) score = 25;
                    else if (label === 'listen' && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                      bestStop = stop;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return bestStop ? 'stopped' : 'reading';
                },
                // Menu Like / Dislike last reply: rate the latest
                // reply without stepping the highlight back onto its
                // thumbs button. Only a control positively named as
                // rating the reply counts; a bare Like/Dislike counts
                // only near the message box, where the latest reply
                // sits. Like-page/photo/comment controls never fire,
                // and the opposite rating never fires either (a
                // dislike test id contains "like", so it is excluded
                // by name, not by substring luck). Several replies
                // can each carry buttons: the one nearest the box
                // (the latest reply) wins, and with no box the last
                // one on the page does. An already-pressed control
                // is reported instead of clicked, since a second
                // click would take the rating back.
                rateLastReply: function (positive) {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^(like|dislike) (page|post|photo|picture|image|video|comment|profile|song|music)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (positive) {
                      if (/^(good|great) (response|reply|answer|message)$/.test(label) ||
                          /^like (the )?(response|reply|answer|message)$/.test(label) ||
                          label === 'thumbs up' ||
                          /^(this )?(response|reply|answer) (was|is) helpful$/.test(label)) score = 40;
                      else if (/^(good|great) (response|reply|answer|message)( |$)/.test(label) ||
                          /^like (the )?(response|reply|answer|message)( |$)/.test(label) ||
                          label === 'helpful') score = 35;
                      else if ((!label || /^(like|helpful)( |$)/.test(label)) &&
                          /(thumbs[-_]?up|(^|[-_])like[-_]?(response|reply|answer|message)|good[-_]?(response|reply|answer)|positive[-_]?feedback)/.test(testid) &&
                          !/(dislike|thumbs[-_]?down|not[-_]?helpful|bad[-_]?response|negative)/.test(testid)) score = 25;
                      else if (label === 'like' && box &&
                          dist < 420 * 420) score = 10;
                    } else {
                      if (/^(bad|poor) (response|reply|answer|message)$/.test(label) ||
                          /^dislike (the )?(response|reply|answer|message)$/.test(label) ||
                          label === 'thumbs down' ||
                          label === 'not helpful' ||
                          /^(this )?(response|reply|answer) (was|is) not helpful$/.test(label)) score = 40;
                      else if (/^(bad|poor) (response|reply|answer|message)( |$)/.test(label) ||
                          /^dislike (the )?(response|reply|answer|message)( |$)/.test(label) ||
                          label === 'unhelpful') score = 35;
                      else if ((!label || /^(dislike|unhelpful)( |$)/.test(label)) &&
                          /(thumbs[-_]?down|dislike|bad[-_]?(response|reply|answer)|not[-_]?helpful|negative[-_]?feedback)/.test(testid)) score = 25;
                      else if (label === 'dislike' && box &&
                          dist < 420 * 420) score = 10;
                    }
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  if (best.getAttribute &&
                      best.getAttribute('aria-pressed') === 'true') {
                    return 'already';
                  }
                  best.click();
                  afterClick(best);
                  return positive ? 'liked' : 'disliked';
                },
                // Menu Share last reply: open the page's own share
                // for the latest reply without stepping the
                // highlight back onto its share button. Only a
                // control positively named as sharing the reply
                // counts; a bare Share counts only near the message
                // box, where the latest reply sits. Share-link,
                // share-photo, share-chat/conversation and
                // share-location controls never fire (the plain
                // Share menu row already shares the page address).
                // Several replies can each carry a button: the one
                // nearest the box (the latest reply) wins, and
                // with no box the last one on the page does.
                shareLastReply: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^share (link|url|address|photo|picture|image|video|chat|conversation|profile|location|contact|file|document|screen|page|post)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^share (the )?(response|reply|answer|message)$/.test(label)) score = 40;
                    else if (/^share (the )?(response|reply|answer|message)( |$)/.test(label)) score = 35;
                    else if ((!label || /^share( |$)/.test(label)) &&
                        /(^|[-_])share[-_]?(response|reply|answer|message)($|[-_])|(response|reply|answer|message)[-_]share/.test(testid) &&
                        !/share[-_]?(link|url|photo|image|chat|conversation|profile|location|contact|file|document|screen)/.test(testid)) score = 25;
                    else if (label === 'share' && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'sharing';
                },
                // Menu More actions for last reply: open the page's
                // own overflow menu for the latest reply without
                // stepping the highlight back onto its three-dot
                // button. Only a control positively named as the
                // reply's actions/options/menu counts; a bare More
                // actions/options (or bare More) counts only near
                // the message box, where the latest reply sits.
                // Chat/conversation/profile/account overflow menus
                // and Show more / Read more expanders never fire.
                // Several replies can each carry a button: the one
                // nearest the box (the latest reply) wins, and with
                // no box the last one on the page does.
                moreLastReply: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^(show|see|read|load|view) more( |$)/.test(label)) continue;
                    if (/^(more (actions|options) for (the )?(chat|conversation|profile|account|page|post|comment|photo|image|video|file|document)|((chat|conversation|profile|account|page|post|comment) (actions|options|menu)))( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^(more (actions|options) for (the )?(response|reply|answer|message)|(response|reply|answer|message) (actions|options|menu))$/.test(label)) score = 40;
                    else if (/^(more (actions|options) for (the )?(response|reply|answer|message)|(response|reply|answer|message) (actions|options|menu))( |$)/.test(label)) score = 35;
                    else if ((!label || /^more( (actions|options))?( |$)/.test(label)) &&
                        /(response|reply|answer|message)[-_]?(more|actions|options|menu|overflow)|(more|overflow)[-_]?(actions|options)?[-_]?(response|reply|answer|message)/.test(testid) &&
                        !/(chat|conversation|profile|account|page|post|comment)/.test(testid)) score = 25;
                    else if (/^more( (actions|options))?$/.test(label) && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'opening';
                },
                // Menu Continue last reply: click the page's own
                // continue control for a reply that was cut off,
                // without stepping the highlight back onto it. Only
                // a control positively named as continuing the
                // reply counts; a bare Continue counts only near
                // the message box, where the cut-off reply sits.
                // Continue sign-in, checkout, reading, watching and
                // download controls never fire. Several replies can
                // each carry a button: the one nearest the box
                // (the latest reply) wins, and with no box the
                // last one on the page does.
                continueLastReply: function () {
                  var box = composer();
                  var els = document.querySelectorAll('button,[role="button"]');
                  var best = null, bestScore = 0, bestDist = 0;
                  var disabledMatch = false;
                  var bcx = 0, bcy = 0;
                  if (box) {
                    var br = box.getBoundingClientRect();
                    bcx = (br.left || 0) + br.width / 2;
                    bcy = (br.top || 0) + br.height / 2;
                  }
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (!visible(el)) continue;
                    if (el.getAttribute &&
                        el.getAttribute('aria-hidden') === 'true') continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '')).toLowerCase()
                      .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    if (!label) {
                      label = (el.textContent || '').toLowerCase()
                        .replace(/[^a-z ]+/g, ' ').replace(/\s+/g, ' ').trim();
                    }
                    if (/^(continue|resume) (to|with|as|sign|log|reading|watching|listening|playing|shopping|checkout|payment|download|upload|install|setup|tour|onboarding|conversation|chat)( |$)/.test(label)) continue;
                    var testid = (el.getAttribute('data-testid') || '')
                      .toLowerCase();
                    var r = el.getBoundingClientRect();
                    var dx = ((r.left || 0) + r.width / 2) - bcx;
                    var dy = ((r.top || 0) + r.height / 2) - bcy;
                    var dist = box ? dx * dx + dy * dy : -i;
                    var score = 0;
                    if (/^(continue|resume) ((the )?(response|reply|answer|message)|generating|writing)$/.test(label)) score = 40;
                    else if (/^(continue|resume) ((the )?(response|reply|answer|message)|generating|writing)( |$)/.test(label)) score = 35;
                    else if ((!label || /^(continue|resume)( |$)/.test(label)) &&
                        /(continue|resume)[-_]?(generating|response|reply|answer|message|writing)/.test(testid) &&
                        !/(sign|log|checkout|payment|download|upload|reading|watching|listening|playing)/.test(testid)) score = 25;
                    else if (/^(continue|resume)$/.test(label) && box &&
                        dist < 420 * 420) score = 10;
                    if (!score) continue;
                    if (el.disabled ||
                        (el.getAttribute &&
                         el.getAttribute('aria-disabled') === 'true')) {
                      disabledMatch = true;
                      continue;
                    }
                    if (score > bestScore ||
                        (score === bestScore && dist < bestDist)) {
                      best = el; bestScore = score; bestDist = dist;
                    }
                  }
                  if (!best) return disabledMatch ? 'disabled' : 'nobtn';
                  mark(best);
                  best.click();
                  afterClick(best);
                  return 'continuing';
                },
                // Menu Copy last code block: hand back the text
                // of the lowest real pre block loaded, so the
                // newest code in the chat copies without the
                // prose around it. Inline code never counts, a
                // block holding the message box is chrome, and
                // nested blocks keep the outermost one. A copy
                // button living inside the block is chrome too:
                // it comes out of a clone before the text is
                // read, so its label never lands in the code.
                // Blank lines at either end go; the indentation
                // of the first line stays. Nothing moves and
                // the highlight is untouched.
                copyLastCodeBlock: function () {
                  var all = document.querySelectorAll('pre');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    var text = (el.textContent || '').trim();
                    if (!text) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var blocks = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) blocks.push(found[j]);
                  }
                  if (!blocks.length) return 'none';
                  blocks.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = blocks[blocks.length - 1];
                  var source = target;
                  if (target.cloneNode) {
                    source = target.cloneNode(true);
                    var chrome = source.querySelectorAll(
                      'button,[role="button"],[aria-hidden="true"]');
                    for (var m = chrome.length - 1; m >= 0; m--) {
                      if (chrome[m].parentNode) {
                        chrome[m].parentNode.removeChild(chrome[m]);
                      }
                    }
                  }
                  var code = (source.textContent || '')
                    .replace(/\r\n?/g, '\n')
                    .replace(/^\n+/, '')
                    .replace(/\s+$/, '');
                  if (!code.trim()) return 'none';
                  return 'code:' + code;
                },
                // Menu Copy last table: hand back the rows of
                // the lowest real table loaded, one row per
                // line with the columns kept apart by tabs, so
                // the newest table in the chat copies without
                // the prose around it and pastes back as a
                // table. Only a table element or a table role
                // counts; a table holding the message box is
                // chrome, nested tables keep the outermost
                // one, and rows or cells belonging to a nested
                // table never join in. A caption leads as its
                // own line; a button living in a cell is
                // chrome and comes out of a clone first. The
                // answer carries the row count (caption not
                // counted) ahead of the text. Nothing moves
                // and the highlight is untouched.
                copyLastTable: function () {
                  var all = document.querySelectorAll(
                    'table,[role="table"]');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (text.length < 2) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var tables = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) tables.push(found[j]);
                  }
                  if (!tables.length) return 'none';
                  tables.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = tables[tables.length - 1];
                  var source = target;
                  if (target.cloneNode) {
                    source = target.cloneNode(true);
                    var chrome = source.querySelectorAll(
                      'button,[role="button"]');
                    for (var m = chrome.length - 1; m >= 0; m--) {
                      if (chrome[m].parentNode) {
                        chrome[m].parentNode.removeChild(chrome[m]);
                      }
                    }
                  }
                  function cellText(el) {
                    return (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  var lines = [];
                  var captions = source.querySelectorAll('caption');
                  for (var c = 0; c < captions.length; c++) {
                    var capOwner = captions[c].closest ?
                      captions[c].closest('table,[role="table"]') :
                      null;
                    if (capOwner && capOwner !== source &&
                        capOwner !== target) continue;
                    var cap = cellText(captions[c]);
                    if (cap) { lines.push(cap); break; }
                  }
                  var rows = source.querySelectorAll(
                    'tr,[role="row"]');
                  var rowCount = 0;
                  for (var r = 0; r < rows.length; r++) {
                    var row = rows[r];
                    var owner = row.closest ?
                      row.closest('table,[role="table"]') : null;
                    if (owner && owner !== source &&
                        owner !== target) continue;
                    if (row.getAttribute &&
                        row.getAttribute('aria-hidden') === 'true') {
                      continue;
                    }
                    var cells = row.querySelectorAll(
                      'th,td,[role="cell"],[role="columnheader"],' +
                      '[role="rowheader"]');
                    var parts = [];
                    var any = false;
                    for (var d = 0; d < cells.length; d++) {
                      var cell = cells[d];
                      var cellRow = cell.closest ?
                        cell.closest('tr,[role="row"]') : null;
                      if (cellRow && cellRow !== row) continue;
                      var value = '';
                      if (!(cell.getAttribute &&
                          cell.getAttribute('aria-hidden') ===
                            'true')) {
                        value = cellText(cell);
                      }
                      if (value) any = true;
                      parts.push(value);
                    }
                    if (!parts.length || !any) continue;
                    lines.push(parts.join('\t'));
                    rowCount++;
                  }
                  if (!rowCount) return 'none';
                  return 'table:' + rowCount + '\n' +
                    lines.join('\n');
                },
                // Menu Copy last list: hand back the items of
                // the lowest real list loaded, one item per
                // line with its bullet or number kept and
                // nested items indented under their parent,
                // so the newest list in the chat copies
                // without the prose around it. Only a ul or
                // ol element or a list role counts; a list in
                // the page navigation, header, footer,
                // sidebar or a form is page chrome, a list
                // holding the message box is chrome too, and
                // nested lists keep the outermost one while
                // their items still join in, indented. A
                // button living in an item is chrome and
                // comes out of a clone first, and an item
                // reads without the nested list inside it,
                // since those items get lines of their own.
                // The answer carries the item count ahead of
                // the text. Nothing moves and the highlight
                // is untouched.
                copyLastList: function () {
                  var all = document.querySelectorAll(
                    'ul,ol,[role="list"]');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    if (el.closest && el.closest(
                        'nav,header,footer,aside,form')) continue;
                    var own = el.querySelectorAll ?
                      el.querySelectorAll('li,[role="listitem"]') : [];
                    if (!own.length) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (!text) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var lists = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) lists.push(found[j]);
                  }
                  if (!lists.length) return 'none';
                  lists.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = lists[lists.length - 1];
                  var source = target;
                  if (target.cloneNode) {
                    source = target.cloneNode(true);
                    var chrome = source.querySelectorAll(
                      'button,[role="button"]');
                    for (var m = chrome.length - 1; m >= 0; m--) {
                      if (chrome[m].parentNode) {
                        chrome[m].parentNode.removeChild(chrome[m]);
                      }
                    }
                  }
                  function isList(node) {
                    return !!node && (node.tagName === 'UL' ||
                      node.tagName === 'OL' ||
                      (node.getAttribute &&
                        node.getAttribute('role') === 'list'));
                  }
                  function itemText(item) {
                    var node = item;
                    if (item.cloneNode) {
                      node = item.cloneNode(true);
                      var inner = node.querySelectorAll(
                        'ul,ol,[role="list"]');
                      for (var q = inner.length - 1; q >= 0; q--) {
                        if (inner[q].parentNode) {
                          inner[q].parentNode.removeChild(inner[q]);
                        }
                      }
                    }
                    return (node.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                  }
                  var items = source.querySelectorAll ?
                    source.querySelectorAll('li,[role="listitem"]') : [];
                  var lines = [];
                  var counters = [];
                  for (var r = 0; r < items.length; r++) {
                    var item = items[r];
                    if (item.getAttribute &&
                        item.getAttribute('aria-hidden') === 'true') {
                      continue;
                    }
                    var owner = item.closest ?
                      item.closest('ul,ol,[role="list"]') : null;
                    var depth = 0;
                    var walk = item.parentElement || item.parent;
                    while (walk && walk !== source &&
                        walk !== target) {
                      if (isList(walk)) depth++;
                      walk = walk.parentElement || walk.parent;
                    }
                    var value = itemText(item);
                    if (!value) continue;
                    var indent = '';
                    for (var d = 0; d < depth; d++) indent += '  ';
                    var marker = '- ';
                    if (owner && owner.tagName === 'OL') {
                      var slot = null;
                      for (var c = 0; c < counters.length; c++) {
                        if (counters[c].list === owner) {
                          slot = counters[c]; break;
                        }
                      }
                      if (!slot) {
                        var startAt = 1;
                        if (owner.getAttribute) {
                          var parsed = parseInt(
                            owner.getAttribute('start'), 10);
                          if (!isNaN(parsed)) startAt = parsed;
                        }
                        slot = {list: owner, next: startAt};
                        counters.push(slot);
                      }
                      marker = slot.next + '. ';
                      slot.next++;
                    }
                    lines.push(indent + marker + value);
                  }
                  if (!lines.length) return 'none';
                  return 'list:' + lines.length + '\n' +
                    lines.join('\n');
                },
                // Menu Copy last quote: hand back the lowest
                // real quote loaded, its paragraphs kept
                // apart by a blank line and its attribution
                // kept as a last line, so the newest quoted
                // passage in the chat copies without the
                // prose around it. Only a blockquote element
                // or a blockquote role counts; a quote in the
                // page navigation, header, footer, sidebar or
                // a form is page chrome, a quote holding the
                // message box is chrome too, and nested
                // quotes keep the outermost one. A button
                // living in the quote is chrome and comes out
                // of a clone first. The answer carries the
                // line count ahead of the text. Nothing moves
                // and the highlight is untouched.
                copyLastQuote: function () {
                  var all = document.querySelectorAll(
                    'blockquote,[role="blockquote"]');
                  var box = composer();
                  var found = [];
                  for (var i = 0; i < all.length; i++) {
                    var el = all[i];
                    if (!visible(el)) continue;
                    if (el.closest &&
                        el.closest('[aria-hidden="true"]')) continue;
                    if (el.closest && el.closest(
                        'nav,header,footer,aside,form')) continue;
                    var text = (el.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (!text) continue;
                    if (box && el.contains && el.contains(box)) continue;
                    found.push(el);
                  }
                  var quotes = [];
                  for (var j = 0; j < found.length; j++) {
                    var nested = false;
                    for (var k = 0; k < found.length; k++) {
                      if (k !== j && found[k].contains &&
                          found[k].contains(found[j])) {
                        nested = true; break;
                      }
                    }
                    if (!nested) quotes.push(found[j]);
                  }
                  if (!quotes.length) return 'none';
                  quotes.sort(function (a, b) {
                    return a.getBoundingClientRect().top -
                      b.getBoundingClientRect().top;
                  });
                  var target = quotes[quotes.length - 1];
                  var source = target;
                  if (target.cloneNode) {
                    source = target.cloneNode(true);
                    var chrome = source.querySelectorAll(
                      'button,[role="button"]');
                    for (var m = chrome.length - 1; m >= 0; m--) {
                      if (chrome[m].parentNode) {
                        chrome[m].parentNode.removeChild(chrome[m]);
                      }
                    }
                  }
                  var lines = [];
                  var paras = source.querySelectorAll ?
                    source.querySelectorAll('p') : [];
                  for (var r = 0; r < paras.length; r++) {
                    if (paras[r].getAttribute &&
                        paras[r].getAttribute('aria-hidden') === 'true') {
                      continue;
                    }
                    var value = (paras[r].textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (value) lines.push(value);
                  }
                  if (!lines.length) {
                    var whole = (source.textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (!whole) return 'none';
                    lines.push(whole);
                  }
                  var credits = source.querySelectorAll ?
                    source.querySelectorAll('footer,cite') : [];
                  for (var c = 0; c < credits.length; c++) {
                    var credit = (credits[c].textContent || '')
                      .replace(/\s+/g, ' ').trim();
                    if (credit &&
                        lines.join('\n').indexOf(credit) < 0) {
                      lines.push('— ' + credit);
                    }
                  }
                  return 'quote:' + lines.length + '\n' +
                    lines.join('\n\n');
                },
                newChat: function () {
                  var els = document.querySelectorAll('a[href],button');
                  for (var i = 0; i < els.length; i++) {
                    var label = (els[i].getAttribute('aria-label') || '') + ' ' +
                      (els[i].textContent || '');
                    if (/new (chat|conversation)|start (a )?new/i.test(label) && visible(els[i])) {
                      els[i].click();
                      afterClick(els[i]);
                      return true;
                    }
                  }
                  if ((location.hostname || '').indexOf('muse.ai') >= 0) {
                    location.assign('/');
                    return true;
                  }
                  return false;
                },
                toggleVoice: function () {
                  var els = document.querySelectorAll('button,[role="button"]');
                  var stop = null, start = null, dictate = null;
                  for (var i = 0; i < els.length; i++) {
                    var el = els[i];
                    if (el.disabled || !visible(el)) continue;
                    var label = ((el.getAttribute('aria-label') || '') + ' ' +
                      (el.getAttribute('title') || '') + ' ' +
                      (el.getAttribute('data-testid') || '') + ' ' +
                      (el.textContent || '')).toLowerCase();
                    if (/(end|stop|close|exit|leave)[^.]{0,24}(voice|call|conversation)/.test(label) ||
                        /stop recording/.test(label)) {
                      if (!stop) stop = el;
                    } else if (/(start|begin|use|open)[^.]{0,24}(voice|call|conversation)|voice (mode|chat|input)|talk to|tap to (talk|speak)/.test(label)) {
                      if (!start) start = el;
                    } else if (/dictat|microphone|start recording|(^| )mic( |$)|speak/.test(label)) {
                      if (!dictate) dictate = el;
                    }
                  }
                  var target = stop || start || dictate;
                  if (!target) return 'none';
                  mark(target);
                  target.click();
                  afterClick(target);
                  return stop ? 'stopped' : 'started';
                },
                currentImageSrc: function () {
                  var cur = liveCursor();
                  if (cur && (cur.tagName || '').toLowerCase() === 'img') {
                    var csrc = cur.currentSrc || cur.src;
                    if (csrc) return csrc;
                  }
                  var imgs = document.querySelectorAll('img');
                  var best = null, bestSrc = null, bestArea = 0;
                  for (var i = 0; i < imgs.length; i++) {
                    var img = imgs[i];
                    var src = img.currentSrc || img.src;
                    if (!src || !visible(img)) continue;
                    if (img.getAttribute && img.getAttribute('aria-hidden') === 'true') continue;
                    var r = img.getBoundingClientRect();
                    if (r.width < 48 || r.height < 48) continue;
                    if (r.bottom < 0 || r.top > window.innerHeight) continue;
                    var area = r.width * r.height;
                    if (area > bestArea) { bestArea = area; best = img; bestSrc = src; }
                  }
                  return bestSrc;
                },
                // Menu Copy highlighted (no long-press on a keypad phone):
                // while typing, the selection in the box copies, or the
                // whole draft when nothing is selected (the orange
                // highlight is gone then, so the draft needs this path).
                // Otherwise a highlighted link or image copies its
                // address, a highlighted text box copies its draft, and
                // anything else copies its label text. With no highlight,
                // a page text selection copies instead; otherwise null
                // so the menu can say so.
                highlightedCopy: function () {
                  function clean(s) {
                    return (s || '').replace(/\s+/g, ' ').trim().slice(0, 20000);
                  }
                  var ae = document.activeElement;
                  if (isEditable(ae) && visible(ae)) {
                    var atag = (ae.tagName || '').toLowerCase();
                    var chosen = '';
                    if ((atag === 'input' || atag === 'textarea') &&
                        typeof ae.selectionStart === 'number' &&
                        typeof ae.selectionEnd === 'number' &&
                        ae.selectionEnd > ae.selectionStart) {
                      chosen = (ae.value || '').slice(
                        ae.selectionStart, ae.selectionEnd);
                    } else if (atag !== 'input' && atag !== 'textarea') {
                      try {
                        var selObj = window.getSelection ?
                          window.getSelection() : null;
                        if (selObj && selObj.anchorNode && ae.contains &&
                            ae.contains(selObj.anchorNode)) {
                          chosen = String(selObj);
                        }
                      } catch (e) {}
                    }
                    chosen = chosen.trim().slice(0, 20000);
                    if (chosen) return 'text:' + chosen;
                    var whole = (typeof ae.value === 'string' && ae.value) ?
                      ae.value : (ae.innerText || ae.textContent || '');
                    whole = whole.trim().slice(0, 20000);
                    return whole ? 'text:' + whole : null;
                  }
                  var cur = liveCursor();
                  if (!cur) {
                    var sel = '';
                    try {
                      sel = window.getSelection ? String(window.getSelection()) : '';
                    } catch (e) {}
                    sel = clean(sel);
                    return sel ? 'text:' + sel : null;
                  }
                  var tag = (cur.tagName || '').toLowerCase();
                  if (tag === 'a' && cur.href) return 'link:' + cur.href;
                  if (tag === 'img') {
                    var isrc = cur.currentSrc || cur.src;
                    if (isrc) return 'link:' + isrc;
                  }
                  if (tag === 'video' || tag === 'audio') {
                    var msrc = cur.currentSrc || cur.src;
                    if (msrc) return 'link:' + msrc;
                  }
                  if (isEditable(cur)) {
                    var draft = (typeof cur.value === 'string' && cur.value) ?
                      cur.value : (cur.innerText || cur.textContent || '');
                    draft = draft.trim().slice(0, 20000);
                    return draft ? 'text:' + draft : null;
                  }
                  var label = clean(cur.textContent) ||
                    clean(cur.getAttribute && cur.getAttribute('aria-label')) ||
                    clean(cur.getAttribute && cur.getAttribute('title')) ||
                    clean(cur.getAttribute && cur.getAttribute('alt')) ||
                    clean(typeof cur.value === 'string' ? cur.value : '');
                  return label ? 'text:' + label : null;
                },
                // Menu Link actions (no long-press link menu on a keypad
                // phone): the highlighted link, or the link wrapping a
                // highlighted image/element. Returns the address, a
                // newline, and the label (possibly empty) so the dialog
                // can show both; 'nonweb' for a javascript:/data:/mailto:
                // href, which is not an address to share or hand to the
                // phone's browser; null when no link is highlighted.
                // Reading only: the orange highlight stays put.
                highlightedLink: function () {
                  function clean(s) {
                    return (s || '').replace(/\s+/g, ' ').trim().slice(0, 200);
                  }
                  var cur = liveCursor();
                  if (!cur) return null;
                  var a = null;
                  if ((cur.tagName || '').toLowerCase() === 'a' && cur.href) {
                    a = cur;
                  } else if (cur.closest) {
                    try { a = cur.closest('a[href]'); } catch (e) {}
                  }
                  if (!a || !a.href) return null;
                  var href = String(a.href).trim();
                  if (!/^https?:\/\//i.test(href)) return 'nonweb';
                  var label = clean(a.textContent) ||
                    clean(a.getAttribute && a.getAttribute('aria-label')) ||
                    clean(a.getAttribute && a.getAttribute('title')) ||
                    clean(cur.getAttribute && cur.getAttribute('alt'));
                  return href + '\n' + label;
                },
                // Menu Select all text (no long-press on a keypad
                // phone): select everything in the same box Paste would
                // target, so Copy highlighted copies it, typing replaces
                // it, and the clear key deletes it. A read-only box can
                // still be selected for copying; a disabled one cannot
                // take focus at all. Returns 'selected', 'empty', or
                // 'none' (no box on this page).
                selectAllText: function () {
                  var target = editableTarget();
                  if (!target || target.disabled) return 'none';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    if (!value) return 'empty';
                    try {
                      target.setSelectionRange(0, value.length);
                    } catch (e) {
                      try { target.select(); } catch (e2) {}
                    }
                    return 'selected';
                  }
                  var text = target.innerText || target.textContent || '';
                  if (!text.trim()) return 'empty';
                  var done = false;
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (sel && document.createRange) {
                      var range = document.createRange();
                      range.selectNodeContents(target);
                      sel.removeAllRanges();
                      sel.addRange(range);
                      done = true;
                    }
                  } catch (e) {}
                  if (!done) {
                    try {
                      done = !!(document.execCommand &&
                        document.execCommand('selectAll', false, null));
                    } catch (e) {}
                  }
                  return done ? 'selected' : 'none';
                },
                // Menu Cut text (no long-press on a keypad phone): the
                // selection in the box being typed in, else the whole
                // draft; a highlighted text box cuts the same way. No
                // composer fallback and no password fields: cutting is
                // destructive, so it only ever touches the box the user
                // is in or has highlighted, and never puts a password
                // on the clipboard. This only prepares the cut and
                // returns the text; confirmCut deletes it once the
                // clipboard has it, cancelCut abandons it, so a failed
                // copy cannot lose the draft. Returns 'text:' plus the
                // exact text (spaces kept, unlike Copy), 'readonly',
                // 'password', 'empty', or 'none'.
                cutText: function () {
                  pendingCut = null;
                  var ae = document.activeElement;
                  var target = null;
                  if (isEditable(ae) && visible(ae)) {
                    target = ae;
                  } else {
                    var cur = liveCursor();
                    if (cur && isEditable(cur)) target = cur;
                  }
                  if (!target) return 'none';
                  if (target.disabled || target.readOnly) return 'readonly';
                  var tag = (target.tagName || '').toLowerCase();
                  if (tag === 'input' &&
                      (target.type || '').toLowerCase() === 'password') {
                    return 'password';
                  }
                  if (!realFocus(target)) return 'none';
                  if (tag === 'input' || tag === 'textarea') {
                    var value = typeof target.value === 'string' ?
                      target.value : '';
                    if (!value) return 'empty';
                    var start = typeof target.selectionStart === 'number' ?
                      target.selectionStart : 0;
                    var end = typeof target.selectionEnd === 'number' ?
                      target.selectionEnd : 0;
                    if (end <= start) { start = 0; end = value.length; }
                    var text = value.slice(start, end);
                    if (!text) return 'empty';
                    pendingCut = { target: target, tag: tag, value: value,
                      start: start, end: end };
                    try { target.setSelectionRange(start, end); } catch (e) {}
                    return 'text:' + text;
                  }
                  var snapshot = target.textContent || '';
                  var chosen = '';
                  var range = null;
                  try {
                    var selObj = window.getSelection ?
                      window.getSelection() : null;
                    if (selObj && selObj.anchorNode && target.contains &&
                        target.contains(selObj.anchorNode)) {
                      chosen = String(selObj);
                      if (chosen && selObj.rangeCount &&
                          selObj.getRangeAt) {
                        var live = selObj.getRangeAt(0);
                        range = live.cloneRange ? live.cloneRange() : live;
                      }
                    }
                  } catch (e) {}
                  if (chosen && range) {
                    pendingCut = { target: target, tag: tag,
                      snapshot: snapshot, range: range };
                    return 'text:' + chosen;
                  }
                  var whole = target.innerText || snapshot;
                  if (!whole.trim()) return 'empty';
                  pendingCut = { target: target, tag: tag,
                    snapshot: snapshot, range: null };
                  return 'text:' + whole;
                },
                // Second phase of menu Cut: the clipboard has the text,
                // so remove it — but only if the box still holds exactly
                // what cutText saw. Anything else is 'stale' and the
                // text stays put (it is on the clipboard either way).
                confirmCut: function () {
                  var p = pendingCut;
                  pendingCut = null;
                  if (!p || !p.target || p.target.isConnected === false) {
                    return 'stale';
                  }
                  var target = p.target;
                  if (p.tag === 'input' || p.tag === 'textarea') {
                    if (target.value !== p.value) return 'stale';
                    var next = p.value.slice(0, p.start) +
                      p.value.slice(p.end);
                    try {
                      var proto = p.tag === 'textarea' ?
                        window.HTMLTextAreaElement.prototype :
                        window.HTMLInputElement.prototype;
                      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                      if (desc && desc.set) desc.set.call(target, next);
                      else target.value = next;
                    } catch (e) { target.value = next; }
                    realFocus(target);
                    try {
                      target.setSelectionRange(p.start, p.start);
                    } catch (e) {}
                    try {
                      target.dispatchEvent(new InputEvent('input', {
                        bubbles: true, inputType: 'deleteByCut'
                      }));
                    } catch (e) {
                      target.dispatchEvent(new Event('input', {bubbles: true}));
                    }
                    return 'cut';
                  }
                  if ((target.textContent || '') !== p.snapshot) {
                    return 'stale';
                  }
                  realFocus(target);
                  var done = false;
                  try {
                    var sel = window.getSelection ?
                      window.getSelection() : null;
                    if (sel && document.createRange) {
                      var range = p.range;
                      if (!range) {
                        range = document.createRange();
                        range.selectNodeContents(target);
                      }
                      sel.removeAllRanges();
                      sel.addRange(range);
                      done = !!(document.execCommand &&
                        document.execCommand('delete', false, null));
                    }
                  } catch (e) {}
                  if (!done) {
                    try {
                      if (p.range && p.range.deleteContents) {
                        p.range.deleteContents();
                      } else {
                        target.textContent = '';
                      }
                      target.dispatchEvent(new Event('input', {bubbles: true}));
                      done = true;
                    } catch (e) {}
                  }
                  return done ? 'cut' : 'stale';
                },
                cancelCut: function () {
                  pendingCut = null;
                  return true;
                },
                // Menu Undo/Redo edit (no Ctrl+Z on a keypad phone):
                // take back, or re-apply, the last typing or deleting
                // in the box being typed in or highlighted. No composer
                // fallback, like Cut: the history belongs to the box
                // the user is in. The before/after comparison is the
                // verdict, because execCommand can claim success with
                // an empty history; a menu Paste or Cut made through
                // the value setter may not be in that history, which
                // then honestly reports 'nothing'. Returns 'undone',
                // 'redone', 'nothing', 'readonly', or 'none'.
                editHistory: function (redo) {
                  var ae = document.activeElement;
                  var target = null;
                  if (isEditable(ae) && visible(ae)) {
                    target = ae;
                  } else {
                    var cur = liveCursor();
                    if (cur && isEditable(cur)) target = cur;
                  }
                  if (!target) return 'none';
                  if (target.disabled || target.readOnly) return 'readonly';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  var before = (tag === 'input' || tag === 'textarea') ?
                    (typeof target.value === 'string' ? target.value : '') :
                    (target.textContent || '');
                  var done = false;
                  try {
                    done = !!(document.execCommand &&
                      document.execCommand(redo ? 'redo' : 'undo',
                        false, null));
                  } catch (e) {}
                  var after = (tag === 'input' || tag === 'textarea') ?
                    (typeof target.value === 'string' ? target.value : '') :
                    (target.textContent || '');
                  if (!done || after === before) return 'nothing';
                  return redo ? 'redone' : 'undone';
                },
                // Menu Paste (no long-press on a keypad phone): insert at
                // the caret of the box being typed in, else the
                // highlighted box, else the composer or first sign-in
                // field. Typing takes the indicator (realFocus), so the
                // orange highlight never sits beside the caret. Returns
                // 'pasted', 'readonly', or 'none' (no box on this page).
                pasteText: function (text) {
                  if (!text) return 'none';
                  var target = editableTarget();
                  if (!target) return 'none';
                  if (target.disabled || target.readOnly) return 'readonly';
                  if (!realFocus(target)) return 'none';
                  var tag = (target.tagName || '').toLowerCase();
                  var notify = true;
                  if (tag === 'input' || tag === 'textarea') {
                    // A single-line field cannot hold newlines; a real
                    // paste there flattens them, so do the same.
                    var insert = tag === 'input' ?
                      text.replace(/[\r\n]+/g, ' ') : text;
                    var value = typeof target.value === 'string' ? target.value : '';
                    var start = typeof target.selectionStart === 'number' ?
                      target.selectionStart : value.length;
                    var end = typeof target.selectionEnd === 'number' ?
                      target.selectionEnd : start;
                    var next = value.slice(0, start) + insert + value.slice(end);
                    // React-style controlled fields ignore a plain value
                    // assignment; the prototype setter is what a real
                    // keystroke effectively goes through.
                    try {
                      var proto = tag === 'textarea' ?
                        window.HTMLTextAreaElement.prototype :
                        window.HTMLInputElement.prototype;
                      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                      if (desc && desc.set) desc.set.call(target, next);
                      else target.value = next;
                    } catch (e) { target.value = next; }
                    try {
                      target.setSelectionRange(
                        start + insert.length, start + insert.length);
                    } catch (e) {}
                  } else {
                    // Contenteditable composer: execCommand insertText is
                    // the paste a keyboard would make (proper events,
                    // undo intact), so no extra input event after it.
                    var done = false;
                    try {
                      done = !!(document.execCommand &&
                        document.execCommand('insertText', false, text));
                    } catch (e) {}
                    if (done) {
                      notify = false;
                    } else {
                      try {
                        var sel = window.getSelection ? window.getSelection() : null;
                        if (sel && sel.rangeCount) {
                          var range = sel.getRangeAt(0);
                          range.deleteContents();
                          var node = document.createTextNode(text);
                          range.insertNode(node);
                          range.setStartAfter(node);
                          range.collapse(true);
                          sel.removeAllRanges();
                          sel.addRange(range);
                          done = true;
                        }
                      } catch (e) {}
                      if (!done) {
                        target.textContent = (target.textContent || '') + text;
                      }
                    }
                  }
                  if (notify) {
                    try {
                      target.dispatchEvent(new InputEvent('input', {
                        bubbles: true, inputType: 'insertFromPaste', data: text
                      }));
                    } catch (e) {
                      target.dispatchEvent(new Event('input', {bubbles: true}));
                    }
                  }
                  return 'pasted';
                }
              };
            })();
        """.trimIndent()
    }
}
