// Runs the web renderer's Kotlin/Wasm test bundle in Google Chrome.
//
// Usage: node run.mjs <test bundle directory> [--vendors <node_modules>] [--timeout-seconds N]
//            [--kotlin-test-arg ARG]...
//
// --vendors is the module's installed npm dependencies, which the toolchain serves at /vendors.
// A bundle that refers to /vendors without it fails at once rather than with a missing module.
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

import { readFile, stat } from 'node:fs/promises';
import path from 'node:path';
import { chromium } from 'playwright-core';
import { parseArguments } from './arguments.mjs';
import { TestRun } from './teamcity.mjs';
import { VENDORS_PREFIX, serve } from './serve.mjs';

async function main() {
    const options = parseArguments(process.argv.slice(2));
    const root = path.resolve(options.bundle);
    await stat(path.join(root, 'test.html')).catch(() => {
        throw new Error(`${root} has no test.html; build the test bundle first`);
    });
    if (options.vendors) {
        await stat(options.vendors).catch(() => {
            throw new Error(`--vendors ${options.vendors} does not exist`);
        });
    } else {
        for (const page of ['test.html', 'import-map-loader.js']) {
            const text = await readFile(path.join(root, page), 'utf8').catch(() => '');
            if (text.includes(VENDORS_PREFIX)) {
                throw new Error(`${page} loads npm dependencies from ${VENDORS_PREFIX}; pass --vendors <node_modules>`);
            }
        }
    }

    const server = await serve({ bundle: root, vendors: options.vendors });
    const url = new URL(`http://127.0.0.1:${server.address().port}/test.html`);
    for (const argument of options.kotlinTestArgs) url.searchParams.append('kotlin-test-arg', argument);

    // channel 'chrome' starts the Google Chrome installed on this machine, not a download.
    const browser = await chromium.launch({ channel: 'chrome', headless: true });
    const version = browser.version();
    const page = await browser.newPage();
    // Asked on the server's own address: a browser names its brands only to a secure context,
    // which the loopback address is and the empty first page is not. The path is one the
    // server has nothing for; its "not found" page is enough to ask on.
    await page.goto(new URL('/which-browser', url).href);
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
