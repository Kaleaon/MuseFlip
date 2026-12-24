package org.webgpt.app

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONTokener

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

    /** @return true if the key was consumed. */
    fun handle(event: KeyEvent): Boolean {
        val code = event.keyCode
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
            KeyEvent.KEYCODE_DPAD_UP -> unlessEditing(event) { eval("scrollPage(-1)") }
            KeyEvent.KEYCODE_DPAD_DOWN -> unlessEditing(event) { eval("scrollPage(1)") }
            KeyEvent.KEYCODE_DPAD_LEFT -> unlessEditing(event) { eval("stepFocus(-1)") }
            KeyEvent.KEYCODE_DPAD_RIGHT -> unlessEditing(event) { eval("stepFocus(1)") }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) unlessEditing(event) { activate() }
            }
        }
        return true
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
                result == "editable" -> showKeyboard()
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
            }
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

    private fun focusComposer() {
        val webView = activeView() ?: return
        webView.evaluateJavascript(HELPER_JS + "\nwindow.__flipgpt.focusComposer();") { value ->
            if (value == "true") {
                showKeyboard()
            } else {
                toast(activity.getString(R.string.keypad_no_composer))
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
        val items = arrayOf(
            activity.getString(R.string.keypad_menu_composer),
            activity.getString(R.string.keypad_menu_done_typing),
            activity.getString(R.string.keypad_menu_voice),
            activity.getString(R.string.keypad_menu_new_chat),
            activity.getString(R.string.keypad_menu_reload),
            activity.getString(R.string.keypad_menu_settings),
            activity.getString(R.string.keypad_menu_share),
            activity.getString(R.string.keypad_menu_image),
            activity.getString(R.string.keypad_menu_zoom_in),
            activity.getString(R.string.keypad_menu_zoom_out),
            activity.getString(R.string.keypad_menu_help),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> focusComposer()
                    1 -> doneTyping(announce = true)
                    2 -> toggleVoice()
                    // New chat navigates the main page; while a popup (sign-in)
                    // is up that page is hidden, so say so instead of
                    // navigating behind the user's back. Reload/share act on
                    // the visible page.
                    3 -> if (activity.popups.hasOpenPopup()) {
                        toast(activity.getString(R.string.keypad_finish_popup_first))
                    } else {
                        eval("newChat()")
                    }
                    4 -> activeView()?.reload()
                    5 -> activity.startActivity(Intent(activity, SettingsActivity::class.java))
                    6 -> activity.shareText(null, activeView()?.url ?: SiteConfig.HOME_URL)
                    7 -> imageActionsFromMenu()
                    // No pinch on a keypad phone: zoom lives in the menu and
                    // acts on the visible page, popup included.
                    8 -> zoomPage(inward = true)
                    9 -> zoomPage(inward = false)
                    10 -> showHelp()
                }
            }
            .show()
            .focusFirstListItem()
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

    private fun showHelp() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.keypad_help_title)
            .setMessage(R.string.keypad_help_body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
            .focusPositiveButton()
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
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
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
        )

        /**
         * Idempotent page helper. Re-evaluated before every key action so it
         * survives SPA navigations without a document-start registration;
         * the guard makes repeat installs a no-op.
         */
        val HELPER_JS = """
            (function () {
              if (window.__flipgpt && window.__flipgpt.blurEditing) return;
              var cursor = null;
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
                  'box-shadow:none !important;}';
                (document.head || document.documentElement).appendChild(s);
              }
              function visible(el) {
                if (!el || !el.getBoundingClientRect) return false;
                var r = el.getBoundingClientRect();
                if (r.width < 4 || r.height < 4) return false;
                var st = window.getComputedStyle(el);
                return st.display !== 'none' && st.visibility !== 'hidden';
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
                var sel = 'a[href],button,input,textarea,select,img,summary,' +
                  'label[for],[contenteditable="true"],[role="button"],' +
                  '[role="switch"],[role="checkbox"],[role="radio"],' +
                  '[role="menuitem"],[role="tab"],[role="link"],[tabindex]';
                var all = document.querySelectorAll(sel);
                var out = [];
                for (var i = 0; i < all.length && out.length < 300; i++) {
                  var el = all[i];
                  if (el.disabled) continue;
                  if ((el.type || '').toLowerCase() === 'hidden') continue;
                  if (el.getAttribute && el.getAttribute('tabindex') === '-1' &&
                      !isEditable(el)) continue;
                  if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') continue;
                  if (el.closest && el.closest('[aria-hidden="true"]')) continue;
                  if (!visible(el)) continue;
                  // One stop per control: skip elements nested inside an
                  // already-kept one (a span in a button, the input inside
                  // its label). Images stay even inside links, so Center
                  // can still offer share/save on them.
                  var nested = false;
                  if ((el.tagName || '').toLowerCase() !== 'img') {
                    for (var k = 0; k < out.length; k++) {
                      if (out[k].contains && out[k].contains(el)) { nested = true; break; }
                    }
                  }
                  if (nested) continue;
                  // Images are highlightable so Center can open share/save,
                  // but skip icons/avatars too small to be the point.
                  if ((el.tagName || '').toLowerCase() === 'img') {
                    var ir = el.getBoundingClientRect();
                    if (ir.width < 48 || ir.height < 48) continue;
                    if (!el.currentSrc && !el.src) continue;
                  }
                  out.push(el);
                }
                return out;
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
                if (el) {
                  document.documentElement.classList.add('flipgpt-keypad-mode');
                  el.classList.add('flipgpt-key-focus');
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
              window.__flipgpt = {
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
                stepFocus: function (dir) {
                  var list = focusables();
                  if (!list.length) return false;
                  var cur = liveCursor();
                  var idx = cur ? list.indexOf(cur) : -1;
                  if (idx < 0) {
                    mark(dir > 0 ? list[0] : list[list.length - 1]);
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
                  try { cur.focus({preventScroll: true}); } catch (e) {}
                  cur.click();
                  afterClick(cur);
                  return 'clicked';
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
                }
              };
            })();
        """.trimIndent()
    }
}
