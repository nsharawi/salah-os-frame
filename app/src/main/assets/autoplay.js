/* Some system WebViews (Cromite, on the MWE) refuse <audio>.play() without a tap, whatever the app asks, so the
   adhan after a reboot stayed silent ("blocked", 11 Dec). Web Audio is not held back, so when play() is refused the
   same file is decoded and played through an AudioContext, and the element reports playing, paused and ended as the
   page expects. Anything else that refuses (a bad file, no network) is passed on unchanged. */
(function () {
  if (window.__pfAutoplay) return; window.__pfAutoplay = 1;
  var P = HTMLMediaElement.prototype, orig = P.play, ctx = null;
  function viaWebAudio(el, err) {
    var src = el.currentSrc || el.src; if (!src) return Promise.reject(err);
    ctx = ctx || new (window.AudioContext || window.webkitAudioContext)();
    try { ctx.resume(); } catch (e) {}
    return fetch(src).then(function (r) { if (!r.ok && r.status !== 206) throw err; return r.arrayBuffer(); })
      .then(function (b) { return new Promise(function (ok, no) { ctx.decodeAudioData(b, ok, no); }); })
      .then(function (buf) {
        var n = ctx.createBufferSource(), g = ctx.createGain(), t0 = ctx.currentTime, st = 'playing', at = 0;
        n.buffer = buf; g.gain.value = el.muted ? 0 : el.volume; n.connect(g); g.connect(ctx.destination);
        function def(k, f) { try { Object.defineProperty(el, k, { configurable: true, get: f }); } catch (e) {} }
        def('paused', function () { return st !== 'playing'; });
        def('ended', function () { return st === 'ended'; });
        def('duration', function () { return buf.duration; });
        def('currentTime', function () { return st === 'playing' ? ctx.currentTime - t0 : at; });
        el.pause = function () { if (st !== 'playing') return; at = ctx.currentTime - t0; st = 'paused';
          try { n.stop(); } catch (e) {} el.dispatchEvent(new Event('pause')); };
        el.play = function () { return Promise.resolve(); };
        n.onended = function () { if (st !== 'playing') return; at = buf.duration; st = 'ended'; el.dispatchEvent(new Event('ended')); };
        n.start();
        el.dispatchEvent(new Event('play')); el.dispatchEvent(new Event('playing'));
      }, function () { throw err; });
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
