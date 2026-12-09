/* A Quran recitation the frame keeps (…/qa/…) is played from the frame's storage: the request goes to the app's
   loopback, which answers from QuranStore or sends it back here with direct=1 to fetch from the network. */
browser.webRequest.onBeforeRequest.addListener(function (d) {
  if (/\/qa\//.test(d.url) && !/[?&]direct=1/.test(d.url)) return { redirectUrl: 'http://127.0.0.1:47610/qa?o=' + encodeURIComponent(d.url) };
}, { urls: ['https://app.salahos.com/*', 'https://salah-os.web.app/*'] }, ['blocking']);
