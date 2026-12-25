// Reads the TeamCity service messages kotlin.test prints to the console of a Kotlin/Wasm test
// page, and keeps the outcome of every test.

/** The marker the toolchain's generated test.html prints once no suite is running. */
export const FINISHED_MARKER = '__KOTLIN_TOOLCHAIN_BROWSER_TESTS_FINISHED__';

const unescapes = { "|'": "'", '|n': '\n', '|r': '\r', '||': '|', '|[': '[', '|]': ']' };

function unescape(value) {
    return value.replace(/\|0x[0-9a-fA-F]{4}|\|['nr|[\]]/g, (match) =>
        match.startsWith('|0x') ? String.fromCharCode(parseInt(match.slice(3), 16)) : unescapes[match]);
}

/** Parses one `##teamcity[name key='value' ...]` line, or returns null for any other line. */
export function parseServiceMessage(line) {
    const head = /^##teamcity\[([A-Za-z]+)(.*)\]\s*$/s.exec(line.trim());
    if (!head) return null;
    const attributes = {};
    const attribute = /([A-Za-z_][\w.-]*)='((?:[^|']|\|.)*)'/g;
    for (let match; (match = attribute.exec(head[2])) !== null; ) {
        attributes[match[1]] = unescape(match[2]);
    }
    return { name: head[1], attributes };
}

/** Collects test results from console lines. */
export class TestRun {
    constructor() {
        this.suites = [];
        this.results = [];
        this.finished = false;
        this.current = new Map();
    }

    /** Feeds one console line. Returns the result of a test that just ended, if one did. */
    accept(line) {
        if (line.startsWith(FINISHED_MARKER)) {
            this.finished = true;
            return null;
        }
        const message = parseServiceMessage(line);
        if (!message) return null;
        const { name, attributes } = message;
        const key = attributes.name;
        switch (name) {
            case 'testSuiteStarted':
                this.suites.push(key);
                return null;
            case 'testSuiteFinished':
                this.suites.pop();
                return null;
            case 'testStarted':
                this.current.set(key, { suite: this.suites.join('.'), name: key, status: 'passed' });
                return null;
            case 'testFailed': {
                const test = this.current.get(key) ?? { suite: this.suites.join('.'), name: key };
                test.status = 'failed';
                test.message = attributes.message ?? '';
                test.details = attributes.details ?? '';
                this.current.set(key, test);
                return null;
            }
            case 'testIgnored': {
                const test = this.current.get(key) ?? { suite: this.suites.join('.'), name: key };
                test.status = 'ignored';
                this.current.set(key, test);
                return null;
            }
            case 'testFinished': {
                const test = this.current.get(key) ?? { suite: this.suites.join('.'), name: key, status: 'passed' };
                this.current.delete(key);
                test.durationMs = attributes.duration === undefined ? undefined : Number(attributes.duration);
                this.results.push(test);
                return test;
            }
            default:
                return null;
        }
    }

    count(status) {
        return this.results.filter((test) => test.status === status).length;
    }

    /** Why this run failed, or an empty list when it passed. */
    problems() {
        const problems = [];
        if (!this.finished) problems.push('the page never reported that the tests finished');
        for (const test of this.current.values()) {
            problems.push(`${test.suite}.${test.name} started and never finished`);
        }
        if (this.results.length === 0) problems.push('no test ran');
        else if (this.count('passed') === 0 && this.count('failed') === 0) problems.push('every test was ignored');
        const failed = this.count('failed');
        if (failed > 0) problems.push(`${failed} test(s) failed`);
        return problems;
    }
}
