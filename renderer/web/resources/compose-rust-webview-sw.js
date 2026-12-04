// The service worker that serves a WebView's app schemes on the web.
//
// A browser cannot load `app://host/path` in an <iframe>, so the renderer loads it from the
// page's own origin at `<page folder>/__compose_rust/app/host/path`, and this worker answers
// everything under that folder. It answers nothing itself: it asks each renderer page it
// controls which of them made the request, hands the request to the surest one over a
// MessageChannel, and turns the page's answer into the response. The page turns the request
// into the Host's WebResourceRequested event and the Host's answer into the reply.
//
// This is the page talking to its own worker. The Host and the renderer still call each other
// directly, with no JavaScript between them.
//
// A request the page fails, or does not answer within its 30 seconds, ends as a network error.
// For an HTML document, the page sends the bridge and the document start scripts as `prelude`,
// and the worker puts them in front of the document's own scripts.
'use strict';

const PREFIX = new URL('__compose_rust/', self.registration.scope);
const CLAIM_WAIT_MS = 2000;
const NULL_BODY = new Set([101, 103, 204, 205, 304]);

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);
  if (url.origin !== PREFIX.origin || !url.pathname.startsWith(PREFIX.pathname)) return;
  event.respondWith(serve(event.request, url));
});

// `<prefix>app/host/path?q` back to `app://host/path?q`.
function canonical(url) {
  const rest = url.pathname.slice(PREFIX.pathname.length);
  const slash = rest.indexOf('/');
  if (slash <= 0) return null;
  return rest.slice(0, slash) + '://' + rest.slice(slash + 1) + url.search;
}

// Asks one page how sure it is that the request is one of its nodes'.
function claim(client, message) {
  return new Promise((resolve) => {
    const channel = new MessageChannel();
    const timer = setTimeout(() => {
      channel.port1.close();
      resolve(null);
    }, CLAIM_WAIT_MS);
    channel.port1.onmessage = (event) => {
      clearTimeout(timer);
      channel.port1.onmessage = null;
      resolve({ port: channel.port1, score: (event.data && event.data.score) || 0 });
    };
    client.postMessage(message, [channel.port2]);
  });
}

async function serve(request, url) {
  const target = canonical(url);
  if (!target) return Response.error();
  const windows = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  const pages = windows.filter((c) => c.frameType === 'top-level' || c.frameType === 'auxiliary');
  const asked = await Promise.all(
    pages.map((c) => claim(c, { t: 'compose-rust-claim', url: target, referrer: request.referrer })),
  );
  const claims = asked.filter((c) => c && c.score > 0).sort((a, b) => b.score - a.score);
  for (const c of asked) if (c && c.score <= 0) c.port.close();
  if (claims.length === 0) return Response.error();
  const chosen = claims[0];
  for (const other of claims.slice(1)) {
    other.port.postMessage({ t: 'release' });
    other.port.close();
  }

  const headers = [];
  request.headers.forEach((value, name) => headers.push([name, value]));
  let body = null;
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    const buffer = await request.arrayBuffer();
    if (buffer.byteLength > 0) body = new Uint8Array(buffer);
  }

  return new Promise((resolve) => {
    let settled = false;
    const finish = (response) => {
      if (settled) return;
      settled = true;
      chosen.port.onmessage = null;
      chosen.port.close();
      resolve(response);
    };
    chosen.port.onmessage = (event) => {
      const message = event.data || {};
      if (message.t === 'answer') finish(respond(message, request));
      else finish(Response.error());
    };
    if (request.signal) {
      request.signal.addEventListener('abort', () => {
        if (settled) return;
        chosen.port.postMessage({ t: 'cancel' });
        finish(Response.error());
      });
    }
    chosen.port.postMessage(
      { t: 'serve', method: request.method, headers, body, destination: request.destination },
      body ? [body.buffer] : [],
    );
  });
}

function respond(message, request) {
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
  if (message.prelude) body = withPrelude(body, message.prelude);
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
