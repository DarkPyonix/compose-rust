// The service worker behind a WebView's documents on the web.
//
// It answers everything under `<page folder>/__compose_rust/`, in two forms:
//
//   <scheme>/<node>/<host>/<path>   an app scheme URL, `<scheme>://<host>/<path>`. A browser
//                                   cannot load an app scheme in an <iframe>, so the renderer
//                                   loads this instead, and the Host answers it.
//   -/<node>/<path>                 a URL on the page's own origin, `<origin>/<path>`. The worker
//                                   fetches it from the network as it is.
//
// `<node>` is the key of the WebView node whose <iframe> made the request, so the request goes
// to that node and no other, in whichever renderer page holds it. The worker asks every window
// it serves for that key over a MessageChannel; the page whose node has it takes the request.
//
// For an HTML document of either form, the page sends `prelude`: the bridge and the document
// start scripts, which the worker puts in front of the document's own scripts.
//
// A request the page fails, or does not answer within its 30 seconds, ends as a network error.
// This is the page talking to its own worker. The Host and the renderer still call each other
// directly, with no JavaScript between them.
'use strict';

const PREFIX = new URL('__compose_rust/', self.registration.scope);
const CLAIM_WAIT_MS = 2000;
const NULL_BODY = new Set([101, 103, 204, 205, 304]);
const SAME_ORIGIN = '-';

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);
  if (url.origin !== PREFIX.origin || !url.pathname.startsWith(PREFIX.pathname)) return;
  event.respondWith(serve(event.request, url));
});

// `<prefix>app/<node>/host/path?q` to its kind, node and the URL it stands for.
function parse(url) {
  const parts = url.pathname.slice(PREFIX.pathname.length).split('/');
  if (parts.length < 3 || !parts[0] || !parts[1]) return null;
  const kind = decodeURIComponent(parts[0]);
  const node = decodeURIComponent(parts[1]);
  const tail = parts.slice(2).join('/');
  const target = kind === SAME_ORIGIN
    ? PREFIX.origin + '/' + tail + url.search
    : kind + '://' + tail + url.search;
  return { kind, node, target };
}

// The first window whose node has the key, with the channel to it; null when none does.
function claim(windows, message) {
  return new Promise((resolve) => {
    let open = windows.length;
    let done = false;
    if (open === 0) resolve(null);
    const timer = setTimeout(() => { if (!done) { done = true; resolve(null); } }, CLAIM_WAIT_MS);
    for (const client of windows) {
      const channel = new MessageChannel();
      channel.port1.onmessage = (event) => {
        channel.port1.onmessage = null;
        const score = (event.data && event.data.score) || 0;
        if (score > 0 && !done) {
          done = true;
          clearTimeout(timer);
          resolve(channel.port1);
          return;
        }
        channel.port1.close();
        open -= 1;
        if (open === 0 && !done) {
          done = true;
          clearTimeout(timer);
          resolve(null);
        }
      };
      client.postMessage(message, [channel.port2]);
    }
  });
}

async function serve(request, url) {
  const parsed = parse(url);
  if (!parsed) return Response.error();
  const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  const port = await claim(windows, {
    t: 'compose-rust-claim',
    kind: parsed.kind,
    node: parsed.node,
    url: parsed.target,
  });
  const document = request.destination === 'document' || request.destination === 'iframe';
  if (!port) {
    // The node is gone. A page of the origin still loads, without anything put in front.
    if (parsed.kind === SAME_ORIGIN) return fetch(parsed.target, { credentials: 'include' });
    return Response.error();
  }

  const headers = [];
  request.headers.forEach((value, name) => headers.push([name, value]));
  let body = null;
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    const buffer = await request.arrayBuffer();
    if (buffer.byteLength > 0) body = new Uint8Array(buffer);
  }

  const answer = await new Promise((resolve) => {
    let settled = false;
    const finish = (message) => {
      if (settled) return;
      settled = true;
      port.onmessage = null;
      port.close();
      resolve(message);
    };
    port.onmessage = (event) => finish(event.data || {});
    if (request.signal) {
      request.signal.addEventListener('abort', () => {
        if (settled) return;
        port.postMessage({ t: 'cancel' });
        finish({ t: 'fail' });
      });
    }
    port.postMessage(
      { t: 'serve', kind: parsed.kind, method: request.method, headers, body: body ? body.slice() : null, destination: request.destination },
    );
  });

  if (answer.t === 'proxy') {
    const init = { method: request.method, headers: request.headers, credentials: 'include', redirect: 'follow' };
    if (body) init.body = body;
    let response;
    try {
      response = await fetch(parsed.target, init);
    } catch (e) {
      return Response.error();
    }
    const type = response.headers.get('content-type') || '';
    if (!document || !answer.prelude || !/^\s*text\/html/i.test(type)) return response;
    const bytes = withPrelude(new Uint8Array(await response.arrayBuffer()), answer.prelude);
    const out = new Headers(response.headers);
    out.delete('content-length');
    out.delete('content-encoding');
    return new Response(bytes, { status: response.status, statusText: response.statusText, headers: out });
  }
  if (answer.t === 'answer') return respond(answer, request, document);
  return Response.error();
}

function respond(message, request, document) {
  let status = Number(message.status) | 0;
  if (status < 200 || status > 599) status = 200;
  const headers = new Headers();
  for (const [name, value] of message.headers || []) {
    try {
      headers.append(name, value);
    } catch (e) {
      // A header the browser does not allow in a response is left out.
    }
  }
  if (message.mime) headers.set('content-type', message.mime);
  if (NULL_BODY.has(status) || request.method === 'HEAD') return new Response(null, { status, headers });
  let body = message.body instanceof Uint8Array ? message.body : new Uint8Array(message.body || 0);
  if (document && message.prelude) body = withPrelude(body, message.prelude);
  return new Response(body, { status, headers });
}

// The prelude goes after a doctype, so the document keeps its standards mode, and before
// everything else.
function withPrelude(body, prelude) {
  const text = new TextDecoder().decode(body);
  const trimmed = text.replace(/^\s+/, '');
  let out;
  if (/^<!doctype/i.test(trimmed)) {
    const end = trimmed.indexOf('>');
    out = trimmed.slice(0, end + 1) + prelude + trimmed.slice(end + 1);
  } else {
    out = prelude + text;
  }
  return new TextEncoder().encode(out);
}
