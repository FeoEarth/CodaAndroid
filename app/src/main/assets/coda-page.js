// SPDX-License-Identifier: AGPL-3.0-or-later
// Injected into a fresh, isolated HTTPS document. Chromium itself has network access disabled.
(function () {
  'use strict';
  const pending = new Map();
  const channel = window.codaAndroid;
  let serial = 0;
  function send(type, id, data) { channel.postMessage(JSON.stringify({type, id, data})); }
  function request(data, type = 'request') {
    return new Promise((resolve, reject) => {
      if (pending.size >= 12) return reject(new Error('busy'));
      const id = String(++serial);
      pending.set(id, {resolve, reject});
      try { send(type, id, data); }
      catch (e) { pending.delete(id); reject(e); }
    });
  }
  channel.onmessage = event => {
    const reply = JSON.parse(event.data);
    const p = pending.get(reply.id);
    if (!p) return;
    pending.delete(reply.id);
    if (reply.data) p.resolve(reply.data);
    else p.reject(new Error(reply.error || 'network'));
  };
  if (document.currentScript.dataset.fetch === 'true') {
    window.webkit = {messageHandlers: {codaFetch: {postMessage: data => request(data, 'fetch')}}};
  }
  window.codaEvaluate = async (id, code, args, globalScript) => {
    try {
      let result;
      if (globalScript) (0, eval)(code);
      else {
        const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
        result = await new AsyncFunction(...Object.keys(args), code)(...Object.values(args));
      }
      send('ok', id, result == null ? null : result);
    } catch (_) { send('error', id, null); }
  };
  window.fetch = async function (input, init) {
    const req = new Request(input, init);
    const headers = {};
    req.headers.forEach((value, key) => { headers[key] = value; });
    const data = await request({method: req.method, url: req.url, headers,
      body: req.method === 'POST' ? await req.text() : null});
    const empty = req.method === 'HEAD' || data.status === 204 || data.status === 205 || data.status === 304;
    const response = new Response(empty ? null : data.body, {headers: data.headers, status: data.status});
    Object.defineProperty(response, 'url', {value: data.url});
    return response;
  };

  // Use the browser's EventTarget and prototype so provider SDK wrappers remain in the call chain.
  const xhrs = new WeakMap();
  const proto = XMLHttpRequest.prototype;
  function field(xhr, name, value) { Object.defineProperty(xhr, name, {configurable: true, value}); }
  function emit(xhr, name) { xhr.dispatchEvent(new Event(name)); }
  proto.open = function (method, url) {
    xhrs.set(this, {method: String(method).toUpperCase(), url: new URL(url, location.href).href,
      headers: Object.create(null)});
    field(this, 'readyState', 1);
    emit(this, 'readystatechange');
  };
  proto.setRequestHeader = function (name, value) { xhrs.get(this).headers[String(name)] = String(value); };
  proto.abort = function () {
    if (xhrs.delete(this)) { emit(this, 'abort'); emit(this, 'loadend'); }
  };
  proto.send = function (body) {
    const xhr = this, data = xhrs.get(xhr);
    const done = (event, result) => {
      if (xhrs.get(xhr) !== data) return;
      xhrs.delete(xhr);
      const text = result ? result.body : '';
      const headers = result ? result.headers : {};
      field(xhr, 'status', result ? result.status : 0);
      field(xhr, 'responseURL', result ? result.url : data.url);
      field(xhr, 'responseText', text);
      let value = text;
      if (xhr.responseType === 'json') { try { value = JSON.parse(text); } catch (_) { value = null; } }
      field(xhr, 'response', value);
      field(xhr, 'readyState', 4);
      xhr.getAllResponseHeaders = () => Object.keys(headers).map(k => k + ': ' + headers[k]).join('\r\n');
      xhr.getResponseHeader = key => headers[String(key).toLowerCase()] || null;
      emit(xhr, 'readystatechange'); emit(xhr, event); emit(xhr, 'loadend');
    };
    data.body = body == null ? null : String(body);
    request(data).then(r => done('load', r), () => done('error'));
  };
  send('ready', '', null);
})();
