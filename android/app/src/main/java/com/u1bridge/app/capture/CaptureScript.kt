package com.u1bridge.app.capture

import com.u1bridge.app.data.AppJson
import kotlinx.serialization.json.JsonPrimitive

/**
 * JavaScript injected into MakerWorld pages. It never touches the DOM: it only watches responses
 * whose URL contains "f3mf" (MakerWorld's 3MF download endpoint returns JSON {name, url}) and posts
 * {name, url} to the app through `window.u1bridge` (WebViewCompat.addWebMessageListener).
 */
object CaptureScript {
    const val BRIDGE = "u1bridge"

    val HOOK: String = """
(function () {
  if (window.__u1bridgeHooked) return;
  window.__u1bridgeHooked = true;
  function post(o) { try { if (window.$BRIDGE) window.$BRIDGE.postMessage(JSON.stringify(o)); } catch (e) {} }
  function pick(j) {
    if (!j || typeof j !== 'object') return null;
    var d = (j.data && typeof j.data === 'object') ? j.data : null;
    var url = j.url || j.downloadUrl || j.download_url || j.fileUrl ||
      (d && (d.url || d.downloadUrl || d.download_url || d.fileUrl));
    var name = j.name || (d && d.name) || '';
    return (typeof url === 'string' && url) ? { name: String(name), url: url } : null;
  }
  function handle(u, text) {
    if (!u || String(u).indexOf('f3mf') < 0 || !text) return;
    try { var r = pick(JSON.parse(text)); if (r) post({ type: 'f3mf', name: r.name, url: r.url }); } catch (e) {}
  }
  var origFetch = window.fetch;
  if (typeof origFetch === 'function') {
    window.fetch = function (input) {
      var p = origFetch.apply(this, arguments);
      try {
        var u = (typeof input === 'string') ? input : (input && input.url);
        if (u && String(u).indexOf('f3mf') >= 0) {
          p.then(function (res) {
            try { res.clone().text().then(function (t) { handle(res.url || u, t); }, function () {}); } catch (e) {}
          }, function () {});
        }
      } catch (e) {}
      return p;
    };
  }
  var X = window.XMLHttpRequest && window.XMLHttpRequest.prototype;
  if (X) {
    var origOpen = X.open, origSend = X.send;
    X.open = function (m, u) { try { this.__u1url = u; } catch (e) {} return origOpen.apply(this, arguments); };
    X.send = function () {
      var x = this;
      try {
        x.addEventListener('load', function () {
          try {
            var u = x.responseURL || x.__u1url;
            if (!u || String(u).indexOf('f3mf') < 0) return;
            var t = null;
            if (x.responseType === '' || x.responseType === 'text') t = x.responseText;
            else if (x.responseType === 'json') t = JSON.stringify(x.response);
            handle(u, t);
          } catch (e) {}
        });
      } catch (e) {}
      return origSend.apply(this, arguments);
    };
  }
})();
""".trimIndent()

    /** Reads a blob: URL in the page and streams it to the app as base64 chunks. */
    fun readBlob(blobUrl: String, fileName: String): String {
        val u = AppJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(blobUrl))
        val n = AppJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(fileName))
        return """
(function (u, name) {
  var id = 'b' + Date.now();
  function post(o) { window.$BRIDGE.postMessage(JSON.stringify(o)); }
  fetch(u).then(function (r) { return r.arrayBuffer(); }).then(function (buf) {
    var bytes = new Uint8Array(buf);
    post({ type: 'blob_start', id: id, name: name, size: bytes.length });
    var CH = 3 * 87381;
    for (var i = 0; i < bytes.length; i += CH) {
      var sub = bytes.subarray(i, Math.min(i + CH, bytes.length));
      var s = '';
      for (var k = 0; k < sub.length; k += 0x8000) s += String.fromCharCode.apply(null, sub.subarray(k, k + 0x8000));
      post({ type: 'blob_chunk', id: id, data: btoa(s) });
    }
    post({ type: 'blob_end', id: id });
  }).catch(function (e) { post({ type: 'blob_error', id: id, message: String(e) }); });
})($u, $n);
""".trimIndent()
    }
}
