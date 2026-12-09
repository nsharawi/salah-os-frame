/* Proof of concept only. Lets the display page open the way a signed-in browser does (the access code), with a
   frame's settings if this test app has none yet, and logs frames per second so the bench can read them. */
try {
  if (!localStorage.getItem('sos-access')) localStorage.setItem('sos-access', '990e1eb6b6e6d5961630f01ba855731f7620e151570f80ed1e27d5548a31ed49');
  if (!localStorage.getItem('pf-settings')) {
    localStorage.setItem('pf-settings', JSON.stringify({ lang: 'en', time: '12-hour', masjidId: 'mca', picked: 1, photo: 'madinah-sunset', cs: 'Auto',
      weather: true, unit: '°F', alerts: true, ts: 1, vol: 0, iqMode: 'Masjid times', method: 'Automatic', asr: 'Automatic', night: 'Auto' }));
    localStorage.setItem('pf-setup', '1');
  }
} catch (e) {}
(function () {
  var n = 0, t0 = performance.now(), worst = 0, last = t0;
  function f(t) { n++; worst = Math.max(worst, t - last); last = t;
    if (t - t0 >= 5000) { console.log('SALAH_FPS ' + Math.round(n * 1000 / (t - t0)) + ' worst ' + Math.round(worst) + 'ms ' + location.hash); n = 0; t0 = t; worst = 0; }
    requestAnimationFrame(f); }
  requestAnimationFrame(f);
})();
