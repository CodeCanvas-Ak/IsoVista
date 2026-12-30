import assert from 'node:assert/strict'
import {test} from 'node:test'
import {checkerDetails, matchingBugUid, runStatus} from './runStatus.js'

test('finished runs retain partial failures alongside valid decisions', () => {
    const summary = (...statuses) => runStatus({
        status: 'Finished', checker_results: statuses.map(status => ({status})),
    })
    assert.equal(summary().label, 'No check details')
    assert.equal(summary('accept', 'accept').type, 'success')
    for (const status of ['skipped', 'error', 'oom', 'timeout']) {
        assert.deepEqual(summary('accept', status), {label: 'Incomplete', type: 'warning'})
        assert.deepEqual(summary(status, 'reject'), {label: 'Violations · incomplete', type: 'danger'})
    }
})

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
    assert.equal(checkerDetails({status: 'reject', counterexample_ref: 'conflict.dot', counterexample_note: null}), '')
    assert.equal(checkerDetails({status: 'accept'}), '')
    assert.equal(checkerDetails({status: 'error', error: 'solver failed', counterexample_ref: null}), 'solver failed')
    assert.equal(checkerDetails({status: 'skipped', skipped_reason: 'unsupported'}, 'skipped'), 'unsupported')
    assert.equal(checkerDetails(null), '')
})

test('runStatus still aggregates rejected checks with unavailable graphs as violations', () => {
    const run = {status: 'Finished', bug_count: 1, checker_results: [{status: 'reject', counterexample_ref: null}]}
    assert.deepEqual(runStatus(run), {label: 'Violations found', type: 'danger'})
})

test('matchingBugUid maps rejected checker results to archived counterexample links', () => {
    const bugs = [
        {bug_uid: 'run_1:bug_0', checker: 'PolySI', isolation: 'SNAPSHOT_ISOLATION'},
        {bug_uid: 'run_1:bug_1', checker: 'PolySER', isolation: 'POLYSI_SERIALIZABLE'},
    ]
    assert.equal(matchingBugUid({checker: 'PolySER', isolation: 'POLYSI_SERIALIZABLE', status: 'reject'}, bugs), 'run_1:bug_1')
    assert.equal(matchingBugUid({checker: 'PolySI', isolation: 'SNAPSHOT_ISOLATION', status: 'accept'}, bugs), null)
    assert.equal(matchingBugUid({checker: 'PolySI', isolation: 'SNAPSHOT_ISOLATION', status: 'reject'}, []), null)
})

test('rejected checks use Java bug numbers despite lexical order, gaps and conflicting attribution', () => {
    const check = {checker: 'PolySI', isolation: 'SNAPSHOT_ISOLATION', status: 'reject'}
    const bugs = [0, 1, 10, 2].map(number => ({...check, bug_uid: 'run_1:bug_' + number}))
    assert.equal(matchingBugUid(check, bugs, 2), 'run_1:bug_2')
    assert.equal(matchingBugUid(check, bugs, 10), 'run_1:bug_10')
    assert.equal(matchingBugUid(check, bugs, 3), null)
    assert.equal(matchingBugUid({...check, checker: 'Other'}, bugs, 1), null)
    assert.equal(matchingBugUid(check, [{bug_uid: 'run_1:bug_0'}], 0), 'run_1:bug_0')
})
