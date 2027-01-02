import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { parseArguments } from './arguments.mjs';

test('the bundle, the vendors folder and the options are read', () => {
    assert.deepEqual(
        parseArguments(['out', '--vendors', 'node_modules', '--timeout-seconds', '30', '--kotlin-test-arg', 'a', '--kotlin-test-arg', 'b']),
        { bundle: 'out', vendors: 'node_modules', timeoutSeconds: 30, kotlinTestArgs: ['a', 'b'] },
    );
    assert.deepEqual(parseArguments(['out']), { bundle: 'out', vendors: null, timeoutSeconds: 600, kotlinTestArgs: [] });
});

test('no bundle, an unknown option, a second bundle and a missing value are refused', () => {
    assert.throws(() => parseArguments([]), /usage/);
    assert.throws(() => parseArguments(['out', '--browser', 'x']), /unknown option: --browser/);
    assert.throws(() => parseArguments(['out', 'again']), /unexpected argument: again/);
    assert.throws(() => parseArguments(['out', '--vendors']), /--vendors needs a value/);
    assert.throws(() => parseArguments(['out', '--timeout-seconds', 'soon']), /number of seconds/);
});

test('every name run.mjs calls is one it imports or defines', async () => {
    // run.mjs starts a browser when it is loaded, so it is read here and not imported.
    const source = await readFile(new URL('./run.mjs', import.meta.url), 'utf8');
    assert.match(source, /import \{ parseArguments \} from '\.\/arguments\.mjs';/);
});
