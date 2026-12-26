(function () {
  if (window.__webgptFocusGuard) return;
  window.__webgptFocusGuard = true;
  try {
    if (window.top !== window) return;
  } catch (e) {
    return;
  }
  function hostOk() {
    try {
      var h = (location.hostname || '').toLowerCase();
      return h === 'muse.ai' || h.endsWith('.muse.ai');
    } catch (e) {
      return false;
    }
  }
  if (!hostOk()) return;
  // The message box, in the same generic shapes SiteConfig looks
  // for. Muse's exact composer markup is unverified on device, so
  // no site-specific id is named here.
  var COMPOSER_SEL =
    'div[contenteditable="true"][role="textbox"],' +
    '[contenteditable="true"][aria-label*="message" i],' +
    '[role="textbox"][aria-label*="message" i]';
  function isComposer(el) {
    if (!el || !el.matches) return false;
    try {
      if (el.matches(COMPOSER_SEL)) return true;
      if (el.closest && el.closest(COMPOSER_SEL)) return true;
      if (el.tagName === 'TEXTAREA') return true;
      return false;
    } catch (e) {
      return false;
    }
  }
  function intentActive() {
    try {
      // A deliberate D-pad "focus composer", a Center press that
      // may land in the box, and a share being typed all count as
      // user intent; the page focusing the box by itself does not.
      return (
        Date.now() < (window.__webgptShareActiveUntil || 0) ||
        Date.now() < (window.__flipgptKeyFocusUntil || 0)
      );
    } catch (e) {
      return false;
    }
  }
  // No chat-path gate: the inherited one named the old site's
  // chat paths, which muse.ai does not use, so the guard never
  // fired here and the page could open the keypad keyboard by
  // itself. On a keypad phone the box takes focus only when the
  // user asks for it, on every Muse page.
  function shouldSuppress(el) {
    try {
      return !intentActive() && isComposer(el);
    } catch (e) {
      return false;
    }
  }
  try {
    var origFocus = HTMLElement.prototype.focus;
    HTMLElement.prototype.focus = function () {
      try {
        if (shouldSuppress(this)) return;
      } catch (e) {}
      return origFocus.apply(this, arguments);
    };
  } catch (e) {}
  document.addEventListener(
    'focusin',
    function (e) {
      try {
        if (intentActive()) return;
        var t = e.target;
        if (!isComposer(t)) return;
        if (e.isTrusted) return;
        try {
          t.blur();
        } catch (_) {}
      } catch (_) {}
    },
    true,
  );
  document.addEventListener('visibilitychange', function () {
    try {
      if (
        document.visibilityState !== 'hidden' &&
        document.visibilityState !== 'visible'
      )
        return;
      if (intentActive()) return;
      var ae = document.activeElement;
      if (ae && isComposer(ae)) {
        try {
          ae.blur();
        } catch (_) {}
      }
    } catch (_) {}
  });
  try {
    var stripAutofocus = function () {
      try {
        var sels = [
          'div[contenteditable="true"][role="textbox"][autofocus]',
          '[contenteditable="true"][aria-label*="message" i][autofocus]',
          '[role="textbox"][aria-label*="message" i][autofocus]',
          'textarea[autofocus]',
        ];
        for (var i = 0; i < sels.length; i++) {
          var els = document.querySelectorAll(sels[i]);
          for (var j = 0; j < els.length; j++) {
            try {
              els[j].removeAttribute('autofocus');
            } catch (_) {}
          }
        }
      } catch (e) {}
    };
    setInterval(stripAutofocus, 500);
  } catch (e) {}
})();
