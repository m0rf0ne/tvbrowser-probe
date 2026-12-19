/* TV Browser Probe – Helper, wird per addDocumentStartJavaScript in JEDEN Frame (auch iframes) injiziert.
 * Kommuniziert über tvbBridge (WebMessageListener) mit der App. */
(function () {
  if (window.__tvb) return;
  var isTop = window === window.top;
  var bridge = window.tvbBridge || null;

  function send(o) { if (bridge) { try { bridge.postMessage(JSON.stringify(o)); } catch (e) {} } }
  function vids() { return Array.prototype.slice.call(document.querySelectorAll('video')); }
  function area(v) { var r = v.getBoundingClientRect(); return Math.max(0, r.width) * Math.max(0, r.height); }
  function best() {
    var b = null, ba = -1;
    vids().forEach(function (v) { var a = area(v); if (a > ba) { ba = a; b = v; } });
    return b;
  }
  function state(v) {
    if (!v) return null;
    var src = v.currentSrc || '';
    return {
      paused: v.paused, t: v.currentTime || 0, d: isFinite(v.duration) ? v.duration : -1,
      muted: v.muted, readyState: v.readyState, encrypted: !!v.mediaKeys,
      srcType: src.indexOf('blob:') === 0 ? 'MSE (blob)' : (/\.m3u8/i.test(src) ? 'HLS' : (src ? 'Datei' : 'leer')),
      src: src.slice(0, 120)
    };
  }

  // --- Video-Erkennung --------------------------------------------------------
  var lastSig = '', tick = 0;
  function scan(force) {
    var v = best(), n = vids().length, a = v ? area(v) : 0;
    var sig = n + '|' + Math.round(a) + '|' + (v ? v.paused : '');
    tick++;
    if (force || sig !== lastSig || tick % 4 === 0) {
      lastSig = sig;
      send({ t: 'videos', n: n, maxArea: a, href: location.href.slice(0, 200), state: state(v) });
    }
  }
  send({ t: 'hello', href: location.href.slice(0, 200), top: isTop });
  document.addEventListener('DOMContentLoaded', function () { scan(true); });
  setInterval(scan, 1500);
  ['play', 'pause', 'loadedmetadata', 'ended'].forEach(function (ev) {
    document.addEventListener(ev, function () { scan(true); }, true);
  });
  document.addEventListener('error', function (e) {
    var t = e.target;
    if (t && t.tagName === 'VIDEO' && t.error) send({ t: 'log', msg: 'Video-Fehler code=' + t.error.code + ' ' + (t.error.message || '') });
  }, true);
  document.addEventListener('encrypted', function (e) {
    send({ t: 'log', msg: 'DRM: verschlüsselter Stream erkannt (initDataType=' + e.initDataType + ')' });
  }, true);
  document.addEventListener('fullscreenchange', function () {
    send({ t: 'log', msg: 'fullscreenchange: ' + (document.fullscreenElement ? 'an (' + document.fullscreenElement.tagName + ')' : 'aus') });
  });
  document.addEventListener('fullscreenerror', function () { send({ t: 'log', msg: 'fullscreenerror' }); });

  // --- Ergebnisse ---------------------------------------------------------------
  function result(cmd, ok, err) { send({ t: 'result', cmd: cmd, ok: ok, err: err || '', state: state(best()) }); }
  function errText(e) { return e ? ((e.name || 'Error') + ': ' + (e.message || e)) : 'unbekannt'; }
  function promiseResult(cmd, p) {
    if (p && typeof p.then === 'function') p.then(function () { result(cmd, true); }, function (e) { result(cmd, false, errText(e)); });
    else result(cmd, true);
  }

  // --- CSS-Maximierung (vereinfachter Videomodus, ohne Fullscreen-API) ----------
  var saved = [];
  var MAXCSS = 'position:fixed!important;left:0!important;top:0!important;right:auto!important;bottom:auto!important;' +
    'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;' +
    'z-index:2147483647!important;background:#000!important;margin:0!important;transform:none!important;';
  function maxEl(el, isVideo) {
    saved.push([el, el.getAttribute('style')]);
    el.setAttribute('style', (el.getAttribute('style') || '') + ';' + MAXCSS + (isVideo ? 'object-fit:contain!important;' : 'border:0!important;'));
  }
  function maximize(v) {
    maxEl(v, true);
    saved.push([document.documentElement, document.documentElement.getAttribute('style')]);
    document.documentElement.style.overflow = 'hidden';
    if (!isTop) parent.postMessage({ __tvb: 'maxframe' }, '*');
  }
  function restoreAll() {
    var n = saved.length;
    while (saved.length) {
      var s = saved.pop();
      if (s[1] === null) s[0].removeAttribute('style'); else s[0].setAttribute('style', s[1]);
    }
    return n;
  }

  // --- Frame-Kette: Position und Maximierung durch verschachtelte iframes ------
  function frameFor(src) {
    var fs = document.querySelectorAll('iframe,frame');
    for (var i = 0; i < fs.length; i++) if (fs[i].contentWindow === src) return fs[i];
    return null;
  }
  function bubbleLoc(x, y, w, h) {
    if (isTop) {
      var vv = window.visualViewport;
      send({ t: 'loc', x: x, y: y, w: w, h: h, dpr: window.devicePixelRatio || 1,
        vs: vv ? vv.scale : 1, vl: vv ? vv.offsetLeft : 0, vt: vv ? vv.offsetTop : 0 });
    } else {
      parent.postMessage({ __tvb: 'loc', x: x, y: y, w: w, h: h }, '*');
    }
  }
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (!d || typeof d !== 'object' || !d.__tvb) return;
    var fr = frameFor(e.source);
    if (!fr) return;
    if (d.__tvb === 'maxframe') {
      maxEl(fr, false);
      if (!isTop) parent.postMessage({ __tvb: 'maxframe' }, '*');
    } else if (d.__tvb === 'loc') {
      var r = fr.getBoundingClientRect();
      bubbleLoc(d.x + r.left + fr.clientLeft, d.y + r.top + fr.clientTop, d.w, d.h);
    }
  });
  function locate(v) {
    if (!v) { send({ t: 'loc', err: 'kein Video in diesem Frame' }); return; }
    var r = v.getBoundingClientRect();
    bubbleLoc(r.left, r.top, r.width, r.height);
  }

  // --- Text einfügen (Fallback für Sonderzeichen) --------------------------------
  function editable(el) {
    if (!el) return false;
    if (el.isContentEditable) return true;
    var t = (el.tagName || '').toLowerCase();
    return t === 'textarea' || (t === 'input' && !/^(button|submit|checkbox|radio|file|image|range|color|reset)$/i.test(el.type || ''));
  }
  function insert(text) {
    if (!document.hasFocus()) return;
    var el = document.activeElement;
    if (!editable(el)) return;
    var ok = false;
    try { ok = document.execCommand('insertText', false, text); } catch (e) {}
    if (!ok) {
      try {
        if (typeof el.selectionStart === 'number') el.setRangeText(text, el.selectionStart, el.selectionEnd, 'end');
        else el.value = (el.value || '') + text;
        el.dispatchEvent(new Event('input', { bubbles: true }));
        ok = true;
      } catch (e) {}
    }
    result('Text einfügen', ok, ok ? '' : 'Feld nimmt keinen Text an');
  }

  // --- JS-Scroll (Fallback, falls Mausrad-Events nicht ankommen) ---------------
  function jsScroll(o) {
    var vv = window.visualViewport, dpr = window.devicePixelRatio || 1, s = vv ? vv.scale : 1;
    var cx = (vv ? vv.offsetLeft : 0) + o.x / (dpr * s), cy = (vv ? vv.offsetTop : 0) + o.y / (dpr * s);
    var dx = o.dx / (dpr * s), dy = o.dy / (dpr * s);
    var el = document.elementFromPoint(cx, cy);
    while (el && el !== document.body && el !== document.documentElement) {
      var cs = getComputedStyle(el);
      if ((/(auto|scroll)/.test(cs.overflowY) && el.scrollHeight > el.clientHeight) ||
          (/(auto|scroll)/.test(cs.overflowX) && el.scrollWidth > el.clientWidth)) { el.scrollBy(dx, dy); return; }
      el = el.parentElement;
    }
    (document.scrollingElement || document.documentElement).scrollBy(dx, dy);
  }

  // --- Diagnose (nur im Hauptframe sinnvoll; EME braucht HTTPS) -----------------
  function withTimeout(p, ms) {
    return Promise.race([p, new Promise(function (res) { setTimeout(function () { res('Timeout'); }, ms); })]);
  }
  function diag() {
    var out = { href: location.href, secureContext: window.isSecureContext, ua: navigator.userAgent,
      uaData: null, dpr: window.devicePixelRatio, screen: [screen.width, screen.height],
      viewport: [innerWidth, innerHeight], mse: {}, nativeHls: '', eme: {} };
    try {
      if (navigator.userAgentData) out.uaData = { mobile: navigator.userAgentData.mobile,
        platform: navigator.userAgentData.platform, brands: navigator.userAgentData.brands };
    } catch (e) {}
    var types = { h264: 'video/mp4; codecs="avc1.640028"', hevc: 'video/mp4; codecs="hvc1.1.6.L120.90"',
      vp9: 'video/webm; codecs="vp09.00.40.08"', av1: 'video/mp4; codecs="av01.0.08M.08"', aac: 'audio/mp4; codecs="mp4a.40.2"' };
    var MS = window.MediaSource || window.WebKitMediaSource;
    Object.keys(types).forEach(function (k) { out.mse[k] = MS ? MS.isTypeSupported(types[k]) : false; });
    out.nativeHls = document.createElement('video').canPlayType('application/vnd.apple.mpegurl') || 'nein';
    if (!navigator.requestMediaKeySystemAccess) {
      out.eme = 'nicht verfügbar' + (window.isSecureContext ? '' : ' (kein sicherer Kontext – Diagnose auf der Startseite ausführen)');
      send({ t: 'diag', page: out });
      return;
    }
    var tests = [
      ['widevine:HW_SECURE_ALL (L1)', 'com.widevine.alpha', 'HW_SECURE_ALL'],
      ['widevine:SW_SECURE_DECODE', 'com.widevine.alpha', 'SW_SECURE_DECODE'],
      ['widevine:SW_SECURE_CRYPTO (L3)', 'com.widevine.alpha', 'SW_SECURE_CRYPTO'],
      ['playready', 'com.microsoft.playready', ''],
      ['clearkey', 'org.w3.clearkey', '']
    ];
    var jobs = tests.map(function (t) {
      var cfg = [{ initDataTypes: ['cenc'],
        videoCapabilities: [{ contentType: types.h264, robustness: t[2] }],
        audioCapabilities: [{ contentType: types.aac, robustness: t[2] ? 'SW_SECURE_CRYPTO' : '' }] }];
      return withTimeout(navigator.requestMediaKeySystemAccess(t[1], cfg).then(
        function () { return true; }, function (e) { return e.name; }), 3000)
        .then(function (v) { out.eme[t[0]] = v; });
    });
    Promise.all(jobs).then(function () { send({ t: 'diag', page: out }); });
  }

  // --- Login-Hilfe ------------------------------------------------------------------
  // Durchsucht auch offene Shadow-DOMs (Web Components), die querySelectorAll sonst nicht findet.
  function deepAll(sel) {
    var out = [], roots = [document], seen = 0;
    while (roots.length && seen < 5000) {
      var r = roots.shift();
      Array.prototype.push.apply(out, r.querySelectorAll(sel));
      var all = r.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) { seen++; if (all[i].shadowRoot) roots.push(all[i].shadowRoot); }
    }
    return out;
  }
  function deepActive() {
    var el = document.activeElement;
    while (el && el.shadowRoot && el.shadowRoot.activeElement) el = el.shadowRoot.activeElement;
    return el;
  }
  function visible(el) {
    var r = el.getBoundingClientRect(), cs = getComputedStyle(el);
    return r.width > 0 && r.height > 0 && cs.visibility !== 'hidden' && cs.display !== 'none';
  }
  function loginFields() {
    var ins = deepAll('input').filter(function (i) { return visible(i) && !i.disabled && !i.readOnly; });
    var isText = function (i) { return /^(text|email|tel|)$/.test(i.type || ''); };
    var hint = function (i) {
      return /^(email|tel)$/.test(i.type) || /username|email/.test(i.autocomplete || '') ||
        /mail|user|login|account|phone|konto|benutzer/i.test([i.name, i.id, i.placeholder, i.getAttribute('aria-label')].join(' '));
    };
    var pw = null, user = null, k;
    for (k = 0; k < ins.length; k++) if (ins[k].type === 'password') { pw = ins[k]; break; }
    if (pw) for (k = ins.indexOf(pw) - 1; k >= 0; k--) if (isText(ins[k])) { user = ins[k]; break; }
    if (!user) for (k = 0; k < ins.length; k++) if (isText(ins[k]) && hint(ins[k])) { user = ins[k]; break; }
    return { pw: pw, user: user };
  }
  function focusKind() {
    if (!document.hasFocus()) return null;
    var el = deepActive();
    if (!editable(el)) return null;
    return el.type === 'password' ? 'password' : 'text';
  }
  function setVal(el, v) {
    var d = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value');
    el.focus();
    d.set.call(el, v);  // auch für React/Vue-Formulare
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }
  function findLogin() {
    var f = loginFields(), fk = focusKind();
    if (f.pw || f.user || fk) send({ t: 'loginform', pw: !!f.pw, user: !!f.user, focus: fk });
    if (isTop) {
      // Nur Struktur, niemals Werte
      var all = deepAll('input'), vis = all.filter(visible), types = {};
      vis.forEach(function (i) { types[i.type || 'text'] = (types[i.type || 'text'] || 0) + 1; });
      var hosts = Array.prototype.slice.call(document.querySelectorAll('iframe')).map(function (f) {
        try { return new URL(f.src, location.href).host; } catch (e) { return '?'; }
      }).filter(function (h) { return h; });
      send({ t: 'logindiag', inputs: all.length, visible: vis.length, types: types,
        shadow: deepAll('*').filter(function (e) { return e.shadowRoot; }).length,
        iframes: hosts.slice(0, 6), editables: deepAll('[contenteditable=true]').length });
    }
  }
  function fillLogin(o) {
    var f = loginFields(), done = [];
    if (f.user && o.user) { setVal(f.user, o.user); done.push('E-Mail'); }
    if (f.pw && o.pass) { setVal(f.pw, o.pass); done.push('Passwort'); }
    if (f.pw) f.pw.focus(); else if (f.user) f.user.focus();
    send({ t: 'login', fields: done });
  }
  function applyZoom(v) {
    document.documentElement.style.zoom = (v && v !== 100) ? String(v / 100) : '';
  }

  // --- Textfeld-Fokus melden (damit am iPhone die Eingabe erscheint) ------------------
  var lastField = '';
  function reportField() {
    var el = document.hasFocus() ? deepActive() : null, o;
    if (editable(el)) {
      var label = (el.getAttribute('aria-label') || el.placeholder || el.name || el.title || '').slice(0, 40);
      var search = el.type === 'search' || el.getAttribute('role') === 'combobox' || el.getAttribute('role') === 'searchbox' ||
        /such|search|query|^q$/i.test([el.name, el.id, label, el.getAttribute('enterkeyhint')].join(' '));
      o = { t: 'field', on: true, kind: el.type === 'password' ? 'password' : (el.type === 'email' ? 'email' : 'text'), search: search, label: label };
    } else o = { t: 'field', on: false };
    var sig = JSON.stringify(o);
    if (sig !== lastField) { lastField = sig; send(o); }
  }
  document.addEventListener('focusin', function () { setTimeout(reportField, 0); }, true);
  document.addEventListener('focusout', function () { setTimeout(reportField, 80); }, true);

  // --- Befehle von der App --------------------------------------------------------
  function handle(o) {
    var v = best();
    switch (o.cmd) {
      case 'video':
        if (o.action === 'restore') { if (restoreAll()) result('restore', true); return; }
        if (o.action === 'exitfs') {
          if (document.fullscreenElement && document.exitFullscreen) promiseResult('exitfs', document.exitFullscreen());
          return;
        }
        if (!v) { result(o.action, false, 'kein <video> in diesem Frame'); return; }
        switch (o.action) {
          case 'toggle':
            if (v.paused) promiseResult('play() per JS', v.play()); else { v.pause(); result('pause() per JS', true); }
            return;
          case 'play': promiseResult('play() per JS', v.play()); return;
          case 'pause': v.pause(); result('pause() per JS', true); return;
          case 'seek':
            try { v.currentTime = Math.max(0, v.currentTime + (o.arg || 0)); result('seek ' + o.arg + 's', true); }
            catch (e) { result('seek', false, errText(e)); }
            return;
          case 'mute': v.muted = !v.muted; result(v.muted ? 'Ton aus' : 'Ton an', true); return;
          case 'fs':
            var f = v.requestFullscreen || v.webkitRequestFullscreen || v.webkitEnterFullscreen;
            if (!f) { result('requestFullscreen() per JS', false, 'keine Fullscreen-API'); return; }
            try { promiseResult('requestFullscreen() per JS', f.call(v)); } catch (e) { result('requestFullscreen() per JS', false, errText(e)); }
            return;
          case 'maximize': maximize(v); result('maximieren (CSS)', true); return;
        }
        return;
      case 'locate': locate(v); return;
      case 'insert': insert(o.text || ''); return;
      case 'scroll': jsScroll(o); return;
      case 'diag': diag(); return;
      case 'findlogin': findLogin(); return;
      case 'login': fillLogin(o); return;
      case 'focuskind': send({ t: 'focus', kind: focusKind() }); return;
      case 'zoom': applyZoom(o.v); return;
    }
  }

  if (bridge) bridge.onmessage = function (ev) {
    try { handle(JSON.parse(ev.data)); } catch (e) { send({ t: 'log', msg: 'Helper-Fehler: ' + errText(e) }); }
  };
  window.__tvb = { handle: handle, v: 1 };
})();
