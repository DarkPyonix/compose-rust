import { test } from 'node:test';
import assert from 'node:assert/strict';
import { FINISHED_MARKER, TestRun, parseServiceMessage } from './teamcity.mjs';

test('parses a service message and unescapes its values', () => {
    const message = parseServiceMessage("##teamcity[testFailed name='a|'b' message='x|ny |[1|]' flowId='3']");
    assert.deepEqual(message, { name: 'testFailed', attributes: { name: "a'b", message: 'x\ny [1]', flowId: '3' } });
    assert.equal(parseServiceMessage('plain log line'), null);
});

function run(lines) {
    const testRun = new TestRun();
    for (const line of lines) testRun.accept(line);
    return testRun;
}

const passing = [
    "##teamcity[testSuiteStarted name='WebFilesTest']",
    "##teamcity[testStarted name='readsAFile']",
    "##teamcity[testFinished name='readsAFile' duration='4']",
    "##teamcity[testSuiteFinished name='WebFilesTest']",
    FINISHED_MARKER,
];

test('a run whose tests all pass has no problems', () => {
    const testRun = run(passing);
    assert.deepEqual(testRun.problems(), []);
    assert.deepEqual(testRun.results, [{ suite: 'WebFilesTest', name: 'readsAFile', status: 'passed', durationMs: 4 }]);
});

test('a failed test fails the run', () => {
    const testRun = run([
        "##teamcity[testSuiteStarted name='S']",
        "##teamcity[testStarted name='t']",
        "##teamcity[testFailed name='t' message='boom' details='at line 3']",
        "##teamcity[testFinished name='t']",
        "##teamcity[testSuiteFinished name='S']",
        FINISHED_MARKER,
    ]);
    assert.deepEqual(testRun.problems(), ['1 test(s) failed']);
    assert.equal(testRun.results[0].message, 'boom');
});

test('a run with no tests fails', () => {
    assert.deepEqual(run([FINISHED_MARKER]).problems(), ['no test ran']);
});

test('a run that never finishes fails', () => {
    assert.deepEqual(run(passing.slice(0, 4)).problems(), ['the page never reported that the tests finished']);
});

test('a test left running fails the run', () => {
    const testRun = run([
        "##teamcity[testSuiteStarted name='S']",
        "##teamcity[testStarted name='hangs']",
        FINISHED_MARKER,
    ]);
    assert.deepEqual(testRun.problems(), ['S.hangs started and never finished', 'no test ran']);
});
