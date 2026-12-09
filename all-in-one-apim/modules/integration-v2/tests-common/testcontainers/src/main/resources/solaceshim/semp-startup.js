'use strict';

// Startup SEMP calls, retried with backoff while the broker is busy; any other error fails at once.

const SEMP_TIME_OUT = 229;
const SEMP_ALREADY_EXISTS = 10;

const errorOf = response => response && response.body && response.body.meta && response.body.meta.error;

/** No answer, 5xx or 229 TIME_OUT: the broker is busy. */
function isTransient(response) {
    if (!response) return true;
    if (response.status >= 500) return true;
    const error = errorOf(response);
    return Boolean(error && error.code === SEMP_TIME_OUT);
}

/** A create that answered "already exists". */
function isAlreadyExists(response) {
    const error = errorOf(response);
    return Boolean(response && response.status === 400 && error && error.code === SEMP_ALREADY_EXISTS);
}

/** Sends one SEMP call until it succeeds; throws on a real error or when still busy at the deadline. */
async function sempUntilSettled(request, method, path, body, {
    acceptAlreadyExists = false,
    now = Date.now,
    deadline = now() + 180_000,
    firstDelayMs = 2_000,
    maxDelayMs = 15_000,
    sleep = ms => new Promise(resolve => setTimeout(resolve, ms)),
    log = () => {},
} = {}) {
    for (let attempt = 1, delay = firstDelayMs; ; attempt++, delay = Math.min(delay * 2, maxDelayMs)) {
        const timeoutMs = deadline - now();
        if (timeoutMs <= 0) {
            throw new Error(`${method} ${path || '/'} -> deadline passed; broker still not settled after ${attempt - 1} attempt(s)`);
        }
        // Bounded by the remaining deadline, so an in-flight call cannot outlive it.
        const response = await request(method, path, body, { timeoutMs });
        if (response && response.status === 200) return response;
        if (acceptAlreadyExists && isAlreadyExists(response)) return response;
        const outcome = response ? `${response.status}${errorOf(response) ? ' ' + errorOf(response).status : ''}`
            : 'no response';
        if (!isTransient(response)) {
            throw new Error(`${method} ${path || '/'} -> ${outcome}`);
        }
        if (now() + delay > deadline) {
            throw new Error(`${method} ${path || '/'} -> ${outcome}; broker still not settled after ${attempt} attempt(s)`);
        }
        log(`     semp: ${method} ${path || '/'} -> ${outcome}; broker not settled, retry ${attempt} in ${delay} ms`);
        await sleep(delay);
    }
}

module.exports = { sempUntilSettled, isTransient, isAlreadyExists };
