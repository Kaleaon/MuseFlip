(function () {
  function dbg(m) {
    try {
      var b = window.AndroidBridge;
      if (b && b.debugLog) b.debugLog(String(m));
    } catch (e) {}
  }
  /* 1. navigator.share -> system share sheet / clipboard.
   * canShare must answer for what share can really do here: the
   * bridge is absent on pages the app does not serve, a file past
   * the native 64 MiB share cap is refused before it is read into
   * memory as a data URL, and a title on its own is shareable text
   * (it used to pass canShare and then reject as nothing to share). */ try {
    if (!window._shareOverridden) {
      window._shareOverridden = true;
      var MAX_SHARE_FILE_BYTES = 64 * 1024 * 1024;
      function shareWords(b, d) {
        // Text/url/title through the sheet, else the clipboard.
        // Returns true only when a bridge call really went out.
        try {
          if ((d.text || d.url || d.title) && b.shareText) {
            b.shareText(String(d.text || d.title || ''), String(d.url || ''));
            return true;
          }
        } catch (e) {}
        try {
          var words = d.text || d.title || d.url;
          if (words && b.copyToClipboard) {
            b.copyToClipboard(String(words));
            return true;
          }
        } catch (e) {}
        return false;
      }
      navigator.share = function (data) {
        try {
          var b = window.AndroidBridge;
          var d = data || {};
          var files = d.files && d.files.length ? d.files : null;
          var bm = b
            ? (b.shareText ? 'S' : '') +
              (b.shareFile ? 'F' : '') +
              (b.copyToClipboard ? 'C' : '') +
              (b.debugLog ? 'D' : '')
            : 'none';
          dbg(
            'share called: files=' +
              (files ? files.length : 0) +
              ' text=' +
              (d.text ? 'yes' : 'no') +
              ' url=' +
              (d.url ? 'yes' : 'no') +
              ' bridge=' +
              bm,
          );
          if (!b) return Promise.reject(new Error('No share support'));
          if (files && files.length > 1)
            return Promise.reject(new Error('Multiple files not supported'));
          if (files && files.length === 1) {
            var f = files[0];
            if (!b.shareFile || (f.size && f.size > MAX_SHARE_FILE_BYTES)) {
              // Too large (or no file route): the words, if any,
              // still share; with none, say no before any read.
              if (shareWords(b, d)) return Promise.resolve();
              return Promise.reject(new Error('File too large to share'));
            }
            dbg('dispatching shareFile');
            return new Promise(function (resolve, reject) {
              var fr = new FileReader();
              fr.onloadend = function () {
                try {
                  b.shareFile(
                    String(d.title || d.text || f.name || ''),
                    String(fr.result),
                    String(f.name || 'file'),
                    String(f.type || ''),
                  );
                  resolve();
                } catch (e) {
                  if (shareWords(b, d)) resolve();
                  else reject(e);
                }
              };
              fr.onerror = function () {
                dbg('share: file read failed');
                if (shareWords(b, d)) resolve();
                else reject(new Error('Share file could not be read'));
              };
              try {
                fr.readAsDataURL(f);
              } catch (e) {
                if (shareWords(b, d)) resolve();
                else reject(e);
              }
            });
          }
          if (shareWords(b, d)) return Promise.resolve();
          return Promise.reject(new Error('Nothing to share'));
        } catch (e) {
          return Promise.reject(e);
        }
      };
      navigator.canShare = function (data) {
        try {
          var b = window.AndroidBridge;
          if (!b) return false;
          var d = data || {};
          if (d.files && d.files.length) {
            if (d.files.length !== 1 || !b.shareFile) return false;
            var f = d.files[0];
            return !(f && f.size && f.size > MAX_SHARE_FILE_BYTES);
          }
          if (d.text || d.url || d.title)
            return !!(b.shareText || b.copyToClipboard);
          return false;
        } catch (e) {
          return false;
        }
      };
      try {
        navigator.share.toString = function () {
          return 'function share() { [native code] }';
        };
      } catch (e) {}
      try {
        navigator.canShare.toString = function () {
          return 'function canShare() { [native code] }';
        };
      } catch (e) {}
    }
  } catch (e) {}
  /* 2. document.execCommand('copy') fallback. Only claim the copy
   * when the bridge really took it: no bridge, a bridge throw, or a
   * selection past the native 200,000-character clipboard cap (which
   * the native side refuses whole) all fall through to the page's
   * own command instead of reporting a copy that never landed. */ try {
    if (!window._execOverridden) {
      window._execOverridden = true;
      var origExec = document.execCommand.bind(document);
      document.execCommand = function (cmd, showUI, value) {
        if (String(cmd).toLowerCase() === 'copy') {
          var sel = window.getSelection();
          var text = sel ? sel.toString() : '';
          var b = window.AndroidBridge;
          if (text && text.length <= 200000 && b && b.copyToClipboard) {
            try {
              b.copyToClipboard(text);
              return true;
            } catch (e) {}
          }
        }
        return origExec(cmd, showUI, value);
      };
    }
  } catch (e) {}
  /* 3. blob lifetime keeper (capped: 16 blobs / 128MB).
   * Only real Blobs are kept: a MediaSource URL (streaming video)
   * is not a download waiting to happen, and evicting it would
   * break playback. A revoked blob stops counting against the cap
   * at once (its bytes are still findable for the download race,
   * and the real revoke still waits), so dead blobs cannot push
   * live ones out; eviction takes revoked entries first and never
   * the last remaining blob, however large it is. */ try {
    if (!window._blobKeep) {
      window._blobKeep = true;
      var origCreate = URL.createObjectURL;
      var origRevoke = URL.revokeObjectURL;
      var store = {};
      var order = [];
      var revoked = {};
      var total = 0;
      function drop(u) {
        var blob = store[u];
        if (blob && blob.size && !revoked[u]) total -= blob.size;
        delete store[u];
        delete revoked[u];
        var i = order.indexOf(u);
        if (i >= 0) order.splice(i, 1);
        try {
          origRevoke.call(URL, u);
        } catch (e) {}
      }
      function evict() {
        try {
          while (order.length > 1 && (order.length > 16 || total > 134217728)) {
            var victim = null;
            for (var i = 0; i < order.length; i++) {
              if (revoked[order[i]]) {
                victim = order[i];
                break;
              }
            }
            drop(victim === null ? order[0] : victim);
          }
        } catch (e) {}
      }
      URL.createObjectURL = function (blob) {
        var u = origCreate.call(URL, blob);
        try {
          if (typeof Blob !== 'undefined' && blob instanceof Blob) {
            store[u] = blob;
            order.push(u);
            if (blob.size) total += blob.size;
            evict();
          }
        } catch (e) {}
        return u;
      };
      URL.revokeObjectURL = function (u) {
        try {
          if (!store[u]) {
            // Not a kept blob (a MediaSource, say): revoke now,
            // as the page asked, with no download race to cover.
            origRevoke.call(URL, u);
            return;
          }
          if (!revoked[u]) {
            revoked[u] = true;
            if (store[u].size) total -= store[u].size;
          }
        } catch (e) {}
        setTimeout(function () {
          try {
            drop(u);
          } catch (e) {}
        }, 600000);
      };
      window.__webgptBlobs = store;
    }
  } catch (e) {}
  /* 4. blob download interception: prototype click + capture listener.
   * The native chunk collector caps a transfer at 160M base64
   * characters (about 120MB of file), so a blob past that is
   * refused before it is read whole into memory, and the refusal
   * is said through the same rejected-transfer word the native
   * side uses. With no bridge route at all the click is left
   * alone for the native download listener instead of being
   * swallowed by a read that cannot deliver. */
  var MAX_BLOB_BYTES = 120000000;
  function webgptBridgeCanReceive() {
    try {
      var b = window.AndroidBridge;
      return !!(b && (b.onBlobChunk || b.onBlobDownload));
    } catch (e) {
      return false;
    }
  }
  function webgptRefuseOversized(name) {
    try {
      var b = window.AndroidBridge;
      if (b && b.onBlobChunk) {
        // A piece count no real file can have: the collector
        // rejects the transfer whole and the user hears so.
        b.onBlobChunk(String(name || 'download'), 'application/octet-stream', 0, 1000000, '');
      } else if (b && b.onBlobFailed) {
        b.onBlobFailed();
      }
    } catch (e) {}
  }
  function webgptSendChunks(
    name,
    mime,
    b64,
  ) {
    try {
      var b = window.AndroidBridge;
      if (!b) return false;
      if (!b.onBlobChunk) {
        if (b.onBlobDownload) b.onBlobDownload(String(name), 'data:' + mime + ';base64,' + b64);
        return true;
      }
      var CH = 262144;
      var total = Math.ceil(b64.length / CH);
      if (total < 1) total = 1;
      for (var i = 0; i < total; i++) {
        b.onBlobChunk(
          String(name),
          String(mime),
          i,
          total,
          b64.substring(i * CH, Math.min((i + 1) * CH, b64.length)),
        );
      }
      return true;
    } catch (e) {
      return false;
    }
  }
  function webgptFindBlob(href) {
    try {
      var st = window.__webgptBlobs;
      if (st && st[href]) return st[href];
      for (var i = 0; i < window.frames.length; i++) {
        try {
          var fs = window.frames[i].__webgptBlobs;
          if (fs && fs[href]) return fs[href];
        } catch (e) {}
      }
      try {
        var ps = window.parent.__webgptBlobs;
        if (ps && ps[href]) return ps[href];
      } catch (e) {}
      return null;
    } catch (e) {
      return null;
    }
  }
  function webgptSendDataUrl(name, dataUrl) {
    try {
      var b = window.AndroidBridge;
      if (!b) return false;
      var comma = dataUrl.indexOf(',');
      if (comma < 0) return false;
      var meta = dataUrl.substring(5, comma);
      var semi = meta.indexOf(';');
      var mime = semi > 0 ? meta.substring(0, semi) : 'application/octet-stream';
      return webgptSendChunks(name, mime, dataUrl.substring(comma + 1));
    } catch (e) {
      return false;
    }
  }
  function webgptFetchBlob(href, name, retry) {
    try {
      dbg('blob download: ' + name);
      var blobObj = webgptFindBlob(href);
      if (blobObj) {
        dbg('blob from store: ' + (blobObj.size || '?') + ' bytes');
        if (blobObj.size && blobObj.size > MAX_BLOB_BYTES) {
          webgptRefuseOversized(name);
          return;
        }
        var fr = new FileReader();
        fr.onloadend = function () {
          try {
            dbg('blob read ok');
            webgptSendDataUrl(name || 'download', String(fr.result));
          } catch (e) {}
        };
        fr.onerror = function () {
          dbg('blob read failed');
          if (retry) retry();
        };
        fr.readAsDataURL(blobObj);
        return;
      }
      dbg('blob store miss');
      try {
        var xhr = new XMLHttpRequest();
        xhr.open('GET', href, false);
        xhr.overrideMimeType('text/plain; charset=x-user-defined');
        xhr.send();
        var s = xhr.responseText || '';
        if ((xhr.status === 200 || xhr.status === 0) && s.length > MAX_BLOB_BYTES) {
          webgptRefuseOversized(name);
          return;
        }
        if ((xhr.status === 200 || xhr.status === 0) && s.length > 0) {
          var ct = xhr.getResponseHeader('Content-Type') || '';
          if (ct.indexOf(';') > 0) ct = ct.split(';')[0];
          if (!ct) ct = 'application/octet-stream';
          var parts = [];
          for (var i = 0; i < s.length; i += 0x2000) {
            var end = Math.min(i + 0x2000, s.length);
            var buf = new Array(end - i);
            for (var j = i; j < end; j++) buf[j - i] = s.charCodeAt(j) & 0xff;
            parts.push(String.fromCharCode.apply(null, buf));
          }
          var b64 = btoa(parts.join(''));
          dbg('blob sync ok: ' + s.length + ' bytes');
          webgptSendChunks(name || 'download', ct, b64);
          return;
        }
        dbg('blob sync status ' + xhr.status);
      } catch (e) {
        dbg('blob sync xhr failed');
      }
      fetch(href)
        .then(function (r) {
          if (r && r.ok === false) throw new Error('blob fetch status ' + r.status);
          return r.blob();
        })
        .then(function (b) {
          dbg('blob fetch ok: ' + b.size + ' bytes');
          if (b.size && b.size > MAX_BLOB_BYTES) {
            webgptRefuseOversized(name);
            return;
          }
          var fr = new FileReader();
          fr.onloadend = function () {
            try {
              dbg('blob read ok');
              webgptSendDataUrl(name || 'download', String(fr.result));
            } catch (e) {}
          };
          fr.onerror = function () {
            dbg('blob read failed');
            if (retry) retry();
          };
          fr.readAsDataURL(b);
        })
        .catch(function (e) {
          dbg('blob fetch failed');
          if (retry) retry();
        });
    } catch (e) {
      dbg('blob hook error');
      if (retry) retry();
    }
  }
  try {
    if (!window._dlHook) {
      window._dlHook = true;
      var origClick = HTMLAnchorElement.prototype.click;
      HTMLAnchorElement.prototype.click = function () {
        try {
          var href = this.href || '';
          if (
            href.indexOf('blob:') === 0 &&
            this.hasAttribute('download') &&
            webgptBridgeCanReceive()
          ) {
            var self = this,
              args = arguments;
            webgptFetchBlob(href, this.getAttribute('download') || 'download', function () {
              try {
                origClick.apply(self, args);
              } catch (e) {}
            });
            return;
          }
        } catch (e) {}
        return origClick.apply(this, arguments);
      };
      document.addEventListener(
        'click',
        function (ev) {
          try {
            var t = ev && ev.target && ev.target.closest ? ev.target.closest('a[download]') : null;
            if (t) {
              var href = t.href || '';
              if (href.indexOf('blob:') === 0 && webgptBridgeCanReceive()) {
                // Either bridge route: stop the native download
                // too, or the same file saves twice.
                try {
                  ev.preventDefault();
                  ev.stopPropagation();
                } catch (e2) {}
                webgptFetchBlob(href, t.getAttribute('download') || 'download', null);
              }
            }
          } catch (e) {}
        },
        true,
      );
    }
  } catch (e) {}
  /* 5. window.open — NO HOOK. An earlier debug-only hook here     * (dbg('window.open: '+url) before origOpen.apply) broke the     * user-gesture context that WebView needs for onCreateWindow     * to fire. The toast appeared but the popup was never     * created, so external links (X, Reddit, LinkedIn) never     * reached the user's default browser. Routing now happens     * entirely in the popup's shouldOverrideUrlLoading via     * openUrlInBrowser — same as the official release. */ /* 6. beacon: proves the script is running (main frame, once per load) */ try {
    if (window.top === window && !window.__webgptBeacon) {
      window.__webgptBeacon = true;
      dbg('overrides active (main frame)');
    }
  } catch (e) {}
  try {
    if (!window.__webgptLoad) {
      var L = { lastMut: Date.now(), lastStart: Date.now(), n: 0 };
      window.__webgptLoad = L;
      var origFetch = window.fetch;
      if (origFetch) {
        window.fetch = function () {
          L.lastStart = Date.now();
          return origFetch.apply(window, arguments);
        };
      }
      var origOpen = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function () {
        L.lastStart = Date.now();
        return origOpen.apply(this, arguments);
      };
      // The observer watches the whole document, attributes and
      // text included, so leaving it on taxes every change the
      // page makes for the whole session — a streaming reply
      // most of all, on the slowest phone. Its only readers are
      // the ready watcher (first seconds of a load) and the
      // shared-file settle poll, and both poll: each poll pings,
      // the observer stays on while pings keep coming and turns
      // itself off a few seconds after they stop. The fetch/XHR
      // wrappers above stay on either way; they cost one clock
      // read per request start, so lastStart stays truthful
      // while the observer is off.
      var watching = false;
      var offAt = Date.now() + 10000;
      var offTimer = null;
      var mo = null;
      try {
        mo = new MutationObserver(function (muts) {
          L.n += muts.length;
          L.lastMut = Date.now();
        });
      } catch (e) {
        mo = null;
      }
      function watch() {
        if (!mo || watching) return watching;
        try {
          mo.observe(document, {
            childList: true,
            subtree: true,
            attributes: true,
            characterData: true,
          });
          watching = true;
        } catch (e) {}
        return watching;
      }
      function scheduleOff() {
        if (offTimer !== null || !watching) return;
        try {
          offTimer = setTimeout(function () {
            offTimer = null;
            if (Date.now() >= offAt) {
              watching = false;
              try {
                mo.disconnect();
              } catch (e) {}
            } else {
              scheduleOff();
            }
          }, Math.max(250, offAt - Date.now()));
        } catch (e) {
          offTimer = null;
        }
      }
      L.ping = function () {
        offAt = Date.now() + 4000;
        if (!watching && watch()) {
          // Changes made while the observer was off went unseen,
          // so the quiet clock restarts at the re-arm instead of
          // claiming a quiet nobody watched. A re-arm that fails
          // leaves lastMut alone: the reader then falls back to
          // the age it already had rather than waiting forever.
          L.lastMut = Date.now();
        }
        scheduleOff();
      };
      watch();
      scheduleOff();
    }
  } catch (e) {}
})();
