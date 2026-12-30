import test from 'node:test'
import assert from 'node:assert/strict'
import {extractErrorMessage} from './errorMessage.js'

test('prefers non-empty detail string', () => {
  assert.equal(extractErrorMessage({response: {data: {detail: 'Invalid checker', code: 'BAD_REQUEST'}}}, 'Fallback'), 'Invalid checker')
})

test('falls back to message field for legacy JSON responses such as /stop 409', () => {
  assert.equal(extractErrorMessage({response: {data: {message: 'No active run'}}}, 'Could not stop this run.'), 'No active run')
})

test('falls back when detail is validation array, blank, or network error has no response', () => {
  assert.equal(extractErrorMessage({response: {data: {detail: [{msg: 'bad'}]}}}, 'Fallback'), 'Fallback')
  assert.equal(extractErrorMessage({response: {data: {detail: '   '}}}, 'Fallback'), 'Fallback')
  assert.equal(extractErrorMessage(new Error('network down'), 'Could not queue.'), 'Could not queue.')
})
