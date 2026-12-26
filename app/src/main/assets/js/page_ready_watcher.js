(function () {
  try {
    if (window.top !== window) return;
    // Exact host, not a substring: a look-alike host that merely
    // contains the site's name must not be treated as the site.
    var hst = (location.hostname || '').toLowerCase();
    if (hst !== 'muse.ai' && !hst.endsWith('.muse.ai')) return;
    if (window._webgptReadyWatch) return;
    window._webgptReadyWatch = true;
    var sent = false,
      started = Date.now(),
      boxSince = 0;
    function fire() {
      if (sent) return;
      sent = true;
      try {
        if (window.AndroidBridge && window.AndroidBridge.pageReady)
          window.AndroidBridge.pageReady();
      } catch (e) {}
    }
    function vis(el) {
      try {
        var r = el && el.getClientRects();
        // Rendered AND non-zero size: a wrapper that lays out as
        // an empty box is not a visible message box.
        return !!(r && r.length && r[0].height > 0 && r[0].width > 0);
      } catch (e) {
        return false;
      }
    }
    // The message box, in the same generic shapes SiteConfig
    // looks for; the old site's composer id and greeting markers
    // do not exist on muse.ai.
    var BOX_SELS = [
      'div[contenteditable="true"][role="textbox"]',
      '[contenteditable="true"][aria-label*="message" i]',
      '[role="textbox"][aria-label*="message" i]',
      'textarea[placeholder]',
      'textarea',
    ];
    function findBox() {
      for (var i = 0; i < BOX_SELS.length; i++) {
        var el = document.querySelector(BOX_SELS[i]);
        if (el && vis(el)) return el;
      }
      return null;
    }
    function tick() {
      if (sent) return true;
      var now = Date.now();
      if (now - started > 8000) {
        fire();
        return true;
      }
      try {
        // Keep the load tracker's observer on while this watcher
        // is still waiting, even before the box appears: the
        // quiet it reports has to cover the whole load. Once
        // this watcher fires and stops ticking, the observer
        // turns itself off instead of taxing the page all session.
        var L = window.__webgptLoad;
        if (L && L.ping) L.ping();
        if (findBox()) {
          if (!boxSince) boxSince = now;
          if (L) {
            // Box on screen and the page has stopped changing:
            // the chat has really rendered.
            if (now - L.lastMut > 2000 && now - L.lastStart > 1500) {
              fire();
              return true;
            }
          } else if (now - boxSince > 1000) {
            // No load tracker (its script could not load): a box
            // that stays visible is ready enough, instead of
            // holding the loading screen to the full timeout.
            fire();
            return true;
          }
        } else {
          boxSince = 0;
        }
      } catch (e) {}
      return false;
    }
    var iv = setInterval(function () {
      if (tick()) clearInterval(iv);
    }, 200);
  } catch (e) {}
})();
