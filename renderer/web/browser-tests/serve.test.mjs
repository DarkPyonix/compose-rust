import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { BROWSER_CHECK_PATH, resolveRequest, serve } from './serve.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const bundle = path.join(here, 'fixtures', 'bundle');
const vendors = path.join(here, 'fixtures', 'vendors');

test('the bundle is served at the root and npm dependencies under /vendors', () => {
    assert.equal(resolveRequest('/test.html', { bundle, vendors }), path.join(bundle, 'test.html'));
    assert.equal(resolveRequest('/vendors/left-pad/index.mjs', { bundle, vendors }), path.join(vendors, 'left-pad', 'index.mjs'));
});

test('/vendors is not looked up in the bundle, and nothing escapes either root', () => {
    assert.equal(resolveRequest('/vendors/left-pad/index.mjs', { bundle, vendors: null }), null);
    assert.equal(resolveRequest('/../serve.mjs', { bundle, vendors }), null);
    assert.equal(resolveRequest('/vendors/../bundle/test.html', { bundle, vendors }), null);
});

test('the server answers both routes with the right content types', async () => {
    const server = await serve({ bundle, vendors });
    const base = `http://127.0.0.1:${server.address().port}`;
    try {
        const page = await fetch(`${base}/test.html`);
        assert.equal(page.status, 200);
        assert.match(page.headers.get('content-type'), /^text\/html/);
        const dependency = await fetch(`${base}/vendors/left-pad/index.mjs`);
        assert.equal(dependency.status, 200);
        assert.match(dependency.headers.get('content-type'), /^text\/javascript/);
        assert.equal(await dependency.text(), 'export default (s) => s;\n');
        assert.equal((await fetch(`${base}/vendors/missing.mjs`)).status, 404);
    } finally {
        server.close();
    }
});

test('the page the browser is asked on loads, so a navigation to it succeeds', async () => {
    const server = await serve({ bundle, vendors });
    try {
        const page = await fetch(`http://127.0.0.1:${server.address().port}${BROWSER_CHECK_PATH}`);
        assert.equal(page.status, 200);
        assert.match(page.headers.get('content-type'), /^text\/html/);
        assert.notEqual(await page.text(), '');
    } finally {
        server.close();
    }
});
