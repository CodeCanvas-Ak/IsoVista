import assert from 'node:assert/strict'
import {test} from 'node:test'
import {checkerDetails, runStatus} from './runStatus.js'

test('checkerDetails explains rejected checks whose counterexample graph is unavailable', () => {
    const reason = 'checker produced a non-empty DOT file with no graph statements'
    const details = checkerDetails({status: 'reject', counterexample_ref: null, counterexample_note: reason})
    assert.match(details, /unavailable/)
    assert.ok(details.includes(reason))
})

test('checkerDetails still explains missing graph when note is absent', () => {
    assert.match(checkerDetails({status: 'reject', counterexample_ref: null}), /unavailable/)
    assert.match(checkerDetails({status: 'reject'}), /unavailable/)
})

test('checkerDetails keeps normal verdicts and errors clean', () => {
    assert.equal(checkerDetails({status: 'reject', counterexample_ref: 'conflict.dot', counterexample_note: reasonOrNull()}), '')
    assert.equal(checkerDetails({status: 'accept'}), '')
    assert.equal(checkerDetails({status: 'error', error: 'solver failed', counterexample_ref: null}), 'solver failed')
    assert.equal(checkerDetails({status: 'skipped', skipped_reason: 'unsupported'}, 'skipped'), 'unsupported')
    assert.equal(checkerDetails(null), '')
})

function reasonOrNull() {
    return null
}

test('runStatus still aggregates rejected checks with unavailable graphs as violations', () => {
    const run = {status: 'Finished', bug_count: 1, checker_results: [{status: 'reject', counterexample_ref: null}]}
    assert.deepEqual(runStatus(run), {label: 'Violations found', type: 'danger'})
})
