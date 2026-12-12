/* Some system WebViews (Cromite, on the MWE) refuse <audio>.play() without a tap, whatever the app asks, so the
   adhan after a reboot stayed silent ("blocked", 11 Dec). Web Audio is not held back, so when play() is refused the
   same file is decoded and played through an AudioContext, and the element reports playing, paused and ended as the
   page expects. Anything else that refuses (a bad file, no network) is passed on unchanged. */
(function () {
  if (window.__pfAutoplay) return; window.__pfAutoplay = 1;
  var P = HTMLMediaElement.prototype, orig = P.play, ctx = null, inp = null;
  /* what happened, for a technician: the last 20 in localStorage pf-autoplay-log */
  function note(m) { try { var L = JSON.parse(localStorage.getItem('pf-autoplay-log') || '[]');
    L.push(new Date().toLocaleString('en-US') + ' ' + m); localStorage.setItem('pf-autoplay-log', JSON.stringify(L.slice(-20))); } catch (e) {} }
  /* the same loudness chain as the site's js/loud.js (compressor, +7 dB, limiter), so the adhan is as loud as on the Onn */
  function chain() { if (inp) return inp;
    var c = ctx.createDynamicsCompressor(); c.threshold.value = -24; c.ratio.value = 4; c.knee.value = 12; c.attack.value = .005; c.release.value = .25;
    var g = ctx.createGain(); g.gain.value = 2.2;
    var L = ctx.createDynamicsCompressor(); L.threshold.value = -2; L.ratio.value = 20; L.knee.value = 0; L.attack.value = .001; L.release.value = .1;
    c.connect(g); g.connect(L); L.connect(ctx.destination); return inp = c; }
  function viaWebAudio(el, err) {
    var src = el.currentSrc || el.src; if (!src) return Promise.reject(err);
    ctx = ctx || new (window.AudioContext || window.webkitAudioContext)();
    try { ctx.resume(); } catch (e) {}
    var name = String(src).split('?')[0].split('/').pop();
    return fetch(src).then(function (r) { if (!r.ok) { note(name + ' fetch ' + r.status); throw err; } return r.arrayBuffer(); })
      .then(function (b) { return new Promise(function (ok, no) { ctx.decodeAudioData(b, ok, function (e) { note(name + ' decode ' + e); no(e); }); }); })
      .then(function (buf) {
        var n = ctx.createBufferSource(), g = ctx.createGain(), t0 = ctx.currentTime, st = 'playing', at = 0;
        n.buffer = buf; g.gain.value = el.muted ? 0 : el.volume; n.connect(g); g.connect(chain());
        note(name + ' playing ' + Math.round(buf.duration) + 's');
        function def(k, f) { try { Object.defineProperty(el, k, { configurable: true, get: f }); } catch (e) {} }
        def('paused', function () { return st !== 'playing'; });
        def('ended', function () { return st === 'ended'; });
        def('duration', function () { return buf.duration; });
        def('currentTime', function () { return st === 'playing' ? ctx.currentTime - t0 : at; });
        el.pause = function () { if (st !== 'playing') return; at = ctx.currentTime - t0; st = 'paused';
          try { n.stop(); } catch (e) {} el.dispatchEvent(new Event('pause')); };
        el.play = function () { return Promise.resolve(); };
        n.onended = function () { if (st !== 'playing') return; at = buf.duration; st = 'ended'; note(name + ' ended'); el.dispatchEvent(new Event('ended')); };
        n.start();
        el.dispatchEvent(new Event('play')); el.dispatchEvent(new Event('playing'));
      }, function (e) { note(name + ' failed ' + (e && (e.name || e.message) || e)); throw err; });
  }
  P.play = function () {
    var el = this, p;
    try { p = orig.call(el); } catch (e) { return Promise.reject(e); }
    return Promise.resolve(p).catch(function (e) {
      if (!e || e.name !== 'NotAllowedError') throw e;
      return viaWebAudio(el, e);
    });
  };
})();
