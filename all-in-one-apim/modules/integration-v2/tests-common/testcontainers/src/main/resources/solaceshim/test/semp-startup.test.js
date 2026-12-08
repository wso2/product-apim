'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { sempUntilSettled } = require('../semp-startup');

// Broker answers as SolOS 10.26 gives them.
const ok = { status: 200, body: { meta: { responseCode: 200 } } };
const timeOut = { status: 400, body: { meta: { error: { code: 229, status: 'TIME_OUT' } } } };
const alreadyExists = { status: 400, body: { meta: { error: { code: 10, status: 'ALREADY_EXISTS' } } } };
const invalid = { status: 400, body: { meta: { error: { code: 11, status: 'INVALID_PARAMETER' } } } };

/** A broker giving these answers in turn, with a clock that moves only on sleep. */
function broker(...answers) {
    const calls = [];
    let clock = 0;
    const sleeps = [];
    return {
        calls,
        sleeps,
        options: { now: () => clock, sleep: async ms => { sleeps.push(ms); clock += ms; } },
        request: async (method, path, body) => {
            calls.push([method, path, body]);
            return answers.length > 1 ? answers.shift() : answers[0];
        },
    };
}

test('returns at once when the broker accepts the call', async () => {
    const b = broker(ok);
    assert.equal(await sempUntilSettled(b.request, 'PATCH', '/x', { a: 1 }, b.options), ok);
    assert.deepEqual(b.calls, [['PATCH', '/x', { a: 1 }]]);
    assert.deepEqual(b.sleeps, []);
});

test('retries TIME_OUT, no response and 5xx with growing delays until the broker accepts', async () => {
    const b = broker(timeOut, null, { status: 503, body: null }, timeOut, ok);
    assert.equal(await sempUntilSettled(b.request, 'PATCH', '/x', {}, b.options), ok);
    assert.equal(b.calls.length, 5);
    assert.deepEqual(b.sleeps, [2000, 4000, 8000, 15000]);
});

test('fails at once on a real error rather than retrying it', async () => {
    const b = broker(invalid);
    await assert.rejects(sempUntilSettled(b.request, 'PATCH', '/x', {}, b.options), /PATCH \/x -> 400 INVALID_PARAMETER/);
    assert.equal(b.calls.length, 1);
});

test('fails when the broker is still settling at the deadline', async () => {
    const b = broker(timeOut);
    await assert.rejects(sempUntilSettled(b.request, 'PATCH', '', {}, { ...b.options, deadline: 30_000 }),
        /PATCH \/ -> 400 TIME_OUT; broker still not settled after \d+ attempt/);
    assert.ok(b.sleeps.reduce((a, s) => a + s, 0) <= 30_000);
});

test('accepts ALREADY_EXISTS only when the caller allows it, e.g. a create retried after a timeout', async () => {
    const accepting = broker(timeOut, alreadyExists);
    assert.equal(await sempUntilSettled(accepting.request, 'POST', '/p', {},
        { ...accepting.options, acceptAlreadyExists: true }), alreadyExists);

    const strict = broker(alreadyExists);
    await assert.rejects(sempUntilSettled(strict.request, 'POST', '/p', {}, strict.options), /ALREADY_EXISTS/);
});
