// The static server the harness opens the test page from. It serves what the toolchain's own
// browser test runner serves: the test bundle at `/`, and the module's installed npm
// dependencies at `/vendors`, which the bundle's import map points at when the module has any.

import { createServer } from 'node:http';
import { createReadStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import path from 'node:path';

export const VENDORS_PREFIX = '/vendors';

const types = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8',
    '.cjs': 'text/javascript; charset=utf-8',
    '.wasm': 'application/wasm',
    '.json': 'application/json',
    '.css': 'text/css; charset=utf-8',
    '.map': 'application/json',
    '.ttf': 'font/ttf',
    '.otf': 'font/otf',
    '.woff2': 'font/woff2',
    '.png': 'image/png',
    '.mp4': 'video/mp4',
};

/**
 * Maps a request path to a file: `/vendors/...` into `vendors` when there is one, everything
 * else into `bundle`. Returns null for a path outside both, or for `/vendors` with no vendors.
 */
export function resolveRequest(pathname, { bundle, vendors }) {
    let root = bundle;
    let rest = pathname;
    if (pathname === VENDORS_PREFIX || pathname.startsWith(`${VENDORS_PREFIX}/`)) {
        if (!vendors) return null;
        root = vendors;
        rest = pathname.slice(VENDORS_PREFIX.length);
    }
    const file = path.join(root, rest);
    return file.startsWith(root + path.sep) ? file : null;
}

/**
 * An empty page of the server's own, for asking the browser what it is before any test runs.
 * It has to be a page that loads: Chrome fails a navigation whose answer is an error status
 * with no body.
 */
export const BROWSER_CHECK_PATH = '/which-browser';

/** Serves the bundle and the vendors on the loopback address, on a free port. */
export async function serve({ bundle, vendors }) {
    const roots = { bundle: path.resolve(bundle), vendors: vendors ? path.resolve(vendors) : null };
    const server = createServer(async (request, response) => {
        const pathname = decodeURIComponent(new URL(request.url, 'http://localhost').pathname);
        if (pathname === BROWSER_CHECK_PATH) {
            response.writeHead(200, { 'Content-Type': types['.html'], 'Cache-Control': 'no-store' });
            response.end('<!doctype html><title>which browser</title>');
            return;
        }
        const file = resolveRequest(pathname, roots);
        try {
            if (!file) throw new Error('outside the served roots');
            const info = await stat(file);
            if (!info.isFile()) throw new Error('not a file');
            response.writeHead(200, {
                'Content-Type': types[path.extname(file)] ?? 'application/octet-stream',
                'Content-Length': info.size,
                'Cache-Control': 'no-store',
            });
            createReadStream(file).pipe(response);
        } catch {
            response.writeHead(404).end();
        }
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    return server;
}
