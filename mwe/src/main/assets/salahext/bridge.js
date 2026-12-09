/* window.SalahFrame (or Tech / SelfTest on the app's own pages), as a WebView's addJavascriptInterface gives it:
   the same methods, answering at once. Each call is a synchronous request to the app's loopback (BridgeServer),
   which runs the method on the real object. The key stays here, out of the page's reach. */
(function () {
  var KEY = 'deeb930e5f9fb8721a08e5588a3d11dd', BASE = 'http://127.0.0.1:47610';
  function req(method, path, body) {
    var r = new XMLHttpRequest();
    r.open(method, BASE + path, false);
    r.setRequestHeader('X-Salah-Key', KEY);
    if (body) r.setRequestHeader('Content-Type', 'text/plain');
    r.send(body || null);
    return r.status === 200 ? JSON.parse(r.responseText) : null;
  }
  var hello = null;
  try { hello = req('GET', '/hello?u=' + encodeURIComponent(location.href)); } catch (e) { return; }
  if (!hello || !hello.objs) return;
  Object.keys(hello.objs).forEach(function (name) {
    var obj = cloneInto({}, window);
    hello.objs[name].forEach(function (m) {
      exportFunction(function () {
        var a = [];
        for (var i = 0; i < arguments.length; i++) a.push(arguments[i] === undefined ? null : arguments[i]);
        var res = null;
        try { res = req('POST', '/c', JSON.stringify({ u: location.href, o: name, m: m, a: a })); } catch (e) { return undefined; }
        return res ? res.r : undefined;
      }, obj, { defineAs: m });
    });
    window.wrappedJSObject[name] = obj;
  });
})();
