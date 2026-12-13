/* Some system WebViews (Cromite, on the MWE) refuse <audio>.play() without a tap, whatever the app asks, so the
   adhan after a reboot stayed silent ("blocked", 11 Dec). Web Audio is not held back, so when play() is refused the
   same file is decoded and played through an AudioContext, and the element reports playing, paused, ended, its
   duration and time as the page expects (seeking and volume too). Anything else that refuses (a bad file, no network)
   is passed on unchanged.
   The takeover belongs to that one file (Dec 2026: the Quran's player kept al-Fatiha's buffer, so al-Baqarah showed
   as playing with no sound): a new src, load(), the 'emptied' event, or play() with another file lets the element go
   and it is a normal one again. Before any of this, the app's tap (viaKey below) usually lets play() through.
   A file too big to decode in memory (over 12 MB, about 12 minutes: a long surah or adhkar; Dec 2026, the MWE page
   crashed decoding al-Kahf whole) is not taken over: play()
   is refused as before, and the page shows it paused until a tap. */
(function () {
  if (window.__pfAutoplay) return; window.__pfAutoplay = 1;
  var P = HTMLMediaElement.prototype, orig = P.play, ctx = null, inp = null, MAX = 12e6;
  var SRC = Object.getOwnPropertyDescriptor(P, 'src'), VOL = Object.getOwnPropertyDescriptor(P, 'volume'), CT = Object.getOwnPropertyDescriptor(P, 'currentTime');
  /* what happened, for a technician: the last 20 in localStorage pf-autoplay-log */
  function note(m) { try { var L = JSON.parse(localStorage.getItem('pf-autoplay-log') || '[]');
    L.push(new Date().toLocaleString('en-US') + ' ' + m); localStorage.setItem('pf-autoplay-log', JSON.stringify(L.slice(-20))); } catch (e) {} }
  /* the same loudness chain as the site's js/loud.js (compressor, +7 dB, limiter), so the adhan is as loud as on the Onn */
  function chain() { if (inp) return inp;
    var c = ctx.createDynamicsCompressor(); c.threshold.value = -24; c.ratio.value = 4; c.knee.value = 12; c.attack.value = .005; c.release.value = .25;
    var g = ctx.createGain(); g.gain.value = 2.2;
    var L = ctx.createDynamicsCompressor(); L.threshold.value = -2; L.ratio.value = 20; L.knee.value = 0; L.attack.value = .001; L.release.value = .1;
    c.connect(g); g.connect(L); L.connect(ctx.destination); return inp = c; }
  /* the whole file, or null when it is over MAX (counted as it comes, so a reply without a length is cut off too) */
  function grab(src, name) {
    var ab = window.AbortController ? new AbortController() : null;
    return fetch(src, ab ? { signal: ab.signal } : undefined).then(function (r) {
      if (!r.ok) { note(name + ' fetch ' + r.status); return null; }
      var len = +r.headers.get('content-length') || 0, big = function () { note(name + ' too big' + (len ? ' ' + Math.round(len / 1e6) + ' MB' : '')); if (ab) ab.abort(); return null; };
      if (len > MAX) return big();
      if (!r.body || !r.body.getReader) return r.arrayBuffer();
      var rd = r.body.getReader(), parts = [], n = 0;
      return (function pump() { return rd.read().then(function (x) {
        if (x.done) { var out = new Uint8Array(n), o = 0; parts.forEach(function (p) { out.set(p, o); o += p.length; }); return out.buffer; }
        n += x.value.length; if (n > MAX) { try { rd.cancel(); } catch (e) {} return big(); }
        parts.push(x.value); return pump(); }); })(); });
  }
  function viaWebAudio(el, err) {
    var src = el.currentSrc || el.src; if (!src) return Promise.reject(err);
    var from = 0; try { from = CT.get.call(el) || 0; } catch (e) {}   /* where the page had seeked to before play() */
    ctx = ctx || new (window.AudioContext || window.webkitAudioContext)();
    try { ctx.resume(); } catch (e) {}
    var name = String(src).split('?')[0].split('/').pop();
    return grab(src, name)
      .then(function (b) { if (!b) throw err; return new Promise(function (ok, no) { ctx.decodeAudioData(b, ok, function (e) { note(name + ' decode ' + e); no(e); }); }); })
      .then(function (buf) {
        if ((el.currentSrc || el.src) !== src) throw err;   /* the page moved on to another file meanwhile */
        var g = ctx.createGain(), n = null, t0 = 0, st = 'paused', at = Math.max(0, Math.min(from, buf.duration)), gone = false;
        g.gain.value = el.muted ? 0 : el.volume; g.connect(chain());
        function now() { return st === 'playing' ? Math.min(buf.duration, ctx.currentTime - t0) : at; }
        function halt() { if (!n) return; var m = n; n = null; m.onended = null; try { m.stop(); } catch (e) {} }
        function go(t) { halt(); at = Math.max(0, Math.min(t, buf.duration)); var m = n = ctx.createBufferSource(); m.buffer = buf; m.connect(g);
          m.onended = function () { if (n !== m || st !== 'playing') return; n = null; at = buf.duration; st = 'ended'; note(name + ' ended'); el.dispatchEvent(new Event('ended')); };
          t0 = ctx.currentTime - at; st = 'playing'; m.start(0, at); }
        note(name + ' playing ' + Math.round(buf.duration) + 's' + (at ? ' from ' + Math.round(at) + 's' : ''));
        function acc(k, get, set) { try { Object.defineProperty(el, k, { configurable: true, get: get, set: set }); } catch (e) {} }
        acc('paused', function () { return st !== 'playing'; });
        acc('ended', function () { return st === 'ended'; });
        acc('duration', function () { return buf.duration; });
        acc('currentTime', function () { return now(); }, function (t) { t = +t || 0; if (st === 'playing') go(t); else { at = Math.max(0, Math.min(t, buf.duration)); if (st === 'ended') st = 'paused'; }
          el.dispatchEvent(new Event('seeked')); el.dispatchEvent(new Event('timeupdate')); });
        acc('volume', function () { return VOL.get.call(el); }, function (v) { VOL.set.call(el, v); g.gain.value = el.muted ? 0 : VOL.get.call(el); });
        acc('src', function () { return SRC.get.call(el); }, function (v) { free('new file'); SRC.set.call(el, v); });
        el.pause = function () { if (st !== 'playing') return; at = now(); halt(); st = 'paused'; el.dispatchEvent(new Event('pause')); };
        el.play = function () { if ((el.currentSrc || el.src) !== src) { free('new file'); return el.play(); }
          if (st !== 'playing') { go(st === 'ended' ? 0 : at); el.dispatchEvent(new Event('play')); el.dispatchEvent(new Event('playing')); } return Promise.resolve(); };
        el.load = function () { free('load'); return P.load.call(el); };
        /* another file on this element: stop this one and give the element back its own play, pause and state */
        function free(why) { if (gone) return; gone = true; el.removeEventListener('emptied', onEmpty); halt(); st = 'paused';
          ['paused', 'ended', 'duration', 'currentTime', 'volume', 'src', 'pause', 'play', 'load'].forEach(function (k) { try { delete el[k]; } catch (e) {} });
          note(name + ' released (' + why + ')'); }
        function onEmpty() { free('emptied'); }
        el.addEventListener('emptied', onEmpty);
        go(at);
        el.dispatchEvent(new Event('play')); el.dispatchEvent(new Event('playing'));
      }, function (e) { if (e !== err) note(name + ' failed ' + (e && (e.name || e.message) || e)); throw err; });
  }
  /* First the frame app taps the WebView's top-left pixel (SalahFrame.soundGesture, app 1.0.238+): a real user activation,
     so the same play() goes through and the element plays natively, at any length. The tap's own events are swallowed
     here, before the page sees them. Only if play() is refused even then is the file decoded into Web Audio (up to MAX). */
  var tapAt = -1e9;
  ['pointerdown', 'pointerup', 'mousedown', 'mouseup', 'touchstart', 'touchend', 'click'].forEach(function (t) {
    addEventListener(t, function (e) { var p = e.changedTouches ? e.changedTouches[0] : e; if (!p) return;
      /* the app's tap lands on pixel (1,1); a finger never hits the top-left 2 px, so that corner is always swallowed */
      if ((p.clientX <= 2 && p.clientY <= 2) || (performance.now() - tapAt < 1500 && p.clientX <= 4 && p.clientY <= 4)) { e.stopImmediatePropagation(); if (t !== 'touchstart' && t !== 'touchend' && e.cancelable) e.preventDefault(); } }, true); });
  function viaKey(el, e) {
    var F = window.SalahFrame; if (!F || !F.soundGesture) return Promise.reject(e);
    tapAt = performance.now(); try { F.soundGesture(); } catch (x) { return Promise.reject(e); }
    return new Promise(function (ok) { setTimeout(ok, 300); }).then(function () { return orig.call(el); })
      .then(function () { note(String(el.currentSrc || el.src).split('?')[0].split('/').pop() + ' played after tap'); });
  }
  P.play = function () {
    var el = this, p;
    try { p = orig.call(el); } catch (e) { return Promise.reject(e); }
    return Promise.resolve(p).catch(function (e) {
      if (!e || e.name !== 'NotAllowedError') throw e;
      return viaKey(el, e).catch(function (e2) { if (e2 && e2.name && e2.name !== 'NotAllowedError') throw e2; return viaWebAudio(el, e); });
    });
  };
})();
