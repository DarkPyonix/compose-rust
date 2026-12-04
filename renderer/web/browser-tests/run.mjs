// Runs the web renderer's Kotlin/Wasm test bundle in Google Chrome.
//
// Usage: node run.mjs <test bundle directory> [--timeout-seconds N] [--kotlin-test-arg ARG]...
//
// The Kotlin toolchain's own `kotlin test -p wasmJs` always launches Playwright's open-source
// Chromium and has no setting for another browser. Chromium cannot decode H.264, which the
// media tests need, so this serves the bundle the toolchain built (`kotlin task
// :web:buildWasmJsAppWasmJsTestDebug`) and opens its test.html in Google Chrome instead. The
// page is the toolchain's own: it starts kotlin.test, which prints TeamCity service messages,
// and prints a marker once no suite is running.
//
// Fails on a failed test, on no test at all, on an uncaught page error, on a page that never
// finishes, and on any browser that does not say it is Google Chrome.

import { createServer } from 'node:http';
import { createReadStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import path from 'node:path';
import { chromium } from 'playwright-core';
import { TestRun } from './teamcity.mjs';

const types = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8',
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

function parseArguments(argv) {
    const options = { bundle: null, timeoutSeconds: 600, kotlinTestArgs: [] };
    for (let i = 0; i < argv.length; i++) {
        const argument = argv[i];
        if (argument === '--timeout-seconds') options.timeoutSeconds = Number(argv[++i]);
        else if (argument === '--kotlin-test-arg') options.kotlinTestArgs.push(argv[++i]);
        else if (!options.bundle) options.bundle = argument;
        else throw new Error(`unexpected argument: ${argument}`);
    }
    if (!options.bundle) throw new Error('usage: node run.mjs <test bundle directory> [--timeout-seconds N]');
    return options;
}

/** Serves a directory over HTTP on the loopback address, as the toolchain's runner does. */
async function serve(root) {
    const server = createServer(async (request, response) => {
        const pathname = decodeURIComponent(new URL(request.url, 'http://localhost').pathname);
        const file = path.join(root, pathname);
        if (!file.startsWith(root + path.sep)) {
            response.writeHead(403).end();
            return;
        }
        try {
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

async function main() {
    const options = parseArguments(process.argv.slice(2));
    const root = path.resolve(options.bundle);
    await stat(path.join(root, 'test.html')).catch(() => {
        throw new Error(`${root} has no test.html; build the test bundle first`);
    });

    const server = await serve(root);
    const url = new URL(`http://127.0.0.1:${server.address().port}/test.html`);
    for (const argument of options.kotlinTestArgs) url.searchParams.append('kotlin-test-arg', argument);

    // channel 'chrome' starts the Google Chrome installed on this machine, not a download.
    const browser = await chromium.launch({ channel: 'chrome', headless: true });
    const version = browser.version();
    const page = await browser.newPage();
    const { userAgent, brands } = await page.evaluate(() => ({
        userAgent: navigator.userAgent,
        brands: navigator.userAgentData?.brands?.map((brand) => brand.brand) ?? [],
    }));
    console.log(`browser: ${version}, ${userAgent}`);
    if (!brands.includes('Google Chrome')) {
        await browser.close();
        server.close();
        throw new Error(`the browser is not Google Chrome; it reports the brands ${JSON.stringify(brands)}`);
    }

    const testRun = new TestRun();
    const pageErrors = [];
    page.on('console', (message) => {
        const text = message.text();
        const ended = testRun.accept(text);
        if (ended) {
            const label = { passed: 'ok    ', failed: 'FAIL  ', ignored: 'skip  ' }[ended.status];
            const duration = ended.durationMs === undefined ? '' : ` (${ended.durationMs} ms)`;
            console.log(`${label}${ended.suite}.${ended.name}${duration}`);
            if (ended.status === 'failed') {
                if (ended.message) console.log(`        ${ended.message}`);
                if (ended.details) console.log(ended.details.replace(/^/gm, '        '));
            }
        } else if (!text.startsWith('##teamcity[')) {
            console.log(`[page] ${text}`);
        }
    });
    page.on('pageerror', (error) => {
        pageErrors.push(error);
        console.log(`[page error] ${error.stack ?? error.message}`);
    });

    let timedOut = false;
    try {
        await page.goto(url.href);
        const deadline = Date.now() + options.timeoutSeconds * 1000;
        while (!testRun.finished && pageErrors.length === 0 && Date.now() < deadline) {
            await new Promise((resolve) => setTimeout(resolve, 100));
        }
        timedOut = !testRun.finished && pageErrors.length === 0;
    } finally {
        await browser.close();
        server.close();
    }

    const problems = testRun.problems();
    if (timedOut) problems.unshift(`the tests did not finish within ${options.timeoutSeconds} s`);
    if (pageErrors.length > 0) problems.unshift(`${pageErrors.length} uncaught page error(s)`);
    console.log(
        `\n${testRun.count('passed')} passed, ${testRun.count('failed')} failed, ` +
            `${testRun.count('ignored')} ignored, in Google Chrome ${version}`,
    );
    if (problems.length > 0) {
        for (const problem of problems) console.error(`FAIL: ${problem}`);
        process.exit(1);
    }
}

main().catch((error) => {
    console.error(`FAIL: ${error.message}`);
    process.exit(1);
});
