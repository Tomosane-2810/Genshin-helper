(function () {
  'use strict';

  if (window.__gh_mobile_shim_loaded) {
    return;
  }
  window.__gh_mobile_shim_loaded = true;
  window.__gh_bridge_loaded = true;
  window.__gh_bridge_alive = true;

  function callNative(method, path, body) {
    if (!window.GHMobileBridge || typeof window.GHMobileBridge.request !== 'function') {
      return { ok: false, status: 503, data: null, error: 'GHMobileBridge unavailable' };
    }
    try {
      const bodyStr = body === undefined || body === null ? '' : (typeof body === 'string' ? body : JSON.stringify(body));
      const raw = window.GHMobileBridge.request(String(method || 'GET'), String(path || '/status'), bodyStr);
      return JSON.parse(raw || '{}');
    } catch (err) {
      return { ok: false, status: 500, data: null, error: String(err && err.message ? err.message : err) };
    }
  }

  window.addEventListener('message', function (e) {
    if (
      e.source !== window ||
      e.origin !== window.location.origin ||
      !e.data ||
      e.data.__gh_ext !== true ||
      e.data.dir !== 'to-bg' ||
      e.data.kind !== 'API_REQUEST'
    ) {
      return;
    }
    const resp = callNative(e.data.method, e.data.path, e.data.body);
    window.postMessage(
      {
        __gh_ext: true,
        dir: 'to-page',
        kind: 'API_RESPONSE',
        reqId: e.data.reqId,
        response: resp
      },
      window.location.origin
    );
  });

  window.__ghMobilePushEvents = function (eventsJson) {
    try {
      const list = typeof eventsJson === 'string' ? JSON.parse(eventsJson) : eventsJson;
      if (!Array.isArray(list)) return;
      for (let i = 0; i < list.length; i++) {
        const msg = list[i];
        if (!msg || typeof msg !== 'object') continue;
        window.postMessage(
          Object.assign({ __gh_ext: true, dir: 'to-page' }, msg),
          window.location.origin
        );
      }
    } catch (_) {}
  };

  // Invoked by WebMapController AFTER page_main.js registers its message listener.
  window.__ghMobileNotifyReady = function () {
    window.postMessage(
      { __gh_ext: true, dir: 'to-page', kind: 'CONNECTION_STATUS', connected: true, engineActive: true },
      window.location.origin
    );
    window.postMessage(
      { __gh_ext: true, dir: 'to-page', kind: 'BRIDGE_READY' },
      window.location.origin
    );
  };
})();
