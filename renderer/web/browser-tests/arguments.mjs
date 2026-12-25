// What run.mjs is asked to do, read from its command line.

const USAGE =
    'usage: node run.mjs <test bundle directory> [--vendors <node_modules>] [--timeout-seconds N] [--kotlin-test-arg ARG]...';

/** Reads the bundle directory and the options after it; an argument it does not know is an error. */
export function parseArguments(argv) {
    const options = { bundle: null, vendors: null, timeoutSeconds: 600, kotlinTestArgs: [] };
    const value = (i, name) => {
        if (i >= argv.length) throw new Error(`${name} needs a value\n${USAGE}`);
        return argv[i];
    };
    for (let i = 0; i < argv.length; i++) {
        const argument = argv[i];
        if (argument === '--vendors') options.vendors = value(++i, argument);
        else if (argument === '--timeout-seconds') {
            options.timeoutSeconds = Number(value(++i, argument));
            if (!(options.timeoutSeconds > 0)) throw new Error(`--timeout-seconds takes a number of seconds\n${USAGE}`);
        } else if (argument === '--kotlin-test-arg') options.kotlinTestArgs.push(value(++i, argument));
        else if (argument.startsWith('--')) throw new Error(`unknown option: ${argument}\n${USAGE}`);
        else if (!options.bundle) options.bundle = argument;
        else throw new Error(`unexpected argument: ${argument}\n${USAGE}`);
    }
    if (!options.bundle) throw new Error(USAGE);
    return options;
}
